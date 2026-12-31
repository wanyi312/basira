package com.basira.ntf.pref;

import com.basira.ntf.domain.Category;
import com.basira.ntf.domain.NtfErrors;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PreferenceService {

    private static final Set<String> LOCALES = Set.of("zh", "en", "ar");

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;

    public PreferenceService(JdbcTemplate jdbc, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    /** 批量读取偏好；没有设置过的账号使用默认值。 */
    public Map<String, Preference> of(Collection<String> accountIds) {
        Map<String, Preference> out = new HashMap<>();
        if (accountIds.isEmpty()) {
            return out;
        }
        jdbc.query("SELECT account_id, locale, muted, quiet_hours FROM ntf_preference WHERE account_id = ANY (?)",
                rs -> {
                    Preference p = map(rs);
                    out.put(p.accountId(), p);
                }, (Object) accountIds.toArray(String[]::new));
        accountIds.forEach(id -> out.putIfAbsent(id, Preference.defaults(id)));
        return out;
    }

    public Preference of(String accountId) {
        return of(List.of(accountId)).get(accountId);
    }

    public Map<String, Object> view(String accountId) {
        Preference p = of(accountId);
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("locale", p.locale());
        v.put("muted", new TreeSet<>(p.muted()));
        v.put("quiet_hours", p.quietHours() == null ? null : Map.of(
                "start", p.quietHours().start().toString(), "end", p.quietHours().end().toString(),
                "zone", p.quietHours().zone().getId()));
        v.put("closable_categories", Arrays.stream(Category.values()).filter(Category::closable).map(Category::code).toList());
        return v;
    }

    /**
     * @param quietHours 形如 {@code {"start":"22:00","end":"07:00","zone":"Asia/Riyadh"}}，为空表示取消
     */
    @Transactional
    public Map<String, Object> update(BasiraContext ctx, String locale, List<String> muted, Map<String, String> quietHours) {
        String loc = locale == null ? Preference.DEFAULT_LOCALE : locale;
        if (!LOCALES.contains(loc)) {
            throw new BasiraException(NtfErrors.BAD_PREFERENCE, Msg.of("ntf.pref.locale"));
        }
        List<String> m = muted == null ? List.of() : muted.stream().distinct().toList();
        for (String code : m) {
            if (Category.fromCode(code).filter(Category::closable).isEmpty()) {
                throw new BasiraException(NtfErrors.BAD_PREFERENCE, Msg.of("ntf.pref.muted", code));
            }
        }
        String qh = null;
        if (quietHours != null) {
            try {
                var q = new Preference.QuietHours(LocalTime.parse(quietHours.get("start")),
                        LocalTime.parse(quietHours.get("end")), ZoneId.of(quietHours.get("zone")));
                if (q.start().equals(q.end())) {
                    throw new IllegalArgumentException("empty");
                }
                qh = json.writeValueAsString(Map.of("start", q.start().toString(), "end", q.end().toString(),
                        "zone", q.zone().getId()));
            } catch (Exception e) {
                throw new BasiraException(NtfErrors.BAD_PREFERENCE, Msg.of("ntf.pref.quiet_hours"));
            }
        }
        jdbc.update("""
                INSERT INTO ntf_preference (account_id, org_id, locale, muted, quiet_hours, updated_at)
                VALUES (?, ?, ?, ?, ?::jsonb, ?)
                ON CONFLICT (account_id) DO UPDATE SET locale = EXCLUDED.locale, muted = EXCLUDED.muted,
                  quiet_hours = EXCLUDED.quiet_hours, updated_at = EXCLUDED.updated_at""",
                ctx.actorId(), homeOrg(ctx), loc, m.toArray(String[]::new), qh, Timestamp.from(clock.instant()));
        return view(ctx.actorId());
    }

    /** 偏好属于账号本人所在的组织。代管会话不能修改（代管人员在目标组织中没有偏好）。 */
    private static String homeOrg(BasiraContext ctx) {
        return ctx.orgId();
    }

    private Preference map(ResultSet rs) throws SQLException {
        Array arr = rs.getArray("muted");
        Set<String> muted = arr == null ? Set.of() : Set.of((String[]) arr.getArray());
        Preference.QuietHours qh = null;
        String raw = rs.getString("quiet_hours");
        if (raw != null) {
            try {
                Map<?, ?> q = json.readValue(raw, Map.class);
                qh = new Preference.QuietHours(LocalTime.parse((String) q.get("start")), LocalTime.parse((String) q.get("end")),
                        ZoneId.of((String) q.get("zone")));
            } catch (Exception e) {
                qh = null; // 数据损坏时按未设置处理
            }
        }
        return new Preference(rs.getString("account_id"), rs.getString("locale"), muted, qh);
    }
}
