package com.basira.model.sync;

import com.basira.model.capability.Capabilities;
import com.basira.model.capability.Texts;
import com.basira.model.config.ModelProperties;
import com.basira.model.domain.ModelErrors;
import com.basira.model.provider.CapacityGate;
import com.basira.model.provider.CircuitBreakers;
import com.basira.model.provider.ModelCallException;
import com.basira.model.provider.ModelClient;
import com.basira.model.provider.Provider;
import com.basira.model.provider.ProviderLimiter;
import com.basira.model.provider.Usage;
import com.basira.model.quota.QuotaService;
import com.basira.model.routing.RouteRequest;
import com.basira.model.routing.Router;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.Orgs;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 同步能力（第 8 章）：短文本翻译、向量化、摘要。按调用方组织路由和计量；超过日处理量返回 ME-LIMIT-0001，
 * 所有提供方都不可用时返回 ME-UNAVAIL-0001。同步调用的超时不超过 60 秒（第 2 章）。
 * <p>容量（4.5）：页面调用可以使用为它预留的并发名额；所有模型都满时最多等几秒，仍满返回 ME-LIMIT-0002（模型繁忙）。
 * 服务间的批量调用（如知识库向量化）带 {@code purpose: "batch"}，按批量用途选模型、不占预留名额。
 */
public class SyncService {

    private static final int MAX_TRANSLATE_CHARS = 5000;
    private static final int MAX_EMBED = 64;
    private static final int MAX_SUMMARY_CHARS = 20000;
    private static final Duration SYNC_LIMIT = Duration.ofSeconds(60);

    private final Router router;
    private final CircuitBreakers breakers;
    private final QuotaService quotas;
    private final Capabilities capabilities;
    private final ModelClient models;
    private final TransactionTemplate tx;
    private final ModelProperties props;
    private final CapacityGate gate;

    public SyncService(Router router, CircuitBreakers breakers, QuotaService quotas, Capabilities capabilities,
                       ModelClient models, TransactionTemplate tx, ModelProperties props, CapacityGate gate) {
        this.gate = gate;
        this.router = router;
        this.breakers = breakers;
        this.quotas = quotas;
        this.capabilities = capabilities;
        this.models = models;
        this.tx = tx;
        this.props = props;
    }

    private record Answer(Map<String, Object> body, long units) {
    }

    public Map<String, Object> translate(Map<String, Object> in) {
        String text = text(in, "text", MAX_TRANSLATE_CHARS);
        String target = Texts.normalizeLang(in.get("target") instanceof String t ? t : props.getTranslateTarget());
        if (target == null) {
            throw bad("target");
        }
        String source = Texts.normalizeLang(in.get("source") instanceof String s ? s : null);
        if (source == null) {
            source = Texts.detectScript(text);
        }
        if (target.equals(source)) {
            return Map.of("text", text, "source", source, "target", target, "translated", false);
        }
        String src = source;
        return invoke("translate", in, p -> {
            Map.Entry<String, long[]> r = capabilities.translateText(p, text, target, timeout(p));
            Map<String, Object> m = result(p, r.getValue()[1]);
            m.put("text", r.getKey());
            m.put("source", src);
            m.put("target", target);
            m.put("translated", true);
            return new Answer(m, r.getValue()[0]);
        });
    }

    public Map<String, Object> embed(Map<String, Object> in) {
        if (!(in.get("texts") instanceof List<?> l) || l.isEmpty() || l.size() > MAX_EMBED
                || !l.stream().allMatch(x -> x instanceof String s && !s.isBlank() && s.length() <= 8000)) {
            throw bad("texts");
        }
        List<String> texts = l.stream().map(String::valueOf).toList();
        // 查询（检索时的问题）和文档（被检索的内容）按向量模型的模板分别改写（16.11）；默认按文档
        Object type = in.getOrDefault("input_type", "document");
        if (!"query".equals(type) && !"document".equals(type)) {
            throw bad("input_type");
        }
        com.basira.model.provider.Provider.EmbedInput kind = "query".equals(type)
                ? com.basira.model.provider.Provider.EmbedInput.QUERY : com.basira.model.provider.Provider.EmbedInput.DOCUMENT;
        return invoke("embed", in, p -> {
            ModelClient.Embeddings e = models.embed(p, p.embedInputs(texts, kind), timeout(p));
            List<List<Float>> vectors = new ArrayList<>();
            for (float[] v : e.vectors()) {
                List<Float> f = new ArrayList<>(v.length);
                for (float x : v) {
                    f.add(x);
                }
                vectors.add(f);
            }
            Map<String, Object> m = result(p, null);
            m.put("vectors", vectors);
            m.put("dims", vectors.get(0).size());
            return new Answer(m, e.tokens());
        });
    }

