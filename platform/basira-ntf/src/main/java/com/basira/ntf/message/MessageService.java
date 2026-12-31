package com.basira.ntf.message;

import com.basira.ntf.domain.Category;
import com.basira.ntf.domain.Level;
import com.basira.ntf.domain.NtfErrors;
import com.basira.ntf.pref.Preference;
import com.basira.ntf.pref.PreferenceService;
import com.basira.ntf.push.Pusher;
import com.basira.ntf.recipient.Audience;
import com.basira.ntf.recipient.RecipientResolver;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.iamclient.IamClient;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 站内消息：生成（事件驱动）、列表、已读。消息写在收件人所在组织下（行级安全），
 * 推送在事务提交后进行，推送内容按收件人的界面语言渲染。
 */
@Service
public class MessageService {

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final RecipientResolver resolver;
    private final PreferenceService preferences;
    private final TemplateStore templates;
    private final Pusher pusher;

    public MessageService(JdbcTemplate jdbc, ObjectMapper json, Clock clock, RecipientResolver resolver,
                          PreferenceService preferences, TemplateStore templates, Pusher pusher) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
        this.resolver = resolver;
        this.preferences = preferences;
        this.templates = templates;
        this.pusher = pusher;
    }

    /**
     * 生成消息并安排推送。必须在事务中、在 {@code audience.orgId()} 的上下文中调用。
     *
     * @return 实际的收件人（已排除停用账号、其他组织的账号）
     */
    @Transactional
    public Set<String> send(Notification n, Audience audience) {
        Map<String, IamClient.AccountInfo> recipients = resolver.resolve(audience);
        if (recipients.isEmpty()) {
            return Set.of();
        }
        Instant now = clock.instant();
        Timestamp ts = Timestamp.from(now);
        String id = Ids.next("MSG");
        jdbc.update("""
                INSERT INTO ntf_message (id, org_id, category, level, params, target, source_event, created_at)
                VALUES (?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?)""",
                id, audience.orgId(), n.category().code(), n.level().name(), write(n.params()),
                n.target() == null ? null : write(n.target()), n.sourceEvent(), ts);
        Map<String, Preference> prefs = preferences.of(recipients.keySet());
        List<Pusher.Push> pushes = new ArrayList<>();
        List<Object[]> rows = new ArrayList<>();
        for (String accountId : recipients.keySet()) {
            Preference p = prefs.get(accountId);
            boolean push = p.shouldPush(n.category(), n.level(), now);
            rows.add(new Object[] {id, accountId, audience.orgId(), push ? ts : null, ts});
            if (push) {
                pushes.add(new Pusher.Push(accountId, payload(id, n, p.locale(), now)));
            }
        }
        jdbc.batchUpdate("""
                INSERT INTO ntf_recipient (message_id, account_id, org_id, pushed_at, created_at)
                VALUES (?, ?, ?, ?, ?)""", rows);
        pusher.afterCommit(pushes);
        pusher.countersAfterCommit(recipients.keySet());
        return recipients.keySet();
    }

    private Map<String, Object> payload(String id, Notification n, String locale, Instant at) {
        TemplateStore.Template t = templates.render(n.category(), locale, n.params());
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("type", "notification");
        p.put("id", id);
        p.put("category", n.category().code());
        p.put("title", t.title());
        if (t.summary() != null) {
            p.put("summary", t.summary());
        }
        p.put("level", n.level().name());
        if (n.target() != null) {
            p.put("target", n.target());
        }
        p.put("at", at.toString());
        return p;
    }

    /** 我的消息，按时间倒序。{@code before} 用于翻页（上一页最后一条的时间）。 */
    public List<Map<String, Object>> list(String accountId, String locale, boolean unreadOnly, String category,
                                          Instant before, int limit) {
        StringBuilder sql = new StringBuilder("""
                SELECT m.id, m.category, m.level, m.params, m.target, r.read_at, r.created_at
                FROM ntf_recipient r JOIN ntf_message m ON m.id = r.message_id AND m.created_at = r.created_at
                WHERE r.account_id = ?""");
        List<Object> args = new ArrayList<>(List.of(accountId));
        if (unreadOnly) {
            sql.append(" AND r.read_at IS NULL");
        }
        if (category != null) {
            sql.append(" AND m.category = ?");
            args.add(category);
        }
        if (before != null) {
            sql.append(" AND r.created_at < ?");
            args.add(Timestamp.from(before));
        }
        sql.append(" ORDER BY r.created_at DESC LIMIT ?");
        args.add(Math.max(1, Math.min(limit, 100)));
        return jdbc.query(sql.toString(), (rs, i) -> {
            Category c = Category.fromCode(rs.getString("category")).orElse(null);
            Map<String, Object> params = read(rs.getString("params"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("category", rs.getString("category"));
            if (c != null) {
                TemplateStore.Template t = templates.render(c, locale, params);
                m.put("title", t.title());
                m.put("summary", t.summary());
            }
            m.put("level", Level.valueOf(rs.getString("level")).name());
            m.put("target", rs.getString("target") == null ? null : read(rs.getString("target")));
            Timestamp readAt = rs.getTimestamp("read_at");
            m.put("read_at", readAt == null ? null : readAt.toInstant().toString());
            m.put("created_at", rs.getTimestamp("created_at").toInstant().toString());
            return m;
        }, args.toArray());
    }

    @Transactional
    public void markRead(String accountId, String messageId) {
        int n = jdbc.update("UPDATE ntf_recipient SET read_at = COALESCE(read_at, ?) WHERE message_id = ? AND account_id = ?",
                Timestamp.from(clock.instant()), messageId, accountId);
        if (n == 0) {
            throw new BasiraException(NtfErrors.MESSAGE_NOT_FOUND);
        }
        pusher.countersAfterCommit(Set.of(accountId));
    }

    @Transactional
    public int markAllRead(String accountId) {
        int n = jdbc.update("UPDATE ntf_recipient SET read_at = ? WHERE account_id = ? AND read_at IS NULL",
                Timestamp.from(clock.instant()), accountId);
        pusher.countersAfterCommit(Set.of(accountId));
        return n;
    }

    private String write(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> read(String s) {
        try {
            return json.readValue(s, Map.class);
        } catch (JsonProcessingException e) {
            return Map.of();
        }
    }
}
