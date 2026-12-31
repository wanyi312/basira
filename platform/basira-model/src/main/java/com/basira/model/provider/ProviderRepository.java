package com.basira.model.provider;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;

public class ProviderRepository {

    private final JdbcTemplate jdbc;

    public ProviderRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Provider> forCapability(String capability) {
        return jdbc.query("SELECT * FROM me_provider WHERE capability = ? AND status <> 'DISABLED' ORDER BY priority, id",
                (rs, i) -> row(rs), capability);
    }

    public List<Provider> all() {
        return jdbc.query("SELECT * FROM me_provider ORDER BY capability, priority, id", (rs, i) -> row(rs));
    }

    public Optional<Provider> find(String id) {
        return jdbc.query("SELECT * FROM me_provider WHERE id = ?", (rs, i) -> row(rs), id).stream().findFirst();
    }

    public boolean externalPublicAllowed(String capability) {
        return jdbc.query("SELECT external_public_allowed FROM me_capability_setting WHERE capability = ?",
                (rs, i) -> rs.getBoolean(1), capability).stream().findFirst().orElse(false);
    }

    static Provider row(ResultSet rs) throws SQLException {
        float rtf = rs.getFloat("rtf");
        Float r = rs.wasNull() ? null : rtf;
        return new Provider(rs.getString("id"), rs.getString("capability"), rs.getString("name"), rs.getString("kind"),
                rs.getString("api_style"), rs.getString("network"), rs.getString("max_classification"),
                rs.getString("endpoint"), rs.getString("credential_ref"), rs.getString("model_name"),
                rs.getString("model_version"), rs.getString("model_family"), rs.getInt("priority"), rs.getInt("weight"),
                rs.getInt("rollout_percent"), rs.getInt("timeout_base_ms"), r, rs.getInt("concurrency"),
                rs.getString("status"), rs.getInt("version"), rs.getString("usage"), integer(rs, "rpm_limit"),
                rs.getObject("tpm_limit") == null ? null : rs.getLong("tpm_limit"), extras(rs.getString("extra_params")),
                rs.getString("query_template"), rs.getString("document_template"));
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private static java.util.Map<String, Object> extras(String s) {
        if (s == null) {
            return null;
        }
        try {
            return java.util.Collections.unmodifiableMap(JSON.readValue(s,
                    new com.fasterxml.jackson.core.type.TypeReference<java.util.LinkedHashMap<String, Object>>() { }));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("me_provider.extra_params is not a JSON object", e);
        }
    }

    private static Integer integer(ResultSet rs, String col) throws SQLException {
        int v = rs.getInt(col);
        return rs.wasNull() ? null : v;
    }

}