    public Map<String, Object> summarize(Map<String, Object> in) {
        String text = text(in, "text", MAX_SUMMARY_CHARS);
        String target = Texts.normalizeLang(in.get("target") instanceof String t ? t : props.getTranslateTarget());
        int sentences = in.get("max_sentences") instanceof Number n ? Math.max(1, Math.min(20, n.intValue())) : 5;
        return invoke("summarize", in, p -> {
            Map.Entry<String, long[]> r = capabilities.summarize(p, text, target == null ? "zh" : target, sentences, timeout(p));
            Map<String, Object> m = result(p, r.getValue()[1]);
            m.put("summary", r.getKey());
            return new Answer(m, r.getValue()[0]);
        });
    }

    /**
     * 事实检测（doc/事实检测设计.md）：claim 为被检测的文章，sources 为 1–8 篇对照材料（编号 S1…）。
     * 只返回模型对每条声明的判断；分数由调用方按规则计算。
     */
    public Map<String, Object> factCheck(Map<String, Object> in) {
        if (!(in.get("claim") instanceof Map<?, ?> claim)) {
            throw bad("claim");
        }
        if (!(in.get("sources") instanceof List<?> l) || l.isEmpty() || l.size() > 8 || !l.stream().allMatch(Map.class::isInstance)) {
            throw bad("sources");
        }
        String target = Texts.normalizeLang(in.get("target") instanceof String t ? t : props.getTranslateTarget());
        StringBuilder m = new StringBuilder("Article under check:\n");
        doc(m, claim, 6000, "claim");
        m.append("\nComparison reports:\n");
        java.util.Set<String> refs = new java.util.LinkedHashSet<>();
        for (Object o : l) {
            Map<?, ?> s = (Map<?, ?>) o;
            if (!(s.get("ref") instanceof String ref) || !ref.matches("S[1-8]") || !refs.add(ref)) {
                throw bad("sources");
            }
            m.append("[").append(ref).append("]\n");
            doc(m, s, 3000, "sources");
        }
        String material = m.toString();
        return invoke("factcheck", in, p -> {
            Map.Entry<List<Capabilities.Claim>, long[]> r = capabilities.factCheck(p, material, refs, target == null ? "zh" : target, timeout(p));
            Map<String, Object> out = result(p, r.getValue()[1]);
            out.put("claims", r.getKey().stream().map(c -> {
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("claim", c.claim());
                x.put("supported_by", c.supportedBy());
                x.put("contradicted_by", c.contradictedBy());
                x.put("note", c.note());
                return x;
            }).toList());
            return new Answer(out, r.getValue()[0]);
        });
    }

    private static void doc(StringBuilder m, Map<?, ?> d, int maxText, String field) {
        for (String k : List.of("outlet", "published_at", "title")) {
            Object v = d.get(k);
            if (v != null && !(v instanceof String)) {
                throw bad(field);
            }
            if (v != null && !((String) v).isBlank()) {
                m.append(k).append(": ").append(((String) v).length() > 300 ? ((String) v).substring(0, 300) : v).append('\n');
            }
        }
        if (!(d.get("text") instanceof String text) || text.isBlank()) {
            throw bad(field);
        }
        m.append(text.length() > maxText ? text.substring(0, maxText) : text).append('\n');
    }

