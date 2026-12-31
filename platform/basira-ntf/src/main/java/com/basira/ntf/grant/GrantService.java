package com.basira.ntf.grant;

import com.basira.ntf.config.NtfProperties;
import com.basira.ntf.domain.Category;
import com.basira.ntf.domain.NtfErrors;
import com.basira.ntf.message.MessageService;
import com.basira.ntf.message.Notification;
import com.basira.ntf.recipient.Audience;
import com.basira.ntf.recipient.Directory;
import com.basira.ntf.recipient.RecipientRule;
import com.basira.ntf.support.OrgScope;
import com.basira.sdk.audit.AuditEvent;
import com.basira.sdk.audit.AuditEvents;
import com.basira.sdk.audit.AuditSink;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.iamclient.IamClient;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 跨组织交付（《通知交付服务详细设计》5.2）：目标组织的用户只能经本服务、凭有效授权查看报告快照。
 * 授权记录属于来源组织（只有它能写），目标组织可以读；交付记录属于目标组织。
 */
@Service
public class GrantService {

    public static final String ASSIGN = "ntf.grant:assign";
    public static final String READ_IN = "ntf.grant:read-in";
    public static final String READ_OUT = "ntf.grant:read-out";
    private static final DateTimeFormatter WM_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    /** 授权记录（生效状态已按到期时间计算）。 */
    public record Grant(String id, String orgId, String targetOrgId, String reportId, String title, String approvalId,
                        String status, Instant expiresAt, Instant createdAt) {
        boolean active() {
            return "ACTIVE".equals(status);
        }
    }

    /** 查看结果：JSON 快照或加了水印的 PDF。 */
    public record View(JsonNode snapshot, byte[] pdf, String watermark) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final NtfProperties props;
    private final OrgScope orgScope;
    private final MessageService messages;
    private final Directory directory;
    private final BizClient biz;
    private final Watermarker watermarker;
    private final AuditEvents auditEvents;
    private final AuditSink auditSink;

