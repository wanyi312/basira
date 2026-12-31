package com.basira.source.collect;

import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.event.EventPublisher;
import com.basira.source.adapter.SourceAdapter;
import com.basira.source.domain.SourceErrors;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 信源配置和采集区域的维护（系统管理员）。 */
@Component
public class SourceAdmin {

    private static final Pattern DOMAIN = Pattern.compile("(?=.{1,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)*[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?");
    private static final Pattern ID = Pattern.compile("[A-Z0-9][A-Z0-9_-]{2,39}");

    public record SourceInput(String id, String type, String adapter, String name, JsonNode config, String credentialRef,
                              List<String> egressDomains, Integer scheduleSeconds, Integer rateLimitPerMin,
                              Integer dailyCallLimit, String defaultReliability, Boolean enabled, Integer version) {
    }

    public record AreaInput(String name, Double centerLat, Double centerLng, Integer radiusKm, List<String> sourceIds,
                            Boolean enabled) {
    }

    private final JdbcTemplate jdbc;
    private final SourceRepository repo;
    private final AdapterRegistry adapters;
    private final EventPublisher events;
    private final ObjectMapper json;
    private final Clock clock;

    public SourceAdmin(JdbcTemplate jdbc, SourceRepository repo, AdapterRegistry adapters, EventPublisher events,
                       ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.repo = repo;
        this.adapters = adapters;
        this.events = events;
        this.json = json;
        this.clock = clock;
    }

    public SourceRecord get(String id) {
        return repo.find(id).orElseThrow(() -> new BasiraException(SourceErrors.SOURCE_NOT_FOUND));
    }

