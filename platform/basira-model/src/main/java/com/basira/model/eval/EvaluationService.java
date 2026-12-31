package com.basira.model.eval;

import com.basira.model.capability.Capabilities;
import com.basira.model.capability.StepContext;
import com.basira.model.capability.StepResult;
import com.basira.model.config.ModelProperties;
import com.basira.model.domain.ModelErrors;
import com.basira.model.ontology.OntologyStore;
import com.basira.model.provider.ModelCallException;
import com.basira.model.provider.Provider;
import com.basira.model.provider.ProviderRepository;
import com.basira.model.support.OrgScope;
import com.basira.model.support.Sql;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.Orgs;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.id.Ids;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 模型评测（第 12 章）。评测集由平台系统管理员维护：每条是输入和参考答案。对某个提供方执行一次评测，逐条调用
 * 与作业相同的能力实现（同样的提示词、结构校验），计算指标；可以把一次评测设为评测集的基线，之后的评测与基线比较，
 * 用于新模型上线前的对比和灰度决策。
 * <ul>
 *   <li>translate：输入 {@code {text, source_language}}，参考 {@code {text}}，指标 chrF；</li>
 *   <li>summarize：输入 {@code {text, language}}，参考 {@code {text}}，指标 chrF；</li>
 *   <li>extract.entity：输入 {@code {text}}，参考 {@code {entities: [{type, text}]}}，指标精确率、召回率、F1（微平均）；</li>
 *   <li>asr：输入 {@code {org_id, asset_id, mime_type, language, duration_ms}}（数据服务中的音频素材），参考 {@code {text}}，
 *       指标 WER（中文等按字计算）。</li>
 * </ul>
 * 评测集的密级限制可用的提供方：外部提供方只能评测公开（最低密级）的评测集。
 */
public class EvaluationService {

