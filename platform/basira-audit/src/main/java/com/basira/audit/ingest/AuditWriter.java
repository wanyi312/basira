package com.basira.audit.ingest;

import com.basira.audit.alert.AlertService;
import com.basira.audit.alert.SecurityRules;
import com.basira.audit.chain.AuditRecord;
import com.basira.audit.chain.Canonical;
import com.basira.audit.chain.HashChain;
import com.basira.audit.support.OrgScope;
import com.basira.audit.support.Sql;
import com.basira.sdk.context.Orgs;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 写入审计记录（《审计服务详细设计》第 1 章）。每条 Kafka 分区一条哈希链，链号即分区号；
 * 同一条链的写入以链末端行加锁串行进行（分区再均衡时短暂出现两个消费者也不会分叉）。
 * <ol>
 *   <li>结构校验：不合格的原样存入 {@code au_malformed} 并告警，不丢弃；</li>
 *   <li>按 {@code audit_id} 去重；</li>
 *   <li>检查发送实例的序号是否连续，断档记入 {@code au_gap}，迟到的事件补齐后标记已解决；</li>
 *   <li>计算哈希并写入；执行安全告警规则。</li>
 * </ol>
 * 第 2–4 步在一个事务中完成。
 */
public class AuditWriter {

    public enum Result { STORED, DUPLICATE, MALFORMED }

