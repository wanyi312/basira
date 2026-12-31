package com.basira.biz.approval;

import com.basira.biz.client.Directory;
import com.basira.biz.domain.BizErrors;
import com.basira.biz.support.Json;
import com.basira.biz.support.Sql;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.OperationReason;
import com.basira.sdk.event.EventPublisher;
import com.basira.sdk.iamclient.IamClient;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.id.Ids;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 流程定义（7.2）：平台模板由系统管理员维护；组织管理员基于模板配置本组织的流程（按版本保存，新发起的审批用新版本）。
 * 组织未配置时使用模板。“必须审批”的业务不能关闭审批，也不能没有审批节点。
 *
 * <p>最低要求（评审 Z28）：模板的 {@code min_policy} 规定节点角色必须持有的权限点（内容审批要能阅读审批对象）和最少节点数。
 * 保存时逐个校验节点角色：存在、状态正常、持有这些权限点；组织只能加严。没有持有人或只有一名持有人的角色给出警告。
 */
public class ProcessDefs {

    /** {@code fallbackRole}：该节点没有合格审批人时改由此角色审批（决策 3 方案 B，如上级审核员、业务主管）；为空时按过渡做法由组织管理员兜底。 */
    public record Node(String name, String roleCode, String mode, Integer timeoutHours, String fallbackRole) {
        public Node(String name, String roleCode, String mode, Integer timeoutHours) {
            this(name, roleCode, mode, timeoutHours, null);
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("role_code", roleCode);
            m.put("mode", mode);
            m.put("timeout_hours", timeoutHours);
            if (fallbackRole != null) {
                m.put("fallback_role", fallbackRole);
            }
            return m;
        }
    }

    /** 发起审批时确定的流程：节点为空表示该业务在本组织不需要审批；requiredPermissions 为审批人必须持有的权限点。 */
    public record Plan(String source, int version, List<Node> nodes, List<String> requiredPermissions) {
    }

    /** 模板规定的最低要求。 */
    public record Policy(List<String> requiredPermissions, int minNodes) {
        Map<String, Object> toMap() {
            return Map.of("required_permissions", requiredPermissions, "min_nodes", minNodes);
        }
    }

    /** 保存结果中的警告：节点角色当前没有持有人，或只有一名（此人提交时无人可审批）。 */
    public record Warning(String code, String roleCode) {
    }

    private static final Pattern ROLE = Pattern.compile("[A-Z][A-Z0-9_]{1,47}");
    public static final String TOPIC = "biz.events";
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final Directory directory;
    private final EventPublisher events;