    private static final Logger log = LoggerFactory.getLogger(EvaluationService.class);
    public static final Set<String> CAPABILITIES = Set.of("translate", "summarize", "extract.entity", "asr");
    static final int MAX_ITEMS = 500;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ProviderRepository providers;
    private final Capabilities capabilities;
    private final OntologyStore ontology;
    private final OrgScope orgScope;
    private final ModelProperties props;
    private final Clock clock;
    private final ExecutorService executor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "model-eval");
        t.setDaemon(true);
        return t;
    });

    public EvaluationService(JdbcTemplate jdbc, TransactionTemplate tx, ProviderRepository providers, Capabilities capabilities,
                             OntologyStore ontology, OrgScope orgScope, ModelProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.providers = providers;
        this.capabilities = capabilities;
        this.ontology = ontology;
        this.orgScope = orgScope;
        this.props = props;
        this.clock = clock;
    }

    // ---------------------------------------------------------------- 评测集

    @SuppressWarnings("unchecked")
    public Map<String, Object> createSet(Map<String, Object> in) {
        String capability = str(in.get("capability"));
        String name = str(in.get("name"));
        String classification = str(in.get("classification"));
        if (capability == null || !CAPABILITIES.contains(capability)) {
            throw bad("capability");
        }
        if (name == null || name.length() > 100) {
            throw bad("name");
        }
        if (classification == null || !props.getClassificationLevels().contains(classification)) {
            throw bad("classification");
        }
        if (!(in.get("items") instanceof List<?> items) || items.isEmpty() || items.size() > MAX_ITEMS) {
            throw new BasiraException(ModelErrors.BAD_REQUEST, Msg.of("me.eval.items", MAX_ITEMS));
        }
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            if (!(items.get(i) instanceof Map<?, ?> item) || !(item.get("input") instanceof Map<?, ?> input)
                    || !(item.get("reference") instanceof Map<?, ?> ref) || !validItem(capability, (Map<String, Object>) input,
                    (Map<String, Object>) ref)) {
                throw new BasiraException(ModelErrors.BAD_REQUEST, Msg.of("me.eval.item", i + 1));
            }
            rows.add(new Object[] {null, i, Sql.jsonb(input), Sql.jsonb(ref)});
        }
        Map<String, Object> params = in.get("params") instanceof Map<?, ?> p ? (Map<String, Object>) p : Map.of();
        String id = Ids.next("EVS");
        String desc = str(in.get("description"));
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO me_eval_set (id, capability, name, description, classification, params, items, created_by, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""", id, capability, name,
                    desc == null ? null : desc.length() > 500 ? desc.substring(0, 500) : desc, classification, Sql.jsonb(params),
                    rows.size(), ContextHolder.require().actorId(), Sql.ts(clock.instant()));
            for (Object[] r : rows) {
                r[0] = id;
            }
            jdbc.batchUpdate("INSERT INTO me_eval_item (set_id, ord, input, reference) VALUES (?, ?, ?, ?)", rows);
        });
        return getSet(id, false);
    }

    private static boolean validItem(String capability, Map<String, Object> input, Map<String, Object> ref) {
        return switch (capability) {
            case "translate", "summarize" -> nonBlank(input.get("text")) && nonBlank(ref.get("text"));
            case "extract.entity" -> nonBlank(input.get("text")) && ref.get("entities") instanceof List<?>;
            // ASR 评测只能引用公共数据组织的素材：系统管理员不能借评测读取业务组织的录音转写（评审 Z07）
            case "asr" -> nonBlank(input.get("asset_id")) && Orgs.PUBLIC.equals(input.get("org_id")) && nonBlank(ref.get("text"));
            default -> false;
        };
    }

    public List<Map<String, Object>> sets() {
        return jdbc.query("SELECT * FROM me_eval_set ORDER BY created_at DESC", EvaluationService::setRow);
    }

    public Map<String, Object> getSet(String id, boolean withItems) {
        Map<String, Object> s = jdbc.query("SELECT * FROM me_eval_set WHERE id = ?", EvaluationService::setRow, id).stream()
                .findFirst().orElseThrow(() -> new BasiraException(ModelErrors.CONFIG_NOT_FOUND));
        if (withItems) {
            s.put("item_list", jdbc.query("SELECT ord, input, reference FROM me_eval_item WHERE set_id = ? ORDER BY ord",
                    (rs, i) -> Map.of("ord", rs.getInt("ord"), "input", Sql.map(rs, "input"),
                            "reference", Sql.map(rs, "reference")), id));
        }
        return s;
    }

    public void deleteSet(String id) {
        tx.executeWithoutResult(s -> {
            if (jdbc.update("DELETE FROM me_eval_set WHERE id = ?", id) == 0) {
                throw new BasiraException(ModelErrors.CONFIG_NOT_FOUND);
            }
        });
    }

    private static Map<String, Object> setRow(ResultSet rs, int i) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("capability", rs.getString("capability"));
        m.put("name", rs.getString("name"));
        m.put("description", rs.getString("description"));
        m.put("classification", rs.getString("classification"));
        m.put("params", Sql.map(rs, "params"));
        m.put("items", rs.getInt("items"));
        m.put("baseline_run_id", rs.getString("baseline_run_id"));
        m.put("created_by", rs.getString("created_by"));
        m.put("created_at", Sql.iso(rs, "created_at"));
        m.put("version", rs.getInt("version"));
        return m;
    }

    // ---------------------------------------------------------------- 执行

    /** 开始一次评测（后台执行）。@return 评测记录 */
    public Map<String, Object> start(String setId, String providerId) {
        String runId = prepare(setId, providerId);
        executor.execute(() -> execute(runId));
        return run(runId, false);
    }

    /** 测试用：在当前线程中执行完。 */
    public Map<String, Object> runNow(String setId, String providerId) {
        String runId = prepare(setId, providerId);
        execute(runId);
        return run(runId, true);
    }

    private String prepare(String setId, String providerId) {
        Map<String, Object> set = getSet(setId, false);
        Provider p = providers.find(providerId).orElseThrow(() -> new BasiraException(ModelErrors.CONFIG_NOT_FOUND));
        if (!p.capability().equals(set.get("capability"))) {
            throw new BasiraException(ModelErrors.BAD_REQUEST, Msg.of("me.eval.capability"));
        }
        if ("WORKER".equals(p.kind())) {
            throw new BasiraException(ModelErrors.BAD_REQUEST, Msg.of("me.eval.worker"));
        }
        String classification = (String) set.get("classification");
        if (props.rank(p.maxClassification()) < props.rank(classification)
                || (p.external() && props.rank(classification) > 0)) {
            throw new BasiraException(ModelErrors.BAD_REQUEST, Msg.of("me.eval.classification"));
        }
        String id = Ids.next("EVR");
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO me_eval_run (id, set_id, provider_id, model_name, model_version, status, created_by, started_at)
                VALUES (?, ?, ?, ?, ?, 'RUNNING', ?, ?)""", id, setId, p.id(), p.modelName(), p.modelVersion(),
                ContextHolder.require().actorId(), Sql.ts(clock.instant())));
        return id;
    }

    @SuppressWarnings("unchecked")
    void execute(String runId) {
        try {
            Map<String, Object> run = jdbc.queryForMap("SELECT set_id, provider_id FROM me_eval_run WHERE id = ?", runId);
            Map<String, Object> set = getSet((String) run.get("set_id"), false);
            String capability = (String) set.get("capability");
            Provider p = providers.find((String) run.get("provider_id")).orElseThrow();
            Map<String, Object> params = (Map<String, Object>) set.get("params");
            List<Map<String, Object>> items = jdbc.query("SELECT ord, input, reference FROM me_eval_item WHERE set_id = ? ORDER BY ord",
                    (rs, i) -> Map.of("ord", rs.getInt("ord"), "input", Sql.map(rs, "input"), "reference", Sql.map(rs, "reference")),
                    set.get("id"));
            Aggregate agg = new Aggregate(capability);
            Integer promptVersion = null;
            int done = 0;
            int errors = 0;
            for (Map<String, Object> item : items) {
                Map<String, Object> input = (Map<String, Object>) item.get("input");
                Map<String, Object> ref = (Map<String, Object>) item.get("reference");
                long start = System.nanoTime();
                Map<String, Object> output = null;
                Map<String, Object> score = null;
                String error = null;
                try {
                    StepResult r = call(runId, capability, p, input, params);
                    promptVersion = r.promptVersion() != null ? r.promptVersion() : promptVersion;
                    output = r.output();
                    score = agg.add(output, ref, r.skipped());
                } catch (ModelCallException e) {
                    error = e.code() + ": " + e.getMessage();
                    errors++;
                    agg.miss(ref);
                } catch (RuntimeException e) {
                    error = e.getClass().getSimpleName() + ": " + e.getMessage();
                    errors++;
                    agg.miss(ref);
                }
                long ms = (System.nanoTime() - start) / 1_000_000;
                agg.latency(ms);
                done++;
                Map<String, Object> o = output;
                Map<String, Object> sc = score;
                String err = error == null ? null : error.length() > 300 ? error.substring(0, 300) : error;
                int d = done;
                int e = errors;
                tx.executeWithoutResult(s -> {
                    jdbc.update("INSERT INTO me_eval_result (run_id, ord, output, score, latency_ms, error) VALUES (?, ?, ?, ?, ?, ?)",
                            runId, item.get("ord"), o == null ? null : Sql.jsonb(o), sc == null ? null : Sql.jsonb(sc), (int) ms, err);
                    jdbc.update("UPDATE me_eval_run SET done = ?, errors = ? WHERE id = ?", d, e, runId);
                });
            }
            Map<String, Object> metrics = agg.result(items.size(), errors);
            Integer pv = promptVersion;
            tx.executeWithoutResult(s -> jdbc.update("""
                    UPDATE me_eval_run SET status = 'SUCCEEDED', metrics = ?, prompt_version = ?, finished_at = ? WHERE id = ?""",
                    Sql.jsonb(metrics), pv, Sql.ts(clock.instant()), runId));
        } catch (RuntimeException e) {
            log.warn("Evaluation run {} failed", runId, e);
            tx.executeWithoutResult(s -> jdbc.update("""
                    UPDATE me_eval_run SET status = 'FAILED', error = ?, finished_at = ? WHERE id = ?""",
                    String.valueOf(e.getMessage()).length() > 500 ? e.getMessage().substring(0, 500) : String.valueOf(e.getMessage()),
                    Sql.ts(clock.instant()), runId));
        }
    }

    private com.basira.model.provider.CapacityGate gate;
    /** 评测每一条等待并发名额的上限。 */
    private static final java.time.Duration SLOT_WAIT = java.time.Duration.ofMinutes(5);

    public void setCapacity(com.basira.model.provider.CapacityGate gate) {
        this.gate = gate;
    }

    /** 评测按批量用途占用指定提供方的并发名额（不占页面调用的预留部分），满了就等。 */
    private StepResult call(String runId, String capability, Provider p, Map<String, Object> input, Map<String, Object> params) {
        if (gate == null || p.builtin()) {
            return callUnmetered(runId, capability, p, input, params);
        }
        com.basira.model.provider.CapacityGate.Pick pick = gate.pick(List.of(p), new java.util.HashSet<>(), Orgs.PLATFORM, capability,
                com.basira.model.provider.Usage.PIPELINE, Integer.MAX_VALUE, null,
                x -> java.time.Duration.ofMillis(x.timeoutBaseMs()).multipliedBy(4).plusSeconds(60),
                System.nanoTime() + SLOT_WAIT.toNanos());
        try {
            return com.basira.model.provider.ProviderLimiter.withMaxWait(props.getCapacity().getPacingWait(),
                    () -> callUnmetered(runId, capability, p, input, params));
        } finally {
            gate.release(pick.token());
        }
    }

    private StepResult callUnmetered(String runId, String capability, Provider p, Map<String, Object> input,
                                     Map<String, Object> params) {
        int ontologyVersion = "extract.entity".equals(capability) ? ontology.current().version() : 0;
        if ("asr".equals(capability)) {
            String org = (String) input.get("org_id");
            Long duration = input.get("duration_ms") instanceof Number n ? n.longValue() : null;
            StepContext ctx = new StepContext("EVAL-" + runId, org, (String) input.get("asset_id"), "AUDIO",
                    (String) input.get("mime_type"), (String) input.get("language"), duration, null, 0, "eval", 0, params, Map.of());
            return orgScope.call(org, () -> capabilities.run(capability, p, ctx));
        }
        String text = String.valueOf(input.get("text"));
        String language = str(input.get("source_language")) != null ? str(input.get("source_language")) : str(input.get("language"));
        Map<String, Map<String, Object>> outputs = new LinkedHashMap<>();
        List<Map<String, Object>> segments = new ArrayList<>();
        int seq = 0;
        for (String para : text.split("\\n\\s*\\n")) {
            if (!para.isBlank()) {
                segments.add(Map.of("seq", seq++, "text", para.strip()));
            }
        }
        outputs.put("text.load", Map.of("segments", segments));
        if (language != null) {
            outputs.put("lang.detect", Map.of("language", language));
        }
        StepContext ctx = new StepContext("EVAL-" + runId, Orgs.PLATFORM, null, "TEXT", "text/plain", language, null, null,
                ontologyVersion, "eval", 0, params, outputs);
        return orgScope.call(Orgs.PLATFORM, () -> capabilities.run(capability, p, ctx));
    }

    /** 逐条累计指标。 */
    static final class Aggregate {
        final String capability;
        double chrfSum;
        int scored;
        int tp;
        int predicted;
        int expected;
        double werEdits;
        int werTokens;
        final List<Long> latencies = new ArrayList<>();

        Aggregate(String capability) {
            this.capability = capability;
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> add(Map<String, Object> output, Map<String, Object> ref, boolean skipped) {
            switch (capability) {
                case "translate", "summarize" -> {
                    String hyp = "summarize".equals(capability) ? String.valueOf(output.getOrDefault("summary", ""))
                            : joinSegments(output, "\n");
                    double c = skipped ? 0 : Metrics.chrF(hyp, String.valueOf(ref.get("text")));
                    chrfSum += c;
                    scored++;
                    return Map.of("chrf", round(c));
                }
                case "extract.entity" -> {
                    Set<String> pred = new HashSet<>();
                    if (output.get("mentions") instanceof List<?> l) {
                        for (Object o : l) {
                            Map<String, Object> m = (Map<String, Object>) o;
                            pred.add(Metrics.entityKey((String) m.get("entity_type"), (String) m.get("text")));
                        }
                    }
                    Set<String> gold = gold(ref);
                    Set<String> hit = new HashSet<>(pred);
                    hit.retainAll(gold);
                    tp += hit.size();
                    predicted += pred.size();
                    expected += gold.size();
                    double[] f = Metrics.f1(pred, gold);
                    return Map.of("precision", round(f[0]), "recall", round(f[1]), "f1", round(f[2]));
                }
                case "asr" -> {
                    String refText = String.valueOf(ref.get("text"));
                    double w = Metrics.wer(joinSegments(output, " "), refText);
                    int n = Metrics.tokens(refText).size();
                    werEdits += w * n;
                    werTokens += n;
                    return Map.of("wer", round(w));
                }
                default -> {
                    return Map.of();
                }
            }
        }

        /** 调用失败的条目按最差计分。 */
        void miss(Map<String, Object> ref) {
            switch (capability) {
                case "translate", "summarize" -> scored++;
                case "extract.entity" -> expected += gold(ref).size();
                case "asr" -> {
                    int n = Metrics.tokens(String.valueOf(ref.get("text"))).size();
                    werEdits += n;
                    werTokens += n;
                }
                default -> { }
            }
        }

        void latency(long ms) {
            latencies.add(ms);
        }

        Map<String, Object> result(int items, int errors) {
            Map<String, Object> m = new LinkedHashMap<>();
            switch (capability) {
                case "translate", "summarize" -> m.put("chrf", round(scored == 0 ? 0 : chrfSum / scored));
                case "extract.entity" -> {
                    double p = predicted == 0 ? 0 : (double) tp / predicted;
                    double r = expected == 0 ? 0 : (double) tp / expected;
                    m.put("precision", round(p));
                    m.put("recall", round(r));
                    m.put("f1", round(p + r == 0 ? 0 : 2 * p * r / (p + r)));
                }
                case "asr" -> m.put("wer", round(werTokens == 0 ? 0 : werEdits / werTokens));
                default -> { }
            }
            m.put("items", items);
            m.put("error_rate", round(items == 0 ? 0 : (double) errors / items));
            List<Long> sorted = new ArrayList<>(latencies);
            sorted.sort(Long::compare);
            m.put("latency_p50_ms", sorted.isEmpty() ? 0 : sorted.get(sorted.size() / 2));
            m.put("latency_p95_ms", sorted.isEmpty() ? 0 : sorted.get(Math.min(sorted.size() - 1, (int) Math.ceil(sorted.size() * 0.95) - 1)));
            return m;
        }

        @SuppressWarnings("unchecked")
        private static Set<String> gold(Map<String, Object> ref) {
            Set<String> gold = new HashSet<>();
            if (ref.get("entities") instanceof List<?> l) {
                for (Object o : l) {
                    if (o instanceof Map<?, ?> m) {
                        gold.add(Metrics.entityKey((String) m.get("type"), (String) m.get("text")));
                    }
                }
            }
            return gold;
        }

        private static String joinSegments(Map<String, Object> output, String sep) {
            List<String> parts = new ArrayList<>();
            if (output.get("segments") instanceof List<?> l) {
                for (Object o : l) {
                    if (o instanceof Map<?, ?> m && m.get("text") != null) {
                        parts.add(String.valueOf(m.get("text")));
                    }
                }
            }
            return String.join(sep, parts);
        }
    }

    /** 主要指标及其方向（越大越好时为 true）。 */
    static Map.Entry<String, Boolean> primary(String capability) {
        return switch (capability) {
            case "extract.entity" -> Map.entry("f1", true);
            case "asr" -> Map.entry("wer", false);
            default -> Map.entry("chrf", true);
        };
    }

    // ---------------------------------------------------------------- 查看

    public List<Map<String, Object>> runs(String setId) {
        return jdbc.query("""
                SELECT r.*, s.capability, s.baseline_run_id, b.metrics AS baseline_metrics FROM me_eval_run r
                JOIN me_eval_set s ON s.id = r.set_id LEFT JOIN me_eval_run b ON b.id = s.baseline_run_id
                WHERE (?::text IS NULL OR r.set_id = ?) ORDER BY r.started_at DESC LIMIT 200""",
                EvaluationService::runRow, setId, setId);
    }

    public Map<String, Object> run(String id, boolean withResults) {
        Map<String, Object> r = jdbc.query("""
                SELECT r.*, s.capability, s.baseline_run_id, b.metrics AS baseline_metrics FROM me_eval_run r
                JOIN me_eval_set s ON s.id = r.set_id LEFT JOIN me_eval_run b ON b.id = s.baseline_run_id WHERE r.id = ?""",
                EvaluationService::runRow, id).stream().findFirst().orElseThrow(() -> new BasiraException(ModelErrors.CONFIG_NOT_FOUND));
        if (withResults) {
            r.put("results", jdbc.query("SELECT * FROM me_eval_result WHERE run_id = ? ORDER BY ord", (rs, i) -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("ord", rs.getInt("ord"));
                m.put("output", rs.getString("output") == null ? null : Sql.map(rs, "output"));
                m.put("score", rs.getString("score") == null ? null : Sql.map(rs, "score"));
                m.put("latency_ms", rs.getInt("latency_ms"));
                m.put("error", rs.getString("error"));
                return m;
            }, id));
        }
        return r;
    }

    private static Map<String, Object> runRow(ResultSet rs, int i) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("set_id", rs.getString("set_id"));
        m.put("provider_id", rs.getString("provider_id"));
        m.put("model_name", rs.getString("model_name"));
        m.put("model_version", rs.getString("model_version"));
        m.put("prompt_version", rs.getObject("prompt_version"));
        m.put("status", rs.getString("status"));
        m.put("done", rs.getInt("done"));
        m.put("errors", rs.getInt("errors"));
        Map<String, Object> metrics = rs.getString("metrics") == null ? null : Sql.map(rs, "metrics");
        m.put("metrics", metrics);
        m.put("error", rs.getString("error"));
        m.put("created_by", rs.getString("created_by"));
        m.put("started_at", Sql.iso(rs, "started_at"));
        m.put("finished_at", Sql.iso(rs, "finished_at"));
        String baseline = rs.getString("baseline_run_id");
        m.put("is_baseline", m.get("id").equals(baseline));
        Map.Entry<String, Boolean> primary = primary(rs.getString("capability"));
        m.put("primary_metric", primary.getKey());
        m.put("higher_is_better", primary.getValue());
        if (metrics != null && rs.getString("baseline_metrics") != null && !m.get("id").equals(baseline)) {
            Object b = Sql.map(rs, "baseline_metrics").get(primary.getKey());
            Object v = metrics.get(primary.getKey());
            if (b instanceof Number bn && v instanceof Number vn) {
                m.put("delta_vs_baseline", round(vn.doubleValue() - bn.doubleValue()));
            }
        }
        return m;
    }

    public Map<String, Object> setBaseline(String runId) {
        return tx.execute(s -> {
            Map<String, Object> r = run(runId, false);
            if (!"SUCCEEDED".equals(r.get("status"))) {
                throw new BasiraException(ModelErrors.STATE);
            }
            jdbc.update("UPDATE me_eval_set SET baseline_run_id = ?, version = version + 1 WHERE id = ?", runId, r.get("set_id"));
            return run(runId, false);
        });
    }

    /** 启动时：中断的评测（实例重启）标记为失败。 */
    public int failInterrupted(Duration olderThan) {
        Instant cutoff = clock.instant().minus(olderThan);
        Integer n = tx.execute(s -> jdbc.update("""
                UPDATE me_eval_run SET status = 'FAILED', error = 'interrupted', finished_at = ? WHERE status = 'RUNNING' AND started_at < ?""",
                Sql.ts(clock.instant()), Sql.ts(cutoff)));
        return n == null ? 0 : n;
    }

    static double round(double v) {
        return Math.round(v * 10000) / 10000.0;
    }

    private BasiraException bad(String field) {
        return new BasiraException(ModelErrors.BAD_REQUEST, Msg.of("me.field", field));
    }

    private static boolean nonBlank(Object o) {
        return o != null && !o.toString().isBlank();
    }

    private static String str(Object o) {
        if (o == null) {
            return null;
        }
        String s = o.toString().strip();
        return s.isEmpty() ? null : s;
    }
}