    public GrantService(JdbcTemplate jdbc, Clock clock, NtfProperties props, OrgScope orgScope, MessageService messages,
                        Directory directory, BizClient biz, Watermarker watermarker, AuditEvents auditEvents,
                        AuditSink auditSink) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.props = props;
        this.orgScope = orgScope;
        this.messages = messages;
        this.directory = directory;
        this.biz = biz;
        this.watermarker = watermarker;
        this.auditEvents = auditEvents;
        this.auditSink = auditSink;
    }

    /**
     * 跨组织交付审批通过（来源组织的事件）：创建授权，通知目标组织的组织管理员；事件指定了接收人时直接交付给他们。
     */
    @Transactional
    public String approved(String sourceOrg, String reportId, String title, String targetOrg, String approvalId,
                           Instant expiresAt, List<String> targetAccounts, String sourceEvent) {
        Instant now = clock.instant();
        // 报告已撤销（撤销事件先到，见 SDK 设计 2.6“事件顺序”）：不再授权、不再分发
        Integer revoked = jdbc.queryForObject("SELECT count(*) FROM ntf_report WHERE report_id = ? AND revoked_at IS NOT NULL",
                Integer.class, reportId);
        if (revoked != null && revoked > 0) {
            return null;
        }
        // 授权期限不超过默认期限（评审 Z30：原来没有上限）；业务服务提交时已校验，这里兜底
        Instant max = now.plus(props.getGrantDefaultTtl());
        Instant exp = expiresAt != null && expiresAt.isBefore(max) ? expiresAt : max;
        String id = Ids.next("GRT");
        int n = jdbc.update("""
                INSERT INTO ntf_cross_org_grant (id, org_id, target_org_id, report_id, title, approval_id, status,
                                                 expires_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?, 'ACTIVE', ?, ?) ON CONFLICT (report_id, target_org_id, approval_id) DO NOTHING""",
                id, sourceOrg, targetOrg, reportId, title, approvalId, Timestamp.from(exp), Timestamp.from(now));
        if (n == 0) {
            return null;
        }
        // 跨组织：通知写在目标组织下（换连接、换组织上下文），这是授权流程本身的要求
        orgScope.run(targetOrg, () -> {
            messages.send(Notification.of(Category.GRANT_RECEIVED, Map.of("title", title),
                    Map.of("kind", "grant", "id", id), sourceEvent), Audience.of(targetOrg,
                    List.of(RecipientRule.role(targetOrg, "ORG_ADMIN"))));
            if (targetAccounts != null && !targetAccounts.isEmpty()) {
                // 授权记录在外层事务中尚未提交，内层（另一个连接）看不到它，直接用内存中的值
                deliver(new Grant(id, sourceOrg, targetOrg, reportId, title, approvalId, "ACTIVE", exp, now),
                        targetAccounts, sourceEvent, false);
            }
        });
        return id;
    }

    /** 目标组织的组织管理员指定接收人。 */
    @Transactional
    public int assign(BasiraContext ctx, String grantId, List<String> accountIds) {
        if (accountIds == null || accountIds.isEmpty() || accountIds.size() > 200) {
            throw new BasiraException(SdkErrors.VALIDATION, Msg.of("ntf.grant.recipients"));
        }
        Grant g = load(grantId);
        if (!ctx.orgId().equals(g.targetOrgId())) {
            throw new BasiraException(NtfErrors.GRANT_NOT_FOUND);
        }
        if (!g.active()) {
            throw new BasiraException(NtfErrors.GRANT_INACTIVE);
        }
        return deliver(g, accountIds, "assign:" + Ids.ulid(), true);
    }

    /** 在目标组织的上下文中调用。 */
    private int deliver(Grant g, List<String> accountIds, String sourceEvent, boolean strict) {
        Set<String> wanted = new LinkedHashSet<>(accountIds);
        List<IamClient.AccountInfo> found = directory.byIds(List.copyOf(wanted)).stream()
                .filter(a -> g.targetOrgId().equals(a.orgId())).toList();
        if (strict && found.size() != wanted.size()) {
            throw new BasiraException(NtfErrors.FOREIGN_RECIPIENT);
        }
        Timestamp now = Timestamp.from(clock.instant());
        List<String> added = new ArrayList<>();
        for (IamClient.AccountInfo a : found) {
            int n = jdbc.update("""
                    INSERT INTO ntf_delivery (id, org_id, report_id, report_org_id, grant_id, account_id, require_ack,
                                              status, delivered_at)
                    VALUES (?, ?, ?, ?, ?, ?, FALSE, 'DELIVERED', ?) ON CONFLICT (report_id, account_id) DO NOTHING""",
                    Ids.next("DLV"), g.targetOrgId(), g.reportId(), g.orgId(), g.id(), a.id(), now);
            if (n > 0) {
                added.add(a.id());
            }
        }
        if (!added.isEmpty()) {
            messages.send(Notification.of(Category.GRANT_ASSIGNED, Map.of("title", g.title()),
                    Map.of("kind", "grant", "id", g.id()), sourceEvent), Audience.of(g.targetOrgId(), RecipientRule.accounts(added)));
        }
        return added.size();
    }

    /** 来源组织撤销授权。 */
    @Transactional
    public void revoke(BasiraContext ctx, String grantId, String reason) {
        Grant g = load(grantId);
        if (!ctx.orgId().equals(g.orgId())) {
            throw new BasiraException(NtfErrors.GRANT_NOT_FOUND);
        }
        if (!revokeRow(g, ctx.actorId(), reason)) {
            throw new BasiraException(NtfErrors.GRANT_INACTIVE);
        }
    }

    /** 报告被撤销：该报告的所有有效授权一起撤销（在来源组织的上下文中调用）。 */
    @Transactional
    public int revokeForReport(String reportId) {
        int n = 0;
        for (String id : jdbc.queryForList(
                "SELECT id FROM ntf_cross_org_grant WHERE report_id = ? AND status = 'ACTIVE'", String.class, reportId)) {
            if (revokeRow(load(id), "system", "REPORT_REVOKED")) {
                n++;
            }
        }
        return n;
    }

    private boolean revokeRow(Grant g, String by, String reason) {
        int n = jdbc.update("""
                UPDATE ntf_cross_org_grant SET status = 'REVOKED', revoked_by = ?, revoked_reason = ?
                WHERE id = ? AND org_id = ? AND status = 'ACTIVE'""", by, reason, g.id(), g.orgId());
        if (n == 0) {
            return false;
        }
        orgScope.run(g.targetOrgId(), () -> {
            List<String> accounts = jdbc.queryForList("""
                    UPDATE ntf_delivery SET status = 'REVOKED' WHERE grant_id = ? AND status <> 'REVOKED'
                    RETURNING account_id""", String.class, g.id());
            if (!accounts.isEmpty()) {
                messages.send(Notification.of(Category.GRANT_REVOKED, Map.of("title", g.title()),
                        Map.of("kind", "grant", "id", g.id()), "revoke:" + g.id()),
                        Audience.of(g.targetOrgId(), RecipientRule.accounts(accounts)));
            }
        });
        return true;
    }

    /** 到期的授权标记为 EXPIRED（读取时已按到期时间判断，这里只是让数据与实际一致）。在来源组织的上下文中调用。 */
    @Transactional
    public int expire() {
        return jdbc.update("UPDATE ntf_cross_org_grant SET status = 'EXPIRED' WHERE status = 'ACTIVE' AND expires_at <= ?",
                Timestamp.from(clock.instant()));
    }

    /**
     * @param direction out：本组织发出的；in：本组织收到的。收到的授权，组织管理员（能指定接收人）看到全部，其他人只看到交付给自己的
     */
    public List<Map<String, Object>> list(BasiraContext ctx, String direction) {
        List<Grant> grants;
        if ("out".equals(direction)) {
            require(ctx, READ_OUT);
            grants = query("WHERE org_id = ? ORDER BY created_at DESC LIMIT 200", ctx.orgId());
        } else {
            require(ctx, READ_IN);
            grants = ctx.hasPermission(ASSIGN)
                    ? query("WHERE target_org_id = ? ORDER BY created_at DESC LIMIT 200", ctx.orgId())
                    : query("""
                            WHERE target_org_id = ? AND id IN (SELECT grant_id FROM ntf_delivery WHERE account_id = ?)
                            ORDER BY created_at DESC LIMIT 200""", ctx.orgId(), ctx.actorId());
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Grant g : grants) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", g.id());
            m.put("org_id", g.orgId());
            m.put("target_org_id", g.targetOrgId());
            m.put("report_id", g.reportId());
            m.put("title", g.title());
            m.put("status", g.status());
            m.put("expires_at", g.expiresAt().toString());
            m.put("created_at", g.createdAt().toString());
            out.add(m);
        }
        return out;
    }

    /**
     * 目标组织的用户查看报告快照。校验：授权有效、用户属于目标组织、是接收人（或组织管理员）、不是代管会话。
     * 每次访问发审计事件，组织记为来源组织（来源组织的管理员能看到谁看了报告）。
     */
    @Transactional
    public View view(BasiraContext ctx, String grantId, boolean pdf) {
        require(ctx, READ_IN);
        if (ctx.isDelegated()) {
            throw new BasiraException(SdkErrors.PERMISSION_DENIED);
        }
        Grant g = load(grantId);
        if (!ctx.orgId().equals(g.targetOrgId())) {
            throw new BasiraException(NtfErrors.GRANT_NOT_FOUND); // 来源组织也看得到授权记录，但不能经此查看
        }
        if (!g.active()) {
            throw new BasiraException(NtfErrors.GRANT_INACTIVE);
        }
        boolean recipient = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM ntf_delivery WHERE grant_id = ? AND account_id = ? AND status <> 'REVOKED')",
                Boolean.class, g.id(), ctx.actorId()));
        // 只有接收人能阅读（评审 Z30）：组织管理员能指定接收人，但不能借此阅读；要看就把自己列为接收人，留有记录
        if (!recipient) {
            throw new BasiraException(NtfErrors.NOT_RECIPIENT);
        }
        IamClient.AccountInfo viewer = directory.byId(ctx.actorId()).stream().findFirst()
                .orElseThrow(() -> new BasiraException(SdkErrors.PERMISSION_DENIED));
        String time = WM_TIME.format(clock.instant());
        String full = viewer.displayName() + " · " + viewer.employeeNo() + " · " + ctx.orgId() + " · " + time;
        String ascii = ascii(viewer.employeeNo()) + " | " + ctx.orgId() + " | " + time;
        View v = pdf
                ? new View(null, watermarker.apply(biz.snapshotPdf(g.orgId(), g.reportId(), g.id()), full, ascii), full)
                : new View(biz.snapshot(g.orgId(), g.reportId(), g.id()), null, full);
        jdbc.update("""
                UPDATE ntf_delivery SET status = CASE WHEN status = 'DELIVERED' THEN 'READ' ELSE status END,
                  read_at = COALESCE(read_at, ?) WHERE grant_id = ? AND account_id = ?""",
                Timestamp.from(clock.instant()), g.id(), ctx.actorId());
        auditSink.sendInTransaction(auditEvents.build(ctx, g.orgId(), "ntf.grant:view-report", "report", g.reportId(),
                AuditEvent.Outcome.SUCCESS, null,
                Map.of("grant_id", List.of(g.id()), "format", List.of(pdf ? "pdf" : "json"),
                        "viewer_org_id", List.of(ctx.orgId())), AuditEvent.Level.SENSITIVE));
        return v;
    }

    /** 业务服务反查：授权存在、属于该报告、仍然有效。在来源组织的上下文中调用（服务令牌带 X-Basira-Org-Id）。 */
    public boolean isValid(String grantId, String reportId) {
        List<Grant> g = query("WHERE id = ? AND report_id = ?", grantId, reportId);
        return !g.isEmpty() && g.get(0).active();
    }

    public Grant load(String grantId) {
        List<Grant> g = query("WHERE id = ?", grantId);
        if (g.isEmpty()) {
            throw new BasiraException(NtfErrors.GRANT_NOT_FOUND);
        }
        return g.get(0);
    }

    private List<Grant> query(String where, Object... args) {
        Instant now = clock.instant();
        return jdbc.query("""
                SELECT id, org_id, target_org_id, report_id, title, approval_id, status, expires_at, created_at
                FROM ntf_cross_org_grant""" + " " + where, (rs, i) -> {
            Instant exp = rs.getTimestamp("expires_at").toInstant();
            String status = rs.getString("status");
            if ("ACTIVE".equals(status) && !now.isBefore(exp)) {
                status = "EXPIRED";
            }
            return new Grant(rs.getString("id"), rs.getString("org_id"), rs.getString("target_org_id"),
                    rs.getString("report_id"), rs.getString("title"), rs.getString("approval_id"), status, exp,
                    rs.getTimestamp("created_at").toInstant());
        }, args);
    }

    private static void require(BasiraContext ctx, String permission) {
        if (!ctx.hasPermission(permission)) {
            throw new BasiraException(SdkErrors.PERMISSION_DENIED, Map.of("required", permission));
        }
    }

    private static String ascii(String s) {
        return s == null ? "" : s.replaceAll("[^\\x20-\\x7E]", "?");
    }
}
