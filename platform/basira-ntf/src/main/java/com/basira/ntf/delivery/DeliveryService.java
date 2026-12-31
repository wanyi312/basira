package com.basira.ntf.delivery;

import com.basira.ntf.domain.Category;
import com.basira.ntf.domain.NtfErrors;
import com.basira.ntf.message.MessageService;
import com.basira.ntf.message.Notification;
import com.basira.ntf.recipient.Audience;
import com.basira.ntf.recipient.RecipientRule;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.id.Ids;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 本组织内的报告分发与回执（《通知交付服务详细设计》5.1）。 */
@Service
public class DeliveryService {

    public static final String STATS_PERMISSION = "ntf.delivery:read-stats";

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final MessageService messages;

    public DeliveryService(JdbcTemplate jdbc, Clock clock, MessageService messages) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.messages = messages;
    }

    /** 报告签发：为分发范围内的每个人生成交付记录并发消息。 */
    @Transactional
    public Set<String> published(String orgId, String reportId, String title, String authorId, boolean requireAck,
                                 List<RecipientRule> rules, String sourceEvent) {
        Timestamp now = Timestamp.from(clock.instant());
        int inserted = jdbc.update("""
                INSERT INTO ntf_report (report_id, org_id, title, author_id, require_ack, published_at)
                VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (report_id) DO NOTHING""",
                reportId, orgId, title, authorId, requireAck, now);
        if (inserted == 0) {
            return Set.of(); // 同一报告重复签发的事件
        }
        Set<String> recipients = messages.send(Notification.of(Category.REPORT_PUBLISHED,
                Map.of("title", title, "require_ack", requireAck), Map.of("kind", "report", "id", reportId), sourceEvent),
                Audience.of(orgId, rules));
        List<Object[]> rows = new ArrayList<>();
        for (String acc : recipients) {
            rows.add(new Object[] {Ids.next("DLV"), orgId, reportId, orgId, acc, requireAck, now});
        }
        jdbc.batchUpdate("""
                INSERT INTO ntf_delivery (id, org_id, report_id, report_org_id, account_id, require_ack, status, delivered_at)
                VALUES (?, ?, ?, ?, ?, ?, 'DELIVERED', ?) ON CONFLICT (report_id, account_id) DO NOTHING""", rows);
        return recipients;
    }

    /** 报告撤销：本组织的交付记录标记为已撤销，通知已收到的人。返回被撤销的账号。 */
    @Transactional
    public Set<String> revoked(String orgId, String reportId, String sourceEvent) {
        List<String> titles = jdbc.queryForList(
                "UPDATE ntf_report SET revoked_at = COALESCE(revoked_at, ?) WHERE report_id = ? RETURNING title",
                String.class, Timestamp.from(clock.instant()), reportId);
        if (titles.isEmpty()) {
            // 撤销先于签发到达（事件不保证顺序，见 SDK 设计 2.6“事件顺序”）：留一条已撤销的记录，之后到达的签发事件不再分发
            jdbc.update("""
                    INSERT INTO ntf_report (report_id, org_id, title, author_id, require_ack, published_at, revoked_at)
                    VALUES (?, ?, '', NULL, false, ?, ?) ON CONFLICT (report_id) DO NOTHING""",
                    reportId, orgId, Timestamp.from(clock.instant()), Timestamp.from(clock.instant()));
        }
        List<String> accounts = jdbc.queryForList("""
                UPDATE ntf_delivery SET status = 'REVOKED' WHERE report_id = ? AND org_id = ? AND status <> 'REVOKED'
                RETURNING account_id""", String.class, reportId, orgId);
        if (!accounts.isEmpty()) {
            messages.send(Notification.of(Category.REPORT_REVOKED,
                    Map.of("title", titles.isEmpty() ? "" : titles.get(0)), Map.of("kind", "report", "id", reportId),
                    sourceEvent), Audience.of(orgId, RecipientRule.accounts(accounts)));
        }
        return Set.copyOf(accounts);
    }

    @Transactional
    public Map<String, Object> markRead(String accountId, String deliveryId) {
        Map<String, Object> d = own(accountId, deliveryId);
        jdbc.update("""
                UPDATE ntf_delivery SET status = CASE WHEN status = 'DELIVERED' THEN 'READ' ELSE status END,
                  read_at = COALESCE(read_at, ?) WHERE id = ?""", Timestamp.from(clock.instant()), deliveryId);
        return own(accountId, (String) d.get("id"));
    }

    @Transactional
    public Map<String, Object> acknowledge(String accountId, String deliveryId) {
        own(accountId, deliveryId);
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("""
                UPDATE ntf_delivery SET status = CASE WHEN require_ack THEN 'ACKNOWLEDGED' ELSE 'READ' END,
                  read_at = COALESCE(read_at, ?), acked_at = CASE WHEN require_ack THEN COALESCE(acked_at, ?) END
                WHERE id = ?""", now, now, deliveryId);
        return own(accountId, deliveryId);
    }

    /** 回执统计：报告作者，或有 {@value #STATS_PERMISSION} 的人。跨组织交付的回执由来源组织查看（行级安全允许）。 */
    public Map<String, Object> stats(BasiraContext ctx, String reportId) {
        List<Map<String, Object>> report = jdbc.queryForList(
                "SELECT author_id, require_ack, revoked_at FROM ntf_report WHERE report_id = ?", reportId);
        if (report.isEmpty()) {
            throw new BasiraException(NtfErrors.DELIVERY_NOT_FOUND);
        }
        if (!ctx.actorId().equals(report.get(0).get("author_id")) && !ctx.hasPermission(STATS_PERMISSION)) {
            throw new BasiraException(NtfErrors.STATS_DENIED);
        }
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT id, org_id, grant_id, account_id, status, read_at, acked_at FROM ntf_delivery
                WHERE report_id = ? ORDER BY org_id, account_id""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("org_id", rs.getString("org_id"));
            m.put("grant_id", rs.getString("grant_id"));
            m.put("account_id", rs.getString("account_id"));
            m.put("status", rs.getString("status"));
            m.put("read_at", iso(rs.getTimestamp("read_at")));
            m.put("acked_at", iso(rs.getTimestamp("acked_at")));
            return m;
        }, reportId);
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String s : List.of("DELIVERED", "READ", "ACKNOWLEDGED", "REVOKED")) {
            counts.put(s.toLowerCase(java.util.Locale.ROOT), rows.stream().filter(r -> s.equals(r.get("status"))).count());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("report_id", reportId);
        out.put("require_ack", report.get(0).get("require_ack"));
        out.put("counts", counts);
        out.put("deliveries", rows);
        return out;
    }

    /**
     * 本人对某份报告的交付记录（第 2 批实测第 19 项，评审 Z29）：接收人从报告页面看到并完成回执；
     * 原来只有交付 ID 能操作，而接收人的消息只指向报告，界面上没有入口。没有交付给本人时为空。
     */
    public Map<String, Object> mine(String accountId, String reportId) {
        List<Map<String, Object>> r = jdbc.queryForList("""
                SELECT id, report_id, grant_id, status, require_ack, read_at, acked_at FROM ntf_delivery
                WHERE report_id = ? AND account_id = ? ORDER BY delivered_at DESC LIMIT 1""", reportId, accountId);
        if (r.isEmpty()) {
            return null;
        }
        Map<String, Object> m = new java.util.LinkedHashMap<>(r.get(0));
        m.put("read_at", iso((Timestamp) m.get("read_at")));
        m.put("acked_at", iso((Timestamp) m.get("acked_at")));
        return m;
    }

    private Map<String, Object> own(String accountId, String deliveryId) {
        List<Map<String, Object>> r = jdbc.queryForList(
                "SELECT id, report_id, grant_id, status, require_ack, read_at, acked_at FROM ntf_delivery WHERE id = ? AND account_id = ?",
                deliveryId, accountId);
        if (r.isEmpty()) {
            throw new BasiraException(NtfErrors.DELIVERY_NOT_FOUND);
        }
        if ("REVOKED".equals(r.get(0).get("status"))) {
            throw new BasiraException(NtfErrors.REPORT_REVOKED);
        }
        return r.get(0);
    }

    private static String iso(Timestamp t) {
        return t == null ? null : t.toInstant().toString();
    }
}