    @Transactional
    public SourceRecord create(SourceInput in, String by) {
        SourceAdapter a = validate(in);
        String id = in.id() == null || in.id().isBlank() ? Ids.next("SRC") : in.id();
        if (!ID.matcher(id).matches()) {
            throw invalid("src.source.id");
        }
        if (repo.find(id).isPresent()) {
            throw new BasiraException(SdkErrors.VERSION_CONFLICT, Map.of("id", id));
        }
        boolean enabled = in.enabled() == null || in.enabled();
        Instant now = clock.instant();
        jdbc.update("""
                INSERT INTO src_source (id, type, adapter, name, mode, config, credential_ref, egress_domains, schedule_seconds,
                  rate_limit_per_min, daily_call_limit, default_reliability, status, status_changed_at, enabled, next_run_at,
                  created_at, updated_at, updated_by)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                id, in.type(), in.adapter(), in.name().strip(), a.mode().name(), write(in.config()), blank(in.credentialRef()),
                array(domains(in)), in.scheduleSeconds(), in.rateLimitPerMin(), in.dailyCallLimit(), in.defaultReliability(),
                enabled ? "UNKNOWN" : "MAINTENANCE", Timestamp.from(now), enabled, Timestamp.from(now), Timestamp.from(now),
                Timestamp.from(now), by);
        return get(id);
    }

    /** 修改配置（乐观锁）。启用状态用 enable/disable 修改。 */
    @Transactional
    public SourceRecord update(String id, SourceInput in, String by) {
        SourceRecord cur = get(id);
        if (in.version() == null || in.version() != cur.version()) {
            throw new BasiraException(SdkErrors.VERSION_CONFLICT, Map.of("version", cur.version()));
        }
        SourceAdapter a = validate(in);
        int n = jdbc.update("""
                UPDATE src_source SET type = ?, adapter = ?, name = ?, mode = ?, config = ?::jsonb, credential_ref = ?,
                  egress_domains = ?, schedule_seconds = ?, rate_limit_per_min = ?, daily_call_limit = ?,
                  default_reliability = ?, version = version + 1, updated_at = ?, updated_by = ?, next_run_at = ?
                WHERE id = ? AND version = ?""",
                in.type(), in.adapter(), in.name().strip(), a.mode().name(), write(in.config()), blank(in.credentialRef()),
                array(domains(in)), in.scheduleSeconds(), in.rateLimitPerMin(), in.dailyCallLimit(), in.defaultReliability(),
                Timestamp.from(clock.instant()), by, Timestamp.from(clock.instant()), id, cur.version());
        if (n == 0) {
            throw new BasiraException(SdkErrors.VERSION_CONFLICT);
        }
        return get(id);
    }

    /** 启用：回到 UNKNOWN，立即采集一轮。停用：进入 MAINTENANCE，采集器释放租约。都发出健康状态事件。 */
    @Transactional
    public SourceRecord setEnabled(String id, boolean enabled, String by) {
        SourceRecord cur = get(id);
        if (cur.enabled() == enabled) {
            return cur;
        }
        String status = enabled ? "UNKNOWN" : "MAINTENANCE";
        Instant now = clock.instant();
        jdbc.update("""
                UPDATE src_source SET enabled = ?, status = ?, status_detail = '{}'::jsonb, status_changed_at = ?,
                  consecutive_failures = 0, next_run_at = ?, updated_at = ?, updated_by = ?, version = version + 1 WHERE id = ?""",
                enabled, status, Timestamp.from(now), Timestamp.from(now), Timestamp.from(now), by, id);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("source_id", id);
        d.put("source_name", cur.name());
        d.put("source_type", cur.type());
        d.put("status", status);
        d.put("previous", cur.status());
        d.put("by", by);
        events.publish(FetchRunner.EVENTS, id, "source.health-changed", d);
        return get(id);
    }

    private SourceAdapter validate(SourceInput in) {
        List<String> bad = new ArrayList<>();
        SourceAdapter a = in.adapter() == null ? null : adapters.find(in.adapter()).orElse(null);
        if (a == null) {
            throw invalid("src.source.adapter", String.valueOf(in.adapter()));
        }
        if (!a.type().equals(in.type())) {
            throw invalid("src.source.type", a.type());
        }
        if (in.name() == null || in.name().isBlank() || in.name().length() > 128) {
            bad.add("name");
        }
        if (in.scheduleSeconds() == null || in.scheduleSeconds() < 5) {
            bad.add("schedule_seconds");
        }
        if (in.rateLimitPerMin() != null && in.rateLimitPerMin() <= 0 || in.dailyCallLimit() != null && in.dailyCallLimit() <= 0) {
            bad.add("limits");
        }
        if (in.defaultReliability() == null || !in.defaultReliability().matches("[A-F]")) {
            bad.add("default_reliability");
        }
        if (in.credentialRef() != null && !in.credentialRef().isBlank() && !CredentialStore.validRef(in.credentialRef())) {
            bad.add("credential_ref");
        }
        List<String> domains = domains(in);
        if (domains.isEmpty() || domains.stream().anyMatch(d -> !DOMAIN.matcher(d).matches())) {
            bad.add("egress_domains");
        }
        JsonNode cfg = in.config() == null ? json.createObjectNode() : in.config();
        if (!cfg.isObject()) {
            bad.add("config");
        } else {
            bad.addAll(a.validateConfig(cfg).stream().map(e -> "config." + e).toList());
            // 配置中出现的每个地址都必须在登记的出口域名内
            for (String url : urls(cfg)) {
                try {
                    String host = URI.create(url.replaceAll("\\{[a-z_]+}", "0")).getHost();
                    if (!EgressHttpClient.allowed(host, domains)) {
                        bad.add("config.url:" + host);
                    }
                } catch (IllegalArgumentException e) {
                    bad.add("config.url");
                }
            }
        }
        if (!bad.isEmpty()) {
            throw invalid("src.source.fields", String.join(", ", bad));
        }
        return a;
    }

    private static List<String> urls(JsonNode n) {
        List<String> out = new ArrayList<>();
        if (n.isTextual()) {
            String s = n.asText().toLowerCase(Locale.ROOT);
            if (s.startsWith("http://") || s.startsWith("https://") || s.startsWith("ws://") || s.startsWith("wss://")) {
                out.add(n.asText());
            }
        } else if (n.isContainerNode()) {
            for (Iterator<JsonNode> it = n.elements(); it.hasNext(); ) {
                out.addAll(urls(it.next()));
            }
        }
        return out;
    }

    private static List<String> domains(SourceInput in) {
        return in.egressDomains() == null ? List.of()
                : in.egressDomains().stream().map(d -> d == null ? "" : d.strip().toLowerCase(Locale.ROOT)).distinct().toList();
    }

    // ---------- 采集区域 ----------

    public List<Map<String, Object>> areas() {
        return jdbc.query("SELECT id, name, center_lat, center_lng, radius_km, source_ids, enabled FROM src_collection_area ORDER BY name",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString("id"));
                    m.put("name", rs.getString("name"));
                    m.put("center_lat", rs.getDouble("center_lat"));
                    m.put("center_lng", rs.getDouble("center_lng"));
                    m.put("radius_km", rs.getInt("radius_km"));
                    m.put("source_ids", SourceRepository.strings(rs.getArray("source_ids")));
                    m.put("enabled", rs.getBoolean("enabled"));
                    return m;
                });
    }

    @Transactional
    public String createArea(AreaInput in, String by) {
        validateArea(in);
        String id = Ids.next("AREA");
        jdbc.update("""
                INSERT INTO src_collection_area (id, name, center_lat, center_lng, radius_km, source_ids, enabled, updated_at, updated_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""", id, in.name().strip(), in.centerLat(), in.centerLng(), in.radiusKm(),
                array(in.sourceIds()), in.enabled() == null || in.enabled(), Timestamp.from(clock.instant()), by);
        return id;
    }

    @Transactional
    public void updateArea(String id, AreaInput in, String by) {
        validateArea(in);
        int n = jdbc.update("""
                UPDATE src_collection_area SET name = ?, center_lat = ?, center_lng = ?, radius_km = ?, source_ids = ?,
                  enabled = ?, updated_at = ?, updated_by = ? WHERE id = ?""", in.name().strip(), in.centerLat(), in.centerLng(),
                in.radiusKm(), array(in.sourceIds()), in.enabled() == null || in.enabled(), Timestamp.from(clock.instant()), by, id);
        if (n == 0) {
            throw new BasiraException(SourceErrors.AREA_NOT_FOUND);
        }
    }

    private void validateArea(AreaInput in) {
        boolean ok = in.name() != null && !in.name().isBlank() && in.name().length() <= 64
                && in.centerLat() != null && in.centerLat() >= -90 && in.centerLat() <= 90
                && in.centerLng() != null && in.centerLng() >= -180 && in.centerLng() <= 180
                && in.radiusKm() != null && in.radiusKm() >= 1 && in.radiusKm() <= 500
                && in.sourceIds() != null && !in.sourceIds().isEmpty();
        if (!ok) {
            throw new BasiraException(SourceErrors.BAD_AREA, Msg.of("src.area.fields"));
        }
        for (String s : in.sourceIds()) {
            if (repo.find(s).isEmpty()) {
                throw new BasiraException(SourceErrors.BAD_AREA, Msg.of("src.area.source", s));
            }
        }
    }

    // ---------- 工具 ----------

    private java.sql.Array array(List<String> values) {
        return jdbc.execute((java.sql.Connection c) -> c.createArrayOf("varchar", values.toArray()));
    }

    private String write(JsonNode n) {
        try {
            return json.writeValueAsString(n == null ? json.createObjectNode() : n);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static BasiraException invalid(String key, Object... args) {
        return new BasiraException(SourceErrors.BAD_SOURCE, Msg.of(key, args));
    }
}
