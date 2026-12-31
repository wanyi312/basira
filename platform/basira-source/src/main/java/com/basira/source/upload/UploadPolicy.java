package com.basira.source.upload;

import com.basira.source.config.SourceProperties;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 组织上传策略：每日上传总量、允许的最高密级。系统管理员维护；没有记录的组织用默认值。 */
@Component
public class UploadPolicy {

    public record Policy(String orgId, long dailyBytes, String maxClassification, boolean isDefault) {
    }

    private final JdbcTemplate jdbc;
    private final SourceProperties props;

    public UploadPolicy(JdbcTemplate jdbc, SourceProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    public List<String> levels() {
        return props.getClassificationLevels();
    }

    /** 没有单独设置的组织使用的默认配额（配置文件）。 */
    public Policy defaults() {
        return new Policy(null, props.getUpload().getDefaultDailyBytes(), props.getUpload().getDefaultMaxClassification(), true);
    }

    public Policy of(String orgId) {
        List<Policy> r = jdbc.query("SELECT daily_bytes, max_classification FROM src_upload_policy WHERE org_id = ?",
                (rs, i) -> new Policy(orgId, rs.getLong(1), rs.getString(2), false), orgId);
        return r.isEmpty() ? new Policy(orgId, props.getUpload().getDefaultDailyBytes(),
                props.getUpload().getDefaultMaxClassification(), true) : r.get(0);
    }

    /** 密级是否已定义，且不高于上限。 */
    public boolean allowed(String classification, String max) {
        int c = levels().indexOf(classification);
        int m = levels().indexOf(max);
        return c >= 0 && m >= 0 && c <= m;
    }

    public void put(String orgId, long dailyBytes, String maxClassification, String by, Instant at) {
        jdbc.update("""
                INSERT INTO src_upload_policy (org_id, daily_bytes, max_classification, updated_at, updated_by) VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (org_id) DO UPDATE SET daily_bytes = EXCLUDED.daily_bytes,
                  max_classification = EXCLUDED.max_classification, updated_at = EXCLUDED.updated_at, updated_by = EXCLUDED.updated_by""",
                orgId, dailyBytes, maxClassification, Timestamp.from(at), by);
    }

    public List<Map<String, Object>> list() {
        return jdbc.query("SELECT org_id, daily_bytes, max_classification, updated_at, updated_by FROM src_upload_policy ORDER BY org_id",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("org_id", rs.getString(1));
                    m.put("daily_bytes", rs.getLong(2));
                    m.put("max_classification", rs.getString(3));
                    m.put("updated_at", rs.getTimestamp(4).toInstant());
                    m.put("updated_by", rs.getString(5));
                    return m;
                });
    }
}