    public ProcessDefs(JdbcTemplate jdbc, ObjectMapper json, Clock clock, Directory directory, EventPublisher events) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
        this.directory = directory;
        this.events = events;
    }

    /** 业务类型的最低要求。 */
    public Policy policy(String bizType) {
        return policyOf(template(bizType));
    }

    private Policy policyOf(Map<String, Object> tpl) {
        try {
            Map<String, Object> m = json.readValue(String.valueOf(tpl.get("min_policy")), new TypeReference<>() { });
            List<String> perms = m.get("required_permissions") instanceof List<?> l ? l.stream().map(String::valueOf).toList()
                    : List.of(ApprovalEngine.ACT);
            int min = m.get("min_nodes") instanceof Number n ? n.intValue() : 1;
            return new Policy(perms, min);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public Plan plan(String bizType) {
        Map<String, Object> tpl = template(bizType);
        List<Map<String, Object>> org = jdbc.queryForList("""
                SELECT id, version, enabled, nodes::text AS nodes FROM biz_process_def WHERE biz_type = ? ORDER BY version DESC LIMIT 1""",
                bizType);
        boolean mandatory = (Boolean) tpl.get("mandatory");
        if (!org.isEmpty()) {
            Map<String, Object> d = org.get(0);
            boolean enabled = mandatory || (Boolean) d.get("enabled");
            return new Plan("org:" + d.get("id"), ((Number) d.get("version")).intValue(),
                    enabled ? nodes((String) d.get("nodes")) : List.of(), policyOf(tpl).requiredPermissions());
        }
        boolean enabled = mandatory || (Boolean) tpl.get("enabled");
        return new Plan("template", ((Number) tpl.get("version")).intValue(), enabled ? nodes((String) tpl.get("nodes")) : List.of(),
                policyOf(tpl).requiredPermissions());
    }

    private Map<String, Object> template(String bizType) {
        List<Map<String, Object>> t = jdbc.queryForList(
                "SELECT mandatory, enabled, version, nodes::text AS nodes, min_policy::text AS min_policy FROM biz_process_template WHERE biz_type = ?", bizType);
        if (t.isEmpty()) {
            throw new IllegalStateException("No process template for " + bizType);
        }
        return t.get(0);
    }

    List<Node> nodes(String text) {
        try {
            List<Map<String, Object>> raw = json.readValue(text, new TypeReference<>() { });
            return raw.stream().map(m -> new Node((String) m.get("name"), (String) m.get("role_code"), (String) m.get("mode"),
                    m.get("timeout_hours") == null ? null : ((Number) m.get("timeout_hours")).intValue(),
                    (String) m.get("fallback_role"))).toList();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public List<Map<String, Object>> templates() {
        return jdbc.query("SELECT * FROM biz_process_template ORDER BY biz_type", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("biz_type", rs.getString("biz_type"));
            m.put("mandatory", rs.getBoolean("mandatory"));
            m.put("enabled", rs.getBoolean("enabled"));
            m.put("nodes", Sql.list(rs, "nodes"));
            m.put("min_policy", Sql.map(rs, "min_policy"));
            m.put("version", rs.getInt("version"));
            m.put("updated_by", rs.getString("updated_by"));
            m.put("updated_at", Sql.iso(rs, "updated_at"));
            return m;
        });
    }

    /** 系统管理员修改平台模板（只改节点和默认开关；“必须审批”的属性由代码确定，不能修改）。 */
    @Transactional
    public Map<String, Object> putTemplate(String bizType, Map<String, Object> body) {
        Map<String, Object> tpl = template(bizType);
        boolean mandatory = (Boolean) tpl.get("mandatory");
        boolean enabled = body.get("enabled") instanceof Boolean b ? b : (Boolean) tpl.get("enabled");
        if (mandatory && !enabled) {
            throw new BasiraException(BizErrors.BAD_REQUEST, Msg.of("biz.process.mandatory", bizType));
        }
        List<Node> nodes = validate(body.get("nodes"), mandatory || enabled);
        // 模板的角色按角色模板校验（各组织的同名角色由模板生成）
        checkRoles(null, nodes, policyOf(tpl), mandatory || enabled);
        jdbc.update("""
                UPDATE biz_process_template SET enabled = ?, nodes = ?, version = version + 1, updated_by = ?, updated_at = ?
                WHERE biz_type = ?""", enabled, Sql.jsonb(nodes.stream().map(Node::toMap).toList()),
                ContextHolder.require().actorId(), Sql.ts(clock.instant()), bizType);
        return templates().stream().filter(m -> bizType.equals(m.get("biz_type"))).findFirst().orElseThrow();
    }

    /** 本组织各业务实际使用的流程（组织配置或模板）。 */
    public List<Map<String, Object>> orgView() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> t : templates()) {
            String type = (String) t.get("biz_type");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("biz_type", type);
            m.put("mandatory", t.get("mandatory"));
            m.put("min_policy", t.get("min_policy"));
            Optional<Map<String, Object>> d = jdbc.query("""
                    SELECT id, version, enabled, nodes::text AS nodes, created_by, created_at, reason FROM biz_process_def
                    WHERE biz_type = ? ORDER BY version DESC LIMIT 1""", (rs, i) -> {
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("source", "org");
                x.put("version", rs.getInt("version"));
                x.put("enabled", rs.getBoolean("enabled"));
                x.put("nodes", nodes(rs.getString("nodes")).stream().map(Node::toMap).toList());
                x.put("updated_by", rs.getString("created_by"));
                x.put("updated_at", Sql.iso(rs, "created_at"));
                x.put("reason", rs.getString("reason"));
                return x;
            }, type).stream().findFirst();
            if (d.isPresent()) {
                m.putAll(d.get());
            } else {
                m.put("source", "template");
                m.put("version", t.get("version"));
                m.put("enabled", t.get("enabled"));
                m.put("nodes", t.get("nodes"));
            }
            out.add(m);
        }
        return out;
    }

    /** 组织管理员保存本组织的流程（新版本）。 */
    @Transactional
    public Map<String, Object> putOrg(String bizType, Map<String, Object> body) {
        Map<String, Object> tpl = template(bizType);
        boolean mandatory = (Boolean) tpl.get("mandatory");
        boolean enabled = !(body.get("enabled") instanceof Boolean b) || b;
        if (mandatory && !enabled) {
            throw new BasiraException(BizErrors.BAD_REQUEST, Msg.of("biz.process.mandatory", bizType));
        }
        List<Node> nodes = validate(body.get("nodes"), enabled);
        String org = ContextHolder.require().orgId();
        List<Warning> warnings = checkRoles(org, nodes, policyOf(tpl), mandatory || enabled);
        String reason = OperationReason.current();
        if (reason == null || reason.isBlank()) {
            reason = Json.text(body, "reason", 2000, false);
        }
        if (reason == null || reason.isBlank()) {
            throw Json.bad("reason");
        }
        Integer v = jdbc.queryForObject("SELECT coalesce(max(version), 0) + 1 FROM biz_process_def WHERE biz_type = ?",
                Integer.class, bizType);
        jdbc.update("""
                INSERT INTO biz_process_def (id, org_id, biz_type, version, enabled, nodes, created_by, created_at, reason)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""", Ids.next("PDF"), org, bizType, v, enabled,
                Sql.jsonb(nodes.stream().map(Node::toMap).toList()), ContextHolder.require().actorId(), Sql.ts(clock.instant()),
                reason.length() > 2000 ? reason.substring(0, 2000) : reason);
        // 流程变更通知本组织的组织管理员和审核员（评审 Z28：变更不再悄无声息）
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("biz_type", bizType);
        d.put("version", v);
        d.put("enabled", enabled);
        d.put("actor_id", ContextHolder.require().actorId());
        events.publish(TOPIC, org + ":" + bizType, "biz.process.changed", d);
        Map<String, Object> out = new LinkedHashMap<>(orgView().stream().filter(m -> bizType.equals(m.get("biz_type"))).findFirst().orElseThrow());
        out.put("warnings", warnings.stream().map(w -> Map.of("code", w.code(), "role_code", w.roleCode())).toList());
        return out;
    }

    /**
     * 逐个校验节点角色：存在、状态正常、持有最低要求的权限点；节点数不少于最低要求。{@code orgId} 为空时按角色模板校验。
     * @return 警告（只对组织流程：角色没有持有人，或只有一名持有人）
     */
    List<Warning> checkRoles(String orgId, List<Node> nodes, Policy policy, boolean required) {
        if (required && nodes.size() < policy.minNodes()) {
            throw new BasiraException(BizErrors.BAD_REQUEST, Msg.of("biz.process.min_nodes", policy.minNodes()));
        }
        if (nodes.isEmpty()) {
            return List.of();
        }
        List<String> codes = nodes.stream().flatMap(n -> java.util.stream.Stream.of(n.roleCode(), n.fallbackRole()))
                .filter(java.util.Objects::nonNull).distinct().toList();
        Map<String, IamClient.RoleInfo> found = new LinkedHashMap<>();
        directory.roles(orgId, codes).forEach(r -> found.put(r.code(), r));
        List<Warning> warnings = new ArrayList<>();
        for (String code : codes) {
            IamClient.RoleInfo r = found.get(code);
            if (r == null) {
                throw new BasiraException(BizErrors.BAD_REQUEST, Msg.of("biz.process.role_unknown", code));
            }
            if (!"ACTIVE".equals(r.status())) {
                throw new BasiraException(BizErrors.BAD_REQUEST, Msg.of("biz.process.role_disabled", code));
            }
            List<String> missing = policy.requiredPermissions().stream()
                    .filter(p -> r.permissions() == null || !r.permissions().contains(p)).toList();
            if (!missing.isEmpty()) {
                throw new BasiraException(BizErrors.BAD_REQUEST, Msg.of("biz.process.role_lacks", code, String.join(", ", missing)));
            }
            if (orgId != null && r.holders() != null) {
                if (r.holders() == 0) {
                    warnings.add(new Warning("NO_HOLDERS", code));
                } else if (r.holders() == 1) {
                    warnings.add(new Warning("SINGLE_HOLDER", code));
                }
            }
        }
        return warnings;
    }

    private List<Node> validate(Object raw, boolean required) {
        List<Map<String, Object>> list = Json.maps(raw, "nodes");
        if ((required && list.isEmpty()) || list.size() > 10) {
            throw Json.bad("nodes");
        }
        List<Node> out = new ArrayList<>();
        for (Map<String, Object> n : list) {
            String name = Json.text(n, "name", 64, true);
            String role = Json.text(n, "role_code", 48, true);
            String mode = n.get("mode") == null ? "ANY" : String.valueOf(n.get("mode"));
            if (!ROLE.matcher(role).matches() || !List.of("ANY", "ALL").contains(mode)) {
                throw Json.bad("nodes");
            }
            String fallback = Json.text(n, "fallback_role", 48, false);
            if (fallback != null && (fallback.isBlank() || !ROLE.matcher(fallback).matches() || fallback.equals(role))) {
                throw Json.bad("nodes");
            }
            out.add(new Node(name, role, mode, Json.integer(n, "timeout_hours", 1, 24 * 30, false), fallback));
        }
        return out;
    }
}
