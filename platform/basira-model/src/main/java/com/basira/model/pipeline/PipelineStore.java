package com.basira.model.pipeline;

import com.basira.model.domain.ModelErrors;
import com.basira.model.support.Sql;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import com.basira.sdk.core.id.Ids;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 流水线定义（平台级配置，有版本）。选择规则：已发布的版本中，组织专用的优先于平台默认，同一编码取最新版本。
 * 发布某个版本时，同一编码（同一组织范围）的其他已发布版本退役，回滚即重新发布旧版本。
 */
public class PipelineStore {

    private static final Pattern CODE = Pattern.compile("[a-z][a-z0-9_.-]{1,47}");
    private static final Pattern SOURCE_TYPE = Pattern.compile("[a-z][a-z0-9_]{1,23}");

    public record Pipeline(String id, String code, int version, String orgId, List<String> appliesTo, PipelineDef def,
                           String status) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;

    public PipelineStore(JdbcTemplate jdbc, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    public Optional<Pipeline> select(String orgId, String sourceType) {
        return jdbc.query("""
                SELECT * FROM me_pipeline WHERE status = 'PUBLISHED' AND ? = ANY(applies_to)
                  AND (org_id IS NULL OR org_id = ?)
                ORDER BY (org_id IS NULL), version DESC LIMIT 1""", (rs, i) -> row(rs), sourceType, orgId).stream().findFirst();
    }

    /** 指定编码：组织专用优先；version 为空取已发布的最新版本，指定版本时可以是任何非草稿版本。 */
    public Optional<Pipeline> byCode(String orgId, String code, Integer version) {
        if (version == null) {
            return jdbc.query("""
                    SELECT * FROM me_pipeline WHERE code = ? AND status = 'PUBLISHED' AND (org_id IS NULL OR org_id = ?)
                    ORDER BY (org_id IS NULL), version DESC LIMIT 1""", (rs, i) -> row(rs), code, orgId).stream().findFirst();
        }
        return jdbc.query("""
                SELECT * FROM me_pipeline WHERE code = ? AND version = ? AND status <> 'DRAFT' AND (org_id IS NULL OR org_id = ?)
                ORDER BY (org_id IS NULL) LIMIT 1""", (rs, i) -> row(rs), code, version, orgId).stream().findFirst();
    }

    public List<Map<String, Object>> list() {
        return jdbc.query("SELECT * FROM me_pipeline ORDER BY code, coalesce(org_id, ''), version DESC", (rs, i) -> view(row(rs)));
    }

    /** 新建一个草稿版本（编号为该编码、该组织范围内的最大版本 + 1）。 */
    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> create(Map<String, Object> body, String actor) {
        String code = body.get("code") instanceof String s ? s : null;
        String orgId = body.get("org_id") instanceof String s && !s.isBlank() ? s : null;
        if (code == null || !CODE.matcher(code).matches()) {
            throw bad("code");
        }
        if (!(body.get("applies_to") instanceof List<?> types) || types.isEmpty()
                || !types.stream().allMatch(t -> t instanceof String s && SOURCE_TYPE.matcher(s).matches())) {
            throw bad("applies_to");
        }
        PipelineDef def;
        try {
            def = PipelineDef.parse(body.get("definition") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of());
        } catch (IllegalArgumentException e) {
            throw new BasiraException(ModelErrors.BAD_REQUEST, Msg.of("me.pipeline.invalid", e.getMessage()));
        }
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtext(?))", "me_pipeline:" + code);
        Integer max = jdbc.queryForObject("SELECT max(version) FROM me_pipeline WHERE code = ? AND coalesce(org_id, '') = ?",
                Integer.class, code, orgId == null ? "" : orgId);
        int version = max == null ? 1 : max + 1;
        String id = Ids.next("PL");
        jdbc.update("""
                INSERT INTO me_pipeline (id, code, version, org_id, applies_to, definition, status, created_at, created_by)
                VALUES (?, ?, ?, ?, ?, ?, 'DRAFT', ?, ?)""", id, code, version, orgId,
                Sql.array(((List<String>) types)), Sql.jsonb(def.toMap()), Sql.ts(clock.instant()), actor);
        return get(id);
    }

    @Transactional
    public Map<String, Object> publish(String id) {
        Pipeline p = find(id);
        if ("PUBLISHED".equals(p.status())) {
            return view(p);
        }
        jdbc.update("""
                UPDATE me_pipeline SET status = 'RETIRED'
                WHERE code = ? AND coalesce(org_id, '') = ? AND status = 'PUBLISHED'""", p.code(),
                p.orgId() == null ? "" : p.orgId());
        jdbc.update("UPDATE me_pipeline SET status = 'PUBLISHED' WHERE id = ?", id);
        return get(id);
    }

    @Transactional
    public Map<String, Object> retire(String id) {
        find(id);
        jdbc.update("UPDATE me_pipeline SET status = 'RETIRED' WHERE id = ?", id);
        return get(id);
    }

    public Map<String, Object> get(String id) {
        return view(find(id));
    }

    private Pipeline find(String id) {
        return jdbc.query("SELECT * FROM me_pipeline WHERE id = ?", (rs, i) -> row(rs), id).stream().findFirst()
                .orElseThrow(() -> new BasiraException(ModelErrors.CONFIG_NOT_FOUND));
    }

    private Pipeline row(ResultSet rs) throws SQLException {
        Map<String, Object> def;
        try {
            def = json.readValue(rs.getString("definition"), new TypeReference<Map<String, Object>>() { });
        } catch (Exception e) {
            throw new IllegalStateException("Unreadable pipeline " + rs.getString("id"), e);
        }
        return new Pipeline(rs.getString("id"), rs.getString("code"), rs.getInt("version"), rs.getString("org_id"),
                List.of((String[]) rs.getArray("applies_to").getArray()), PipelineDef.parse(def), rs.getString("status"));
    }

    private static Map<String, Object> view(Pipeline p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", p.id());
        m.put("code", p.code());
        m.put("version", p.version());
        m.put("org_id", p.orgId());
        m.put("applies_to", p.appliesTo());
        m.put("definition", p.def().toMap());
        m.put("status", p.status());
        return m;
    }

    private static BasiraException bad(String field) {
        return new BasiraException(ModelErrors.BAD_REQUEST, Msg.of("me.field", field));
    }
}