    private static final Logger log = LoggerFactory.getLogger(AuditWriter.class);
    private static final Set<String> OUTCOMES = Set.of("SUCCESS", "FAILURE", "DENIED");
    private static final Set<String> LEVELS = Set.of("NORMAL", "SENSITIVE", "SECURITY");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_.:/@-]{1,96}");
    private static final int MAX_GAP_CHECK = 100_000;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OrgScope orgScope;
    private final SecurityRules rules;
    private final AlertService alerts;
    private final ObjectMapper json;
    private final Clock clock;

    public AuditWriter(JdbcTemplate jdbc, TransactionTemplate tx, OrgScope orgScope, SecurityRules rules,
                       AlertService alerts, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.orgScope = orgScope;
        this.rules = rules;
        this.alerts = alerts;
        this.json = json;
        this.clock = clock;
    }

    public Result write(int chainId, byte[] raw) {
        Instant received = AuditRecord.micros(clock.instant());
        AuditRecord rec;
        try {
            rec = parse(raw, received);
        } catch (IllegalArgumentException e) {
            orgScope.run(Orgs.PLATFORM, () -> tx.executeWithoutResult(s -> malformed(chainId, raw, e.getMessage(), received)));
            return Result.MALFORMED;
        }
        String rejected = signatures == null ? null : signatures.check(rec.service(), raw);
        if (rejected != null) {
            orgScope.run(Orgs.PLATFORM, () -> tx.executeWithoutResult(s -> malformed(chainId, raw, rejected, received)));
            return Result.MALFORMED;
        }
        return orgScope.call(Orgs.PLATFORM, () -> tx.execute(s -> store(chainId, rec)));
    }

    /** 发送方核对（评审 Z18）；未设置时不校验。 */
    private ProducerSignatures signatures;

    public AuditWriter signatures(ProducerSignatures s) {
        this.signatures = s;
        return this;
    }

    private Result store(int chainId, AuditRecord in) {
        Integer dup = jdbc.queryForObject("SELECT count(*) FROM au_record WHERE audit_id = ?", Integer.class, in.auditId());
        if (dup != null && dup > 0) {
            return Result.DUPLICATE;
        }
        jdbc.update("""
                INSERT INTO au_chain_head (chain_id, seq, hash, updated_at) VALUES (?, 0, ?, ?) ON CONFLICT DO NOTHING""",
                chainId, AuditRecord.GENESIS, Sql.ts(in.receivedAt()));
        Map<String, Object> head = jdbc.queryForMap("SELECT seq, hash FROM au_chain_head WHERE chain_id = ? FOR UPDATE", chainId);
        long seq = ((Number) head.get("seq")).longValue() + 1;
        String prev = (String) head.get("hash");

        AuditRecord typed = withAdminType(in);
        boolean late = producerSequence(typed);
        AuditRecord r = typed.chained(chainId, seq, prev, null);
        String hash = HashChain.hash(chainId, seq, prev, r);
        r = r.chained(chainId, seq, prev, hash);
        insert(r);
        jdbc.update("UPDATE au_chain_head SET seq = ?, hash = ?, updated_at = ? WHERE chain_id = ?", seq, hash,
                Sql.ts(r.receivedAt()), chainId);
        if (late) {
            resolveGaps(r.producerInstance(), r.producerSeq(), r.receivedAt());
        }
        rules.evaluate(r);
        return Result.STORED;
    }

    private AuditRecord withAdminType(AuditRecord r) {
        String type = rules.adminType(r.actorRoles(), r.actorId());
        return new AuditRecord(0, 0, r.auditId(), r.occurredAt(), r.receivedAt(), r.service(), r.producerInstance(),
                r.producerSeq(), r.traceId(), r.actorType(), r.actorId(), r.actorOrgId(), r.actorRoles(), type, r.clientIp(),
                r.userAgent(), r.delegationGrantId(), r.orgId(), r.action(), r.objectType(), r.objectId(), r.outcome(),
                r.level(), r.reason(), r.changes(), null, null);
    }

    /** @return 是否是迟到的事件（序号小于已收到的最大序号） */
    private boolean producerSequence(AuditRecord r) {
        List<Long> max = jdbc.query("SELECT max_seq FROM au_producer WHERE producer_instance = ? FOR UPDATE",
                (rs, i) -> rs.getLong(1), r.producerInstance());
        long s = r.producerSeq();
        if (max.isEmpty()) {
            jdbc.update("""
                    INSERT INTO au_producer (producer_instance, service, max_seq, first_seen, last_seen) VALUES (?, ?, ?, ?, ?)""",
                    r.producerInstance(), r.service(), s, Sql.ts(r.receivedAt()), Sql.ts(r.receivedAt()));
            if (s > 1) {
                gap(r.producerInstance(), 1, s, r.receivedAt());
            }
            return false;
        }
        long m = max.get(0);
        if (s > m) {
            if (s > m + 1) {
                gap(r.producerInstance(), m + 1, s, r.receivedAt());
            }
            jdbc.update("UPDATE au_producer SET max_seq = ?, last_seen = ? WHERE producer_instance = ?", s,
                    Sql.ts(r.receivedAt()), r.producerInstance());
            return false;
        }
        jdbc.update("UPDATE au_producer SET last_seen = ? WHERE producer_instance = ?", Sql.ts(r.receivedAt()), r.producerInstance());
        return true;
    }

    private void gap(String instance, long from, long to, Instant at) {
        jdbc.update("""
                INSERT INTO au_gap (producer_instance, expected_seq, received_seq, detected_at) VALUES (?, ?, ?, ?)
                ON CONFLICT DO NOTHING""", instance, from, to, Sql.ts(at));
    }

    /** 迟到的事件到达后：断档区间内的事件都已收到时标记为已解决。 */
    private void resolveGaps(String instance, long seq, Instant at) {
        List<long[]> gaps = jdbc.query("""
                SELECT expected_seq, received_seq FROM au_gap
                WHERE producer_instance = ? AND resolved_at IS NULL AND expected_seq <= ? AND received_seq > ?""",
                (rs, i) -> new long[] {rs.getLong(1), rs.getLong(2)}, instance, seq, seq);
        for (long[] g : gaps) {
            if (g[1] - g[0] > MAX_GAP_CHECK) {
                continue;
            }
            Integer have = jdbc.queryForObject("""
                    SELECT count(DISTINCT producer_seq) FROM au_record WHERE producer_instance = ? AND producer_seq >= ? AND producer_seq < ?""",
                    Integer.class, instance, g[0], g[1]);
            if (have != null && have == g[1] - g[0]) {
                jdbc.update("UPDATE au_gap SET resolved_at = ? WHERE producer_instance = ? AND expected_seq = ?",
                        Sql.ts(at), instance, g[0]);
            }
        }
    }

    private void insert(AuditRecord r) {
        jdbc.update("""
                INSERT INTO au_record (chain_id, seq, audit_id, occurred_at, received_at, service, producer_instance, producer_seq,
                  trace_id, actor_type, actor_id, actor_org_id, actor_roles, actor_admin_type, client_ip, user_agent,
                  delegation_grant_id, org_id, action, object_type, object_id, outcome, level, reason, changes, prev_hash, hash)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                r.chainId(), r.seq(), r.auditId(), Sql.ts(r.occurredAt()), Sql.ts(r.receivedAt()), r.service(),
                r.producerInstance(), r.producerSeq(), r.traceId(), r.actorType(), r.actorId(), r.actorOrgId(),
                Sql.array(r.actorRoles()), r.actorAdminType(), r.clientIp(), r.userAgent(), r.delegationGrantId(), r.orgId(),
                r.action(), r.objectType(), r.objectId(), r.outcome(), r.level(), r.reason(), r.changes(), r.prevHash(), r.hash());
    }

    private void malformed(int chainId, byte[] raw, String error, Instant at) {
        jdbc.update("INSERT INTO au_malformed (received_at, chain_id, raw, error) VALUES (?, ?, ?, ?)", Sql.ts(at), chainId,
                raw.length > 1_000_000 ? java.util.Arrays.copyOf(raw, 1_000_000) : raw, error);
        log.warn("Malformed audit event on chain {}: {}", chainId, error);
        alerts.raise("SEC-AUDIT-MALFORMED", "high", Map.of("chain_id", chainId, "error", error), "malformed",
                List.of(), Duration.ofHours(1));
    }

    // ---------- 解析与校验 ----------

    @SuppressWarnings("unchecked")
    AuditRecord parse(byte[] raw, Instant received) {
        Map<String, Object> e;
        try {
            e = json.readValue(raw, new TypeReference<Map<String, Object>>() { });
        } catch (Exception ex) {
            throw new IllegalArgumentException("not a JSON object");
        }
        String auditId = id(e, "audit_id", true);
        Instant occurred;
        try {
            occurred = AuditRecord.micros(Instant.parse(String.valueOf(e.get("occurred_at"))));
        } catch (Exception ex) {
            throw new IllegalArgumentException("occurred_at");
        }
        String service = id(e, "service", true);
        String instance = id(e, "producer_instance", true);
        if (!(e.get("producer_seq") instanceof Number ps) || ps.longValue() < 1) {
            throw new IllegalArgumentException("producer_seq");
        }
        if (!(e.get("actor") instanceof Map<?, ?> a)) {
            throw new IllegalArgumentException("actor");
        }
        Map<String, Object> actor = (Map<String, Object>) a;
        String actorType = text(actor, "type", 8, true);
        String actorId = text(actor, "id", 48, true);
        List<String> roles = new ArrayList<>();
        if (actor.get("roles") instanceof List<?> l) {
            for (Object x : l) {
                roles.add(cut(String.valueOf(x), 96));
            }
        }
        String outcome = text(e, "outcome", 8, true);
        String level = text(e, "level", 12, true);
        if (!OUTCOMES.contains(outcome) || !LEVELS.contains(level)) {
            throw new IllegalArgumentException("outcome/level");
        }
        String action = text(e, "action", 96, true);
        String objectType = null;
        String objectId = null;
        if (e.get("object") instanceof Map<?, ?> o) {
            objectType = o.get("type") == null ? null : cut(String.valueOf(o.get("type")), 32);
            objectId = o.get("id") == null ? null : cut(String.valueOf(o.get("id")), 96);
        }
        String changes = e.get("changes") == null ? null : Canonical.json(e.get("changes"));
        return new AuditRecord(0, 0, auditId, occurred, received, service, instance, ps.longValue(),
                text(e, "trace_id", 64, false), actorType, actorId, text(actor, "org_id", 32, false), List.copyOf(roles),
                null, text(actor, "ip", 64, false), text(actor, "user_agent", 256, false),
                text(e, "delegation_grant_id", 40, false), text(e, "org_id", 32, true), action, objectType, objectId,
                outcome, level, text(e, "reason", 4000, false), changes, null, null);
    }

    private static String id(Map<String, Object> m, String k, boolean required) {
        String v = text(m, k, 96, required);
        if (v != null && !ID.matcher(v).matches()) {
            throw new IllegalArgumentException(k);
        }
        return v;
    }

    private static String text(Map<String, Object> m, String k, int max, boolean required) {
        Object v = m.get(k);
        if (v == null || (v instanceof String s && s.isEmpty())) {
            if (required) {
                throw new IllegalArgumentException(k + " missing");
            }
            return null;
        }
        String s = String.valueOf(v);
        if (s.length() > max) {
            if (required) {
                throw new IllegalArgumentException(k + " too long");
            }
            return s.substring(0, max);
        }
        return s;
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
