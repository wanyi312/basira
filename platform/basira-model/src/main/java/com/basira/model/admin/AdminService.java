package com.basira.model.admin;

import com.basira.model.capability.Capabilities;
import com.basira.model.config.ModelProperties;
import com.basira.model.domain.ModelErrors;
import com.basira.model.prompt.PromptStore;
import com.basira.model.provider.CapacityGate;
import com.basira.model.provider.CircuitBreakers;
import com.basira.model.provider.CredentialStore;
import com.basira.model.provider.Provider;
import com.basira.model.provider.ProviderLimiter;
import com.basira.model.provider.ProviderRepository;
import com.basira.model.support.Sql;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.id.Ids;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** 管理台（系统管理员）：提供方、能力设置、提示词、用量、健康状态（第 8 章）。都是平台级配置。 */
public class AdminService {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9 ._:/-]{0,63}");
    private static final Pattern FAMILY = Pattern.compile("[a-z0-9_-]{1,32}");
    private static final Set<String> STATUSES = Set.of("ACTIVE", "CANARY", "DISABLED");
    private static final Set<String> USAGES = Set.of("ALL", "PIPELINE", "INTERACTIVE");

    private final JdbcTemplate jdbc;
    private final ProviderRepository providers;
    private final CircuitBreakers breakers;
    private final ModelProperties props;
    private final Clock clock;
    private final CapacityGate gate;
    private final ProviderLimiter limiter;
    private final CredentialStore credentials;

    public AdminService(JdbcTemplate jdbc, ProviderRepository providers, CircuitBreakers breakers, ModelProperties props,
                        Clock clock, CapacityGate gate, ProviderLimiter limiter, CredentialStore credentials) {
        this.gate = gate;
        this.limiter = limiter;
        this.credentials = credentials;
        this.jdbc = jdbc;
        this.providers = providers;
        this.breakers = breakers;
        this.props = props;
        this.clock = clock;
    }

    // ---------- 提供方 ----------

    public List<Map<String, Object>> providers() {
        return providers.all().stream().map(this::view).toList();
    }

    @Transactional
    public Map<String, Object> createProvider(Map<String, Object> b) {
        String capability = str(b, "capability");
        if (capability == null || !Capabilities.CONFIGURABLE.contains(capability)) {
            throw bad("capability");
        }
        // HTTP：模型引擎直接调用（OpenAI 兼容接口）；WORKER：投递给外部工作节点（无地址，只能是内网）
        String kind = str(b, "kind") == null ? "HTTP" : str(b, "kind");
        if (!"HTTP".equals(kind) && !"WORKER".equals(kind)) {
            throw bad("kind");
        }
        String id = Ids.next("PRV");
        Instant now = clock.instant();
        Fields f = fields(b, null, kind);
        jdbc.update("""
                INSERT INTO me_provider (id, capability, name, kind, api_style, network, max_classification, endpoint,
                  credential_ref, model_name, model_version, model_family, priority, weight, rollout_percent,
                  timeout_base_ms, rtf, concurrency, status, usage, rpm_limit, tpm_limit, extra_params, query_template,
                  document_template, updated_at, updated_by)
                VALUES (?, ?, ?, ?, 'OPENAI', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?)""",
                id, capability, f.name, kind, f.network, f.maxClassification, f.endpoint, f.credentialRef, f.modelName,
                f.modelVersion, f.modelFamily, f.priority, f.weight, f.rollout, f.timeoutMs, f.rtf, f.concurrency, f.status,
                f.usage, f.rpm, f.tpm, f.extra, f.queryTemplate, f.documentTemplate, Sql.ts(now), actor());
        return view(providers.find(id).orElseThrow());
    }

    /** 修改（含灰度比例、一键停用）。带 expected_version；能力、类型不能修改。修改后该提供方的熔断状态重置。 */
    @Transactional
    public Map<String, Object> updateProvider(String id, Map<String, Object> b) {
        Provider cur = providers.find(id).orElseThrow(() -> new BasiraException(ModelErrors.CONFIG_NOT_FOUND));
        if (cur.builtin()) {
            throw new BasiraException(ModelErrors.STATE, Msg.of("me.provider.builtin"));
        }
        if (!(b.get("expected_version") instanceof Number v) || v.intValue() != cur.version()) {
            throw new BasiraException(ModelErrors.VERSION_CONFLICT);
        }
        Fields f = fields(b, cur);
        int n = jdbc.update("""
                UPDATE me_provider SET name = ?, network = ?, max_classification = ?, endpoint = ?, credential_ref = ?,
                  model_name = ?, model_version = ?, model_family = ?, priority = ?, weight = ?, rollout_percent = ?,
                  timeout_base_ms = ?, rtf = ?, concurrency = ?, status = ?, usage = ?, rpm_limit = ?, tpm_limit = ?,
                  extra_params = ?::jsonb, query_template = ?, document_template = ?, version = version + 1, updated_at = ?, updated_by = ?
                WHERE id = ? AND version = ?""", f.name, f.network, f.maxClassification, f.endpoint, f.credentialRef,
                f.modelName, f.modelVersion, f.modelFamily, f.priority, f.weight, f.rollout, f.timeoutMs, f.rtf,
                f.concurrency, f.status, f.usage, f.rpm, f.tpm, f.extra, f.queryTemplate, f.documentTemplate, Sql.ts(clock.instant()),
                actor(), id, cur.version());
        if (n == 0) {
            throw new BasiraException(ModelErrors.VERSION_CONFLICT);
        }
        breakers.reset(id);
        limiter.reset(id);
        return view(providers.find(id).orElseThrow());
    }

    private record Fields(String name, String network, String maxClassification, String endpoint, String credentialRef,
                          String modelName, String modelVersion, String modelFamily, int priority, int weight, int rollout,
                          int timeoutMs, Float rtf, int concurrency, String status, String usage, Integer rpm, Long tpm,
                          String extra, String queryTemplate, String documentTemplate) {
    }

    private Fields fields(Map<String, Object> b, Provider cur) {
        return fields(b, cur, cur == null ? "HTTP" : cur.kind());
    }

    private Fields fields(Map<String, Object> b, Provider cur, String kind) {
        String name = pick(b, "name", cur == null ? null : cur.name());
        String network = pick(b, "network", cur == null ? null : cur.network());
        String level = pick(b, "max_classification", cur == null ? null : cur.maxClassification());
        String endpoint = pick(b, "endpoint", cur == null ? null : cur.endpoint());
        String cred = b.containsKey("credential_ref") ? str(b, "credential_ref") : cur == null ? null : cur.credentialRef();
        String model = pick(b, "model_name", cur == null ? null : cur.modelName());
        String modelVersion = pick(b, "model_version", cur == null ? null : cur.modelVersion());
        String family = b.containsKey("model_family") ? str(b, "model_family") : cur == null ? null : cur.modelFamily();
        String status = pick(b, "status", cur == null ? "ACTIVE" : cur.status());
        if (name == null || !NAME.matcher(name).matches()) {
            throw bad("name");
        }
        if (!"INTERNAL".equals(network) && !"EXTERNAL".equals(network)) {
            throw bad("network");
        }
        if (level == null || !props.getClassificationLevels().contains(level)) {
            throw bad("max_classification");
        }
        // 外部提供方允许的最高密级不能高于外部密级上限（默认 INTERNAL），也不能是最高档（4.2）
        if ("EXTERNAL".equals(network) && !props.externalPermits(level)) {
            throw bad("max_classification");
        }
        if ("WORKER".equals(kind)) {
            if (endpoint != null && b.containsKey("endpoint")) {
                throw bad("endpoint");
            }
            if (!"INTERNAL".equals(network)) {
                throw bad("network");
            }
        } else if (endpoint == null || !validEndpoint(endpoint)) {
            throw bad("endpoint");
        }
        if (cred != null && !CredentialStore.validRef(cred)) {
            throw bad("credential_ref");
        }
        if (model == null || model.isBlank() || model.length() > 64 || modelVersion == null || modelVersion.isBlank()
                || modelVersion.length() > 32) {
            throw bad("model_name/model_version");
        }
        if (family != null && !FAMILY.matcher(family).matches()) {
            throw bad("model_family");
        }
        if (!STATUSES.contains(status)) {
            throw bad("status");
        }
        int priority = num(b, "priority", cur == null ? 100 : cur.priority(), 0, 10_000);
        int weight = num(b, "weight", cur == null ? 100 : cur.weight(), 1, 10_000);
        int rollout = num(b, "rollout_percent", cur == null ? 100 : cur.rolloutPercent(), 0, 100);
        int timeout = num(b, "timeout_base_ms", cur == null ? 60_000 : cur.timeoutBaseMs(), 1000, 3_600_000);
        int concurrency = num(b, "concurrency", cur == null ? 4 : cur.concurrency(), 1, 10_000);
        Float rtf = b.containsKey("rtf") ? (b.get("rtf") instanceof Number n ? n.floatValue() : null)
                : cur == null ? null : cur.rtf();
        if (rtf != null && (rtf <= 0 || rtf > 100)) {
            throw bad("rtf");
        }
        String usage = pick(b, "usage", cur == null ? "ALL" : cur.usage());
        if (!USAGES.contains(usage)) {
            throw bad("usage");
        }
        Integer rpm = b.containsKey("rpm_limit") ? optionalNum(b, "rpm_limit", 1_000_000_000L).map(Long::intValue).orElse(null)
                : cur == null ? null : cur.rpmLimit();
        Long tpm = b.containsKey("tpm_limit") ? optionalNum(b, "tpm_limit", 1_000_000_000_000L).orElse(null)
                : cur == null ? null : cur.tpmLimit();
        Object rawExtra = b.containsKey("extra_params") ? b.get("extra_params") : cur == null ? null : cur.extraParams();
        return new Fields(name, network, level, endpoint, cred, model, modelVersion, family, priority, weight, rollout,
                timeout, rtf, concurrency, status, usage, rpm, tpm, extraParams(rawExtra),
                template(b, "query_template", cur == null ? null : cur.queryTemplate()),
                template(b, "document_template", cur == null ? null : cur.documentTemplate()));
    }

    /** 向量输入模板（16.11）：可为空；不为空时必须包含 {text}，不超过 2000 个字符。空字符串表示清除。 */
    private static String template(Map<String, Object> b, String key, String current) {
        if (!b.containsKey(key)) {
            return current;
        }
        Object v = b.get(key);
        if (v == null || (v instanceof String s && s.isEmpty())) {
            return null;
        }
        if (!(v instanceof String s) || !s.contains("{text}") || s.length() > 2000) {
            throw bad(key);
        }
        return s;
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private static final Pattern PARAM_KEY = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]{0,63}");

    /**
     * 附加请求参数（16.8）：JSON 对象，最多 32 个键、序列化后不超过 4 KB；不能包含决定调用本身的键（model、messages 等）。
     * 空对象等同于没有。
     */
    private static String extraParams(Object v) {
        if (v == null) {
            return null;
        }
        if (!(v instanceof Map<?, ?> m)) {
            throw bad("extra_params");
        }
        if (m.isEmpty()) {
            return null;
        }
        if (m.size() > 32) {
            throw bad("extra_params");
        }
        for (Object k : m.keySet()) {
            if (!(k instanceof String key) || !PARAM_KEY.matcher(key).matches() || Provider.RESERVED_PARAMS.contains(key)) {
                throw bad("extra_params");
            }
        }
        try {
            String s = JSON.writeValueAsString(m);
            if (s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 4096) {
                throw bad("extra_params");
            }
            return s;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw bad("extra_params");
        }
    }

    /** 可为空的正整数（为空表示不限）。 */
    private static java.util.Optional<Long> optionalNum(Map<String, Object> b, String key, long max) {
        Object v = b.get(key);
        if (v == null) {
            return java.util.Optional.empty();
        }
        if (!(v instanceof Number n) || n.doubleValue() != Math.floor(n.doubleValue()) || n.longValue() < 1 || n.longValue() > max) {
            throw bad(key);
        }
        return java.util.Optional.of(n.longValue());
    }

    /** 只允许 http/https、没有用户信息和查询串的地址（凭据只能通过 credential_ref 提供）。 */
    static boolean validEndpoint(String s) {
        try {
            URI u = URI.create(s);
            return ("http".equals(u.getScheme()) || "https".equals(u.getScheme())) && u.getHost() != null
                    && u.getUserInfo() == null && u.getQuery() == null && u.getFragment() == null && s.length() <= 500;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private Map<String, Object> view(Provider p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", p.id());
        m.put("capability", p.capability());
        m.put("name", p.name());
        m.put("kind", p.kind());
        m.put("network", p.network());
        m.put("max_classification", p.maxClassification());
        m.put("endpoint", p.endpoint());
        m.put("credential_ref", p.credentialRef());
        m.put("model_name", p.modelName());
        m.put("model_version", p.modelVersion());
        m.put("model_family", p.modelFamily());
        m.put("priority", p.priority());
        m.put("weight", p.weight());
        m.put("rollout_percent", p.rolloutPercent());
        m.put("timeout_base_ms", p.timeoutBaseMs());
        m.put("rtf", p.rtf());
        m.put("concurrency", p.concurrency());
        m.put("usage", p.usage());
        m.put("rpm_limit", p.rpmLimit());
        m.put("tpm_limit", p.tpmLimit());
        m.put("extra_params", p.extraParams());
        m.put("query_template", p.queryTemplate());
        m.put("document_template", p.documentTemplate());
        m.put("status", p.status());
        m.put("breaker", breakers.state(p.id()).name());
        m.put("version", p.version());
        return m;
    }

    // ---------- 能力设置 ----------

    public List<Map<String, Object>> capabilities() {
        return jdbc.query("SELECT * FROM me_capability_setting ORDER BY capability", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("capability", rs.getString("capability"));
            m.put("external_public_allowed", rs.getBoolean("external_public_allowed"));
            m.put("updated_at", Sql.iso(rs, "updated_at"));
            m.put("updated_by", rs.getString("updated_by"));
            return m;
        });
    }

    /** 允许 / 禁止外部提供方处理公开数据（{@code me.external:allow}）。 */
    @Transactional
    public Map<String, Object> setExternalPublic(String capability, Map<String, Object> b) {
        if (capability == null || !Capabilities.CONFIGURABLE.contains(capability)) {
            throw bad("capability");
        }
        if (!(b.get("external_public_allowed") instanceof Boolean allowed)) {
            throw bad("external_public_allowed");
        }
        jdbc.update("""
                INSERT INTO me_capability_setting (capability, external_public_allowed, updated_at, updated_by)
                VALUES (?, ?, ?, ?) ON CONFLICT (capability) DO UPDATE SET
                  external_public_allowed = excluded.external_public_allowed, updated_at = excluded.updated_at,
                  updated_by = excluded.updated_by""", capability, allowed, Sql.ts(clock.instant()), actor());
        return Map.of("capability", capability, "external_public_allowed", allowed);
    }

    // ---------- 提示词 ----------

    public List<Map<String, Object>> prompts() {
        return jdbc.query("""
                SELECT id, capability, model_family, version, system_text, user_template, status, created_at, created_by
                FROM me_prompt ORDER BY capability, coalesce(model_family, ''), version DESC""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("capability", rs.getString("capability"));
            m.put("model_family", rs.getString("model_family"));
            m.put("version", rs.getInt("version"));
            m.put("system_text", rs.getString("system_text"));
            m.put("user_template", rs.getString("user_template"));
            m.put("status", rs.getString("status"));
            m.put("created_at", Sql.iso(rs, "created_at"));
            m.put("created_by", rs.getString("created_by"));
            return m;
        });
    }

    @Transactional
    public Map<String, Object> createPrompt(Map<String, Object> b) {
        String capability = str(b, "capability");
        String family = str(b, "model_family");
        String system = str(b, "system_text");
        String user = str(b, "user_template");
        if (capability == null || !PromptStore.hasDefault(capability)) {
            throw bad("capability");
        }
        if (family != null && !FAMILY.matcher(family).matches()) {
            throw bad("model_family");
        }
        if (system == null || system.isBlank() || system.length() > 20_000) {
            throw bad("system_text");
        }
        // 素材只能放进数据区块：模板必须含 {{material}}，渲染时由控制面替换
        if (user == null || !user.contains("{{material}}") || user.length() > 20_000) {
            throw bad("user_template");
        }
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtext(?))", "me_prompt:" + capability);
        Integer max = jdbc.queryForObject("""
                SELECT max(version) FROM me_prompt WHERE capability = ? AND coalesce(model_family, '') = ?""",
                Integer.class, capability, family == null ? "" : family);
        String id = Ids.next("PRM");
        jdbc.update("""
                INSERT INTO me_prompt (id, capability, model_family, version, system_text, user_template, status, created_at, created_by)
                VALUES (?, ?, ?, ?, ?, ?, 'DRAFT', ?, ?)""", id, capability, family, max == null ? 1 : max + 1, system, user,
                Sql.ts(clock.instant()), actor());
        return prompt(id);
    }

    /** 发布（同能力、同模型系列的其他已发布版本退役）；回滚即重新发布旧版本。 */
    @Transactional
    public Map<String, Object> publishPrompt(String id) {
        Map<String, Object> p = prompt(id);
        jdbc.update("""
                UPDATE me_prompt SET status = 'RETIRED' WHERE capability = ? AND coalesce(model_family, '') = ?
                  AND status = 'PUBLISHED' AND id <> ?""", p.get("capability"),
                p.get("model_family") == null ? "" : p.get("model_family"), id);
        jdbc.update("UPDATE me_prompt SET status = 'PUBLISHED' WHERE id = ?", id);
        return prompt(id);
    }

    @Transactional
    public Map<String, Object> retirePrompt(String id) {
        prompt(id);
        jdbc.update("UPDATE me_prompt SET status = 'RETIRED' WHERE id = ?", id);
        return prompt(id);
    }

    private Map<String, Object> prompt(String id) {
        return prompts().stream().filter(p -> id.equals(p.get("id"))).findFirst()
                .orElseThrow(() -> new BasiraException(ModelErrors.CONFIG_NOT_FOUND));
    }

    // ---------- 用量与健康 ----------

    @Transactional(readOnly = true)
    public List<Map<String, Object>> usage(String from, String to) {
        Instant t = to == null ? clock.instant() : parse(to, "to");
        Instant f = from == null ? t.minus(Duration.ofDays(1)) : parse(from, "from");
        if (!f.isBefore(t) || Duration.between(f, t).toDays() > 92) {
            throw bad("from/to");
        }
        return jdbc.query("SELECT * FROM me_usage_summary(?, ?)", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("org_id", rs.getString("org_id"));
            m.put("capability", rs.getString("capability"));
            m.put("provider_id", rs.getString("provider_id"));
            m.put("network", rs.getString("network"));
            m.put("calls", rs.getLong("calls"));
            m.put("units", rs.getLong("units"));
            m.put("errors", rs.getLong("errors"));
            return m;
        }, Sql.ts(f), Sql.ts(t));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> health() {
        List<Map<String, Object>> ps = providers.all().stream().map(p -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.id());
            m.put("capability", p.capability());
            m.put("name", p.name());
            m.put("network", p.network());
            m.put("status", p.status());
            m.put("breaker", breakers.state(p.id()).name());
            return m;
        }).toList();
        List<Map<String, Object>> backlog = jdbc.query("SELECT * FROM me_backlog()", (rs, i) -> Map.of(
                "capability", rs.getString(1), "status", rs.getString(2), "steps", rs.getLong(3)));
        // Python worker 尚未接入（第 14 章），worker 数量固定为 0
        return Map.of("providers", ps, "backlog", backlog, "workers", 0);
    }

    // ---------- 容量（4.5） ----------

    /**
     * 容量视图：每个提供方的并发上限、有效并发（被限流后临时下调）、正在执行（批量 / 页面）、本分钟请求数和令牌数、
     * 冷却截止时间、24 小时内被限流次数；每个能力因繁忙等待的步骤数、最早开始等待的时间、24 小时内因繁忙跳过的可选步骤数。
     */
    public Map<String, Object> capacity() {
        Instant now = clock.instant();
        List<Provider> all = providers.all().stream().filter(p -> !p.builtin()).toList();
        Map<String, CapacityGate.Load> loads = gate.loads(all);
        Map<String, long[]> minute = new java.util.HashMap<>();
        jdbc.query("SELECT provider_id, requests, tokens FROM me_provider_minute WHERE minute = ?", rs -> {
            minute.put(rs.getString(1), new long[] {rs.getLong(2), rs.getLong(3)});
        }, Sql.ts(now.truncatedTo(java.time.temporal.ChronoUnit.MINUTES)));
        Map<String, Long> throttled = new java.util.HashMap<>();
        jdbc.query("SELECT provider_id, throttled FROM me_provider_throttled(?)", rs -> {
            throttled.put(rs.getString(1), rs.getLong(2));
        }, Sql.ts(now.minus(Duration.ofHours(24))));
        List<Map<String, Object>> ps = all.stream().map(p -> {
            CapacityGate.Load l = loads.get(p.id());
            long[] mn = minute.getOrDefault(p.id(), new long[2]);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.id());
            m.put("capability", p.capability());
            m.put("name", p.name());
            m.put("status", p.status());
            m.put("usage", p.usage());
            m.put("concurrency", p.concurrency());
            m.put("effective_concurrency", l.effective() == null ? p.concurrency() : l.limit());
            m.put("running", l.running());
            m.put("running_pipeline", l.pipeline());
            m.put("running_interactive", l.interactive());
            m.put("rpm_limit", p.rpmLimit());
            m.put("rpm_used", mn[0]);
            m.put("tpm_limit", p.tpmLimit());
            m.put("tpm_used", mn[1]);
            m.put("cooldown_until", l.cooldownUntil() == null ? null : l.cooldownUntil().toString());
            m.put("throttled_24h", throttled.getOrDefault(p.id(), 0L));
            m.put("breaker", breakers.state(p.id()).name());
            return m;
        }).toList();
        List<Map<String, Object>> caps = jdbc.query("SELECT * FROM me_capacity_backlog(?)", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("capability", rs.getString(1));
            m.put("waiting", rs.getLong(2));
            java.sql.Timestamp oldest = rs.getTimestamp(3);
            m.put("oldest_wait_at", oldest == null ? null : oldest.toInstant().toString());
            m.put("oldest_wait_s", oldest == null ? null : Duration.between(oldest.toInstant(), now).toSeconds());
            m.put("skipped_busy_24h", rs.getLong(4));
            return m;
        }, Sql.ts(now.minus(Duration.ofHours(24))));
        Map<String, Object> thresholds = Map.of("backlog_alert_steps", props.getCapacity().getBacklogAlertSteps(),
                "backlog_alert_age_s", props.getCapacity().getBacklogAlertAge().toSeconds(),
                "interactive_reserve_percent", props.getCapacity().getInteractiveReservePercent());
        return Map.of("providers", ps, "capabilities", caps, "thresholds", thresholds);
    }

    // ---------- 凭据（4.5：只能写入、替换、删除，不能读出） ----------

    public List<Map<String, Object>> credentials() {
        return credentials.list().stream().map(m -> {
            Map<String, Object> v = new LinkedHashMap<>(m);
            v.put("writable", credentials.writable());
            return v;
        }).toList();
    }

    public Map<String, Object> putCredential(String name, Map<String, Object> b) {
        if (!CredentialStore.validRef(name)) {
            throw bad("name");
        }
        if (!(b.get("secret") instanceof String secret) || secret.isBlank() || secret.length() > 4096
                || secret.chars().anyMatch(c -> c < 0x20 || c == 0x7f)) {
            throw bad("secret");
        }
        if (!credentials.writable()) {
            throw new BasiraException(ModelErrors.STATE, Msg.of("me.credential.no_key"));
        }
        String fp = credentials.put(name, secret.strip(), actor());
        return Map.of("name", name, "fingerprint", fp);
    }

    public Map<String, Object> deleteCredential(String name) {
        if (!CredentialStore.validRef(name)) {
            throw bad("name");
        }
        List<String> users = jdbc.queryForList("SELECT name FROM me_provider WHERE credential_ref = ? AND status <> 'DISABLED'",
                String.class, name);
        if (!users.isEmpty()) {
            throw new BasiraException(ModelErrors.STATE, Msg.of("me.credential.in_use", String.join(", ", users)));
        }
        if (!credentials.delete(name)) {
            throw new BasiraException(ModelErrors.CONFIG_NOT_FOUND);
        }
        return Map.of("name", name, "deleted", true);
    }

    // ---------- 公共 ----------

    private static String actor() {
        return ContextHolder.require().actorId();
    }

    private static Instant parse(String s, String field) {
        try {
            return Instant.parse(s);
        } catch (Exception e) {
            throw bad(field);
        }
    }

    private static String pick(Map<String, Object> b, String key, String fallback) {
        return b.containsKey(key) ? str(b, key) : fallback;
    }

    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v == null ? null : v.toString();
    }

    private static int num(Map<String, Object> b, String key, int fallback, int min, int max) {
        if (!b.containsKey(key)) {
            return fallback;
        }
        if (!(b.get(key) instanceof Number n) || n.intValue() < min || n.intValue() > max) {
            throw bad(key);
        }
        return n.intValue();
    }

    private static BasiraException bad(String field) {
        return new BasiraException(ModelErrors.BAD_REQUEST, Msg.of("me.field", field));
    }
}