    private Map<String, Object> invoke(String capability, Map<String, Object> in, Function<Provider, Answer> call) {
        BasiraContext ctx = ContextHolder.require();
        if (Orgs.PLATFORM.equals(ctx.orgId())) {
            throw new BasiraException(ModelErrors.ORG_NOT_ALLOWED);
        }
        String classification = classification(ctx.orgId(), in.get("classification"));
        tx.executeWithoutResult(s -> quotas.requireDaily(ctx.orgId(), capability));
        Usage usage = "batch".equals(in.get("purpose")) ? Usage.PIPELINE : Usage.INTERACTIVE;
        List<Provider> candidates = new java.util.ArrayList<>(router.candidates(new RouteRequest(capability, ctx.orgId(),
                classification, ctx.actorId(), null, usage)));
        // 临时措施（评审 Z01、Z13）：同步摘要的文本由调用方提交（如态势简报汇总的告警和结论），密级也由调用方自报，
        // 无法可靠定密；组织数据上只用内部提供方。
        if (("summarize".equals(capability) || "factcheck".equals(capability)) && !Orgs.PUBLIC.equals(ctx.orgId())) {
            candidates.removeIf(Provider::external);
        }
        int orgMax = quotas.limits(ctx.orgId(), capability).maxConcurrency();
        Duration wait = props.getCapacity().getInteractiveWait();
        long deadline = System.nanoTime() + wait.toNanos();
        java.util.Set<String> tried = new java.util.HashSet<>();
        boolean throttled = false;
        boolean rejected = false;
        while (true) {
            CapacityGate.Pick pick = gate.pick(candidates, tried, ctx.orgId(), capability, usage, orgMax, breakers,
                    p -> timeout(p).plusSeconds(30), deadline);
            if (pick == null) {
                break;
            }
            Provider p = pick.provider();
            long start = System.nanoTime();
            try {
                Answer a = ProviderLimiter.withMaxWait(wait, () -> call.apply(p));
                breakers.success(p.id());
                record(ctx, capability, p, a.units(), start, "OK");
                return a.body();
            } catch (ModelCallException e) {
                if (e.contentRejected()) {
                    // 内容审核拒绝：换下一个提供方；都拒绝时明确告诉用户（16.9）
                    rejected = true;
                    record(ctx, capability, p, 0, start, "ERROR");
                    continue;
                }
                if (e.rateLimited()) {
                    // 被限流：换下一个提供方；都被限流时返回“模型繁忙”
                    throttled = true;
                    record(ctx, capability, p, 0, start, "THROTTLED");
                    continue;
                }
                if (e.countsAgainstProvider()) {
                    breakers.failure(p.id());
                }
                record(ctx, capability, p, 0, start, "INVALID_OUTPUT".equals(e.code()) ? "INVALID" : "ERROR");
                if (!e.retryable()) {
                    break;
                }
            } finally {
                gate.release(pick.token());
            }
        }
        throw new BasiraException(rejected ? ModelErrors.CONTENT_REJECTED : throttled ? ModelErrors.BUSY : ModelErrors.NO_PROVIDER);
    }

    private void record(BasiraContext ctx, String capability, Provider p, long units, long start, String outcome) {
        tx.executeWithoutResult(s -> quotas.record(ctx.orgId(), capability, p.id(), p.network(), null, units,
                (System.nanoTime() - start) / 1_000_000, outcome));
    }

    private Duration timeout(Provider p) {
        Duration d = capabilities.timeout(p, null);
        return d.compareTo(SYNC_LIMIT) > 0 ? SYNC_LIMIT : d;
    }

    private String classification(String orgId, Object declared) {
        List<String> levels = props.getClassificationLevels();
        if (declared instanceof String s && !s.isBlank()) {
            if (!levels.contains(s)) {
                throw bad("classification");
            }
            return s;
        }
        return Orgs.PUBLIC.equals(orgId) ? levels.get(0) : levels.get(Math.min(1, levels.size() - 1));
    }

    private static Map<String, Object> result(Provider p, Long promptVersion) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("provider_id", p.id());
        m.put("model_name", p.modelName());
        m.put("model_version", p.modelVersion());
        m.put("network", p.network());
        if (promptVersion != null) {
            m.put("prompt_version", promptVersion);
        }
        return m;
    }

    private static String text(Map<String, Object> in, String key, int max) {
        if (!(in.get(key) instanceof String s) || s.isBlank() || s.length() > max) {
            throw bad(key);
        }
        return s;
    }

    private static BasiraException bad(String field) {
        return new BasiraException(ModelErrors.BAD_REQUEST, Msg.of("me.field", field));
    }
}
