package com.basira.audit.chain;

import com.basira.audit.config.AuditProperties;
import com.basira.audit.store.ObjectStore;
import com.basira.audit.support.Sql;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 每日锚点（2.3）：某一天（UTC）结束时各条链的末端序号和哈希，用审计服务的私钥签名；
 * 存入 {@code au_anchor}，并在对象锁定桶中存一份副本。
 */
public class AnchorService {

    private static final Logger log = LoggerFactory.getLogger(AnchorService.class);

    private final JdbcTemplate jdbc;
    private final AnchorSigner signer;
    private final ObjectStore store;
    private final AuditProperties props;
    private final Clock clock;

    public AnchorService(JdbcTemplate jdbc, AnchorSigner signer, ObjectStore store, AuditProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.signer = signer;
        this.store = store;
        this.props = props;
        this.clock = clock;
    }

    /** @return 新生成的锚点；已存在、或当天还没结束时为空 */
    @Transactional
    public Map<String, Object> anchor(LocalDate day) {
        Instant end = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        if (!clock.instant().isAfter(end)) {
            return null;
        }
        Integer exists = jdbc.queryForObject("SELECT count(*) FROM au_anchor WHERE day = ?", Integer.class, java.sql.Date.valueOf(day));
        if (exists != null && exists > 0) {
            return null;
        }
        List<Map<String, Object>> heads = jdbc.query("""
                SELECT r.chain_id, r.seq, r.hash FROM au_record r
                JOIN (SELECT chain_id, max(seq) AS seq FROM au_record WHERE received_at < ? GROUP BY chain_id) m
                  ON r.chain_id = m.chain_id AND r.seq = m.seq ORDER BY r.chain_id""", (rs, i) -> {
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("chain_id", rs.getInt(1));
            h.put("seq", rs.getLong(2));
            h.put("hash", rs.getString(3));
            return h;
        }, Sql.ts(end));
        String payload = Canonical.json(Map.of("day", day.toString(), "chain_heads", heads));
        String signature = signer.sign(payload);
        String key = null;
        if (store != null) {
            key = "anchors/" + day.getYear() + "/" + day + ".json";
            try {
                byte[] doc = Canonical.json(Map.of("payload", payload, "signature", signature, "key_id", signer.keyId()))
                        .getBytes(StandardCharsets.UTF_8);
                store.put(props.getStore().getAnchorBucket(), key, doc, "application/json");
            } catch (Exception e) {
                log.warn("Cannot store anchor copy for {}: {}", day, e.toString());
                key = null;
            }
        }
        jdbc.update("""
                INSERT INTO au_anchor (day, chain_heads, payload, signature, key_id, stored_key, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)""", java.sql.Date.valueOf(day), Sql.jsonb(heads), payload, signature,
                signer.keyId(), key, Sql.ts(clock.instant()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("day", day.toString());
        out.put("chain_heads", heads);
        out.put("key_id", signer.keyId());
        out.put("stored_key", key);
        return out;
    }

    public List<Map<String, Object>> list(int limit) {
        return jdbc.query("SELECT day, chain_heads::text AS heads, key_id, stored_key, created_at FROM au_anchor ORDER BY day DESC LIMIT ?",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("day", rs.getString("day"));
                    m.put("chain_heads", rs.getString("heads"));
                    m.put("key_id", rs.getString("key_id"));
                    m.put("stored_key", rs.getString("stored_key"));
                    m.put("created_at", Sql.iso(rs, "created_at"));
                    return m;
                }, Math.max(1, Math.min(400, limit)));
    }

    public static LocalDate yesterday(Clock clock) {
        return LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).minusDays(1);
    }
}
