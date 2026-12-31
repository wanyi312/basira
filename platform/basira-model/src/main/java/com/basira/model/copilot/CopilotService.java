package com.basira.model.copilot;

import com.basira.model.capability.Capabilities;
import com.basira.model.config.ModelProperties;
import com.basira.model.domain.ModelErrors;
import com.basira.model.prompt.Prompt;
import com.basira.model.prompt.PromptStore;
import com.basira.model.provider.CircuitBreakers;
import com.basira.model.provider.ModelCallException;
import com.basira.model.provider.ModelClient;
import com.basira.model.provider.Provider;
import com.basira.model.quota.QuotaService;
import com.basira.model.routing.RouteRequest;
import com.basira.model.routing.Router;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.Orgs;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.id.Ids;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 问答与报告起草（《模型引擎服务详细设计》第 5 章）。
 * <ol>
 *   <li>准备（同步，出错直接返回错误响应）：校验、配额、以提问人的令牌检索或读取选中的对象、按资料的最高密级选提供方。</li>
 *   <li>生成（流式）：资料按编号 S1、S2… 放入数据区块，大模型逐段返回；结束后删除引用了不存在编号的标注，
 *       回答没有任何引用或删除过标注时标记 {@code unsupported}。</li>
 *   <li>记录：问题、回答、实际引用的资料保存 90 天（按组织隔离）。</li>
 * </ol>
 * 没有检索到资料时不调用大模型，直接返回 {@code NO_SOURCES}，避免没有依据的回答。
 */
public class CopilotService {

    public static final int MAX_QUESTION = 2000;
    static final int MAX_SOURCES = 12;
    static final int MAX_SOURCE_CHARS = 900;
    static final int MAX_MATERIAL_CHARS = 14000;
    static final int MAX_OBJECTS = 30;
    static final Duration STREAM_LIMIT = Duration.ofSeconds(110);
    static final Pattern CITE = Pattern.compile("\\[S(\\d{1,3})\\]");
    private static final Pattern TERM = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N}\\-_.']+");
    private static final Set<String> STOP = Set.of("the", "and", "for", "with", "what", "which", "who", "where", "when", "how",
            "are", "was", "were", "is", "of", "in", "on", "to", "about", "from", "did", "does", "this", "that");

    /**
     * 一条资料。{@code id} 为 S1、S2…；{@code ref} 是返回给前端的定位信息：{@code type}（segment、asset、entity、relation、
     * assessment）、{@code asset_id} / {@code segment_id} / {@code page}，或图谱对象的 {@code object_id}。
     */
    public record Source(String id, Map<String, Object> ref, String text, String classification) {
    }

    /** 准备好的一次调用。 */
    public record Prepared(String kind, String turnId, String sessionId, String question, List<Source> sources, Provider provider,
                           List<Provider> fallbacks, Prompt prompt, PromptStore.Rendered rendered, BasiraContext ctx,
                           Map<String, Object> extra) {

        Prepared(String kind, String turnId, String sessionId, String question, List<Source> sources, Provider provider,
                 List<Provider> fallbacks, Prompt prompt, PromptStore.Rendered rendered, BasiraContext ctx) {
            this(kind, turnId, sessionId, question, sources, provider, fallbacks, prompt, rendered, ctx, Map.of());
        }
    }

    /** 流式输出的接收方（控制器把它接到 SSE）。 */
    public interface Sink {
        void event(String name, Object data);
    }

    private final UserDataClient data;
    private final Router router;
    private final CircuitBreakers breakers;
    private final QuotaService quotas;
    private final Capabilities capabilities;
    private final ModelClient models;
    private final PromptStore prompts;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final ModelProperties props;
    private final Clock clock;

    public CopilotService(UserDataClient data, Router router, CircuitBreakers breakers, QuotaService quotas, Capabilities capabilities,
                          ModelClient models, PromptStore prompts, JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper json,
                          ModelProperties props, Clock clock) {
        this.data = data;
        this.router = router;
        this.breakers = breakers;
        this.quotas = quotas;
        this.capabilities = capabilities;
        this.models = models;
        this.prompts = prompts;
        this.jdbc = jdbc;
        this.tx = tx;
        this.json = json;
        this.props = props;
        this.clock = clock;
    }

    // ---------------------------------------------------------------- 问答

    /**
     * {@code POST /v1/copilot}：{@code question}、{@code session_id}（可选，续问）、{@code language}、
     * {@code context}（可选，当前页面的对象 {@code [{type, id}]}，作为额外资料）。
     */
    public Prepared prepareCopilot(String bearer, Map<String, Object> in) {
        BasiraContext ctx = requireOrg();
        String question = text(in, "question", MAX_QUESTION);
        String sessionId = in.get("session_id") instanceof String s && s.matches("[A-Za-z0-9_-]{1,40}") ? s : Ids.next("CPS");
        String language = language(in);
        tx.executeWithoutResult(st -> quotas.requireDaily(ctx.orgId(), "copilot"));

        List<Source> sources = new ArrayList<>();
        for (Map<String, Object> o : objects(in.get("context"), 5)) {
            object(bearer, o, sources);
        }
        retrieve(bearer, question, sources);
        retrieveKnowledge(bearer, question, sources);
        String history = history(sessionId, ctx.actorId());
        Prompt prompt = prompts.resolve("copilot", null);
        String turnId = Ids.next("CPT");
        if (sources.isEmpty()) {
            return new Prepared("copilot", turnId, sessionId, question, sources, null, List.of(), prompt, null, ctx);
        }
        PromptStore.Rendered r = PromptStore.renderText(prompt, Map.of("language", language, "question", question,
                "history", history.isEmpty() ? "(none)" : history), material(sources));
        List<Provider> candidates = candidates("copilot", ctx, sources);
        return new Prepared("copilot", turnId, sessionId, question, sources, candidates.get(0), candidates, prompt, r, ctx);
    }

    // ---------------------------------------------------------------- 报告起草

    /**
     * {@code POST /v1/draft}：{@code title}（章节标题）、{@code instructions}（可选）、{@code language}、
     * {@code objects}（分析员选中的图谱对象和素材 {@code [{type, id}]}，1–30 个）、{@code session_id}（可选，如报告 ID）。
     */
    public Prepared prepareDraft(String bearer, Map<String, Object> in) {
        BasiraContext ctx = requireOrg();
        String title = text(in, "title", 200);
        String instructions = in.get("instructions") instanceof String s ? cut(s.strip(), 1000) : "";
        String language = language(in);
        List<Map<String, Object>> objects = objects(in.get("objects"), MAX_OBJECTS);
        if (objects.isEmpty()) {
            throw bad("objects");
        }
        String sessionId = in.get("session_id") instanceof String s && s.matches("[A-Za-z0-9_-]{1,40}") ? s : Ids.next("CPS");
        tx.executeWithoutResult(st -> quotas.requireDaily(ctx.orgId(), "draft"));
        List<Source> sources = new ArrayList<>();
        for (Map<String, Object> o : objects) {
            object(bearer, o, sources);
        }
        Prompt prompt = prompts.resolve("draft", null);
        String turnId = Ids.next("CPT");
        String question = title + (instructions.isEmpty() ? "" : "\n" + instructions);
        if (sources.isEmpty()) {
            return new Prepared("draft", turnId, sessionId, question, sources, null, List.of(), prompt, null, ctx);
        }
        PromptStore.Rendered r = PromptStore.renderText(prompt, Map.of("language", language, "title", title,
                "instructions", instructions.isEmpty() ? "(none)" : instructions), material(sources));
        List<Provider> candidates = candidates("draft", ctx, sources);
        return new Prepared("draft", turnId, sessionId, question, sources, candidates.get(0), candidates, prompt, r, ctx);
    }

    // ---------------------------------------------------------------- AI 研判摘要

    static final int BRIEF_MAX_ENTITIES = 40;
    static final int BRIEF_MAX_RELATIONS = 60;
    static final int BRIEF_MAX_OBJECTS = 80;
    /** 航迹摘要（融合研判第二期 11.1）：最多 10 条，每条摘要 JSON 不超过 4000 字符。 */
    static final int BRIEF_MAX_TRACKS = 10;
    static final int BRIEF_SOURCE_CHARS = 1200;
    static final int BRIEF_MATERIAL_CHARS = 60_000;
    static final int BRIEF_MAX_ASSESSMENTS = 5;
    private static final Map<String, Integer> STRENGTH = Map.of("strong", 0, "mid", 1, "weak", 2);

    /**
     * {@code POST /v1/brief}（doc/融合研判工作台与AI研判摘要设计.md 2.1）：{@code mode}（brief / followup）、{@code question}
     * （追问时）、{@code language}、{@code session_id}、{@code objects}（实体、关系，可带 {@code focus}、{@code pinned}）、
     * {@code corroborations}（业务服务的印证记录）。一份资料对应一个对象，关系带最多 3 条证据。
     */
    public Prepared prepareBrief(String bearer, Map<String, Object> in) {
        BasiraContext ctx = requireOrg();
        Object m = in.get("mode") == null ? "brief" : in.get("mode");
        if (!"brief".equals(m) && !"followup".equals(m)) {
            throw bad("mode");
        }
        String mode = (String) m;
        boolean followup = "followup".equals(mode);
        String question = followup ? text(in, "question", MAX_QUESTION) : "";
        String language = language(in);
        String sessionId = in.get("session_id") instanceof String s && s.matches("[A-Za-z0-9_-]{1,40}") ? s : Ids.next("CPS");
        List<Map<String, Object>> tracks = briefTracks(in.get("tracks"));
        List<Map<String, Object>> objects = briefObjects(in.get("objects"), !tracks.isEmpty());
        Map<String, Map<?, ?>> corroborations = corroborations(in.get("corroborations"));
        tx.executeWithoutResult(st -> quotas.requireDaily(ctx.orgId(), "brief"));

        // 读取对象（以提问人的令牌；不可见的跳过）
        Set<String> focus = new LinkedHashSet<>();
        Set<String> pinned = new LinkedHashSet<>();
        Map<String, JsonNode> entities = new LinkedHashMap<>();
        Map<String, JsonNode> relations = new LinkedHashMap<>();
        for (Map<String, Object> o : objects) {
            String id = (String) o.get("id");
            if (Boolean.TRUE.equals(o.get("focus"))) {
                focus.add(id);
            }
            if (Boolean.TRUE.equals(o.get("pinned")) || Boolean.TRUE.equals(o.get("focus"))) {
                pinned.add(id);
            }
            try {
                if ("entity".equals(o.get("type"))) {
                    JsonNode e = data.get(bearer, "graph/entities/" + id);
                    entities.put(id, e.has("entity") ? e.path("entity") : e);
                } else {
                    JsonNode r = data.get(bearer, "graph/relations/" + id);
                    relations.put(id, r.has("relation") ? r.path("relation") : r);
                }
            } catch (UserDataClient.Rejected e) {
                // 不存在或不可见
            }
        }
        JsonNode evidence = MISSING;
        if (!relations.isEmpty()) {
            try {
                evidence = data.post(bearer, "graph/evidence:query",
                        Map.of("relation_ids", new ArrayList<>(relations.keySet()), "per_object", 3)).path("relations");
            } catch (UserDataClient.Rejected e) {
                org.slf4j.LoggerFactory.getLogger(CopilotService.class).warn("Evidence query failed: {}", e.getMessage());
            }
        }
        Map<String, String> labels = new LinkedHashMap<>();
        entities.forEach((id, e) -> labels.put(id, e.path("label").asText(id)));

        // 截取顺序（2.3）：钉选和焦点 → 与焦点直接相连的关系 → 其余关系（按印证强度、最近证据时间），关系带上两端实体 → 其余实体
        JsonNode ev = evidence;
        Comparator<String> byStrength = Comparator.<String>comparingInt(id -> STRENGTH.getOrDefault(strength(id, relations, corroborations), 3))
                .thenComparing(id -> latest(ev.path(id)), Comparator.reverseOrder());
        List<String> order = new ArrayList<>();
        objects.stream().map(o -> (String) o.get("id")).filter(pinned::contains)
                .filter(id -> entities.containsKey(id) || relations.containsKey(id)).forEach(order::add);
        List<String> rels = new ArrayList<>(relations.keySet());
        rels.removeAll(order);
        rels.sort(Comparator.<String>comparingInt(id -> touches(relations.get(id), focus) ? 0 : 1).thenComparing(byStrength));
        for (String id : rels) {
            order.add(id);
            JsonNode r = relations.get(id);
            for (String end : List.of(r.path("source_entity_id").asText(), r.path("target_entity_id").asText())) {
                if (entities.containsKey(end) && !order.contains(end)) {
                    order.add(end);
                }
            }
        }
        entities.keySet().stream().filter(id -> !order.contains(id)).forEach(order::add);

        List<Source> sources = new ArrayList<>();
        Set<String> trusted = new LinkedHashSet<>();
        int used = 0;
        int omittedEntities = 0;
        int omittedRelations = 0;
        int omittedTracks = 0;
        // 航迹排在钉选对象之后、其他对象之前（11.1）
        int pinnedLead = 0;
        while (pinnedLead < order.size() && pinned.contains(order.get(pinnedLead))) {
            pinnedLead++;
        }
        List<String> sequence = new ArrayList<>(order.subList(0, pinnedLead));
        tracks.forEach(t -> sequence.add(TRACK_PREFIX + t.get("id")));
        sequence.addAll(order.subList(pinnedLead, order.size()));
        Map<String, Map<String, Object>> trackById = new LinkedHashMap<>();
        tracks.forEach(t -> trackById.put(TRACK_PREFIX + t.get("id"), t));
        for (String id : sequence) {
            if (trackById.containsKey(id)) {
                Source s = trackSource(sources.size() + 1, trackById.get(id), labels);
                int len = block(s).length();
                if (used + len > BRIEF_MATERIAL_CHARS) {
                    omittedTracks++;
                    continue;
                }
                used += len;
                sources.add(s);
                continue;
            }
            boolean isEntity = entities.containsKey(id);
            Source s = isEntity ? entitySource(sources.size() + 1, id, entities.get(id))
                    : relationSource(bearer, sources.size() + 1, id, relations.get(id), corroborations.get(id), ev.path(id), labels);
            int len = block(s).length();
            if (used + len > BRIEF_MATERIAL_CHARS && !pinned.contains(id)) {
                if (isEntity) {
                    omittedEntities++;
                } else {
                    omittedRelations++;
                }
                continue;
            }
            used += len;
            sources.add(s);
            if ("TRUSTED".equals(s.ref().get("tier"))) {
                trusted.add(s.id());
            }
        }
        // 已有结论：依据与本次范围重叠、已确认或已核实的
        if (!sources.isEmpty()) {
            List<String> refs = sources.stream().filter(s -> !"track".equals(s.ref().get("type")))
                    .map(s -> s.ref().get("type") + ":" + s.ref().get("object_id")).limit(100).toList();
            if (!refs.isEmpty()) try {
                String q = "assessments?states=analyst_confirmed&states=verified&basis_any="
                        + String.join("&basis_any=", refs.stream().map(r -> java.net.URLEncoder.encode(r, java.nio.charset.StandardCharsets.UTF_8)).toList());
                int n = 0;
                for (JsonNode a : data.get(bearer, q)) {
                    if (n++ >= BRIEF_MAX_ASSESSMENTS) {
                        break;
                    }
                    Map<String, Object> ref = new LinkedHashMap<>();
                    ref.put("type", "assessment");
                    ref.put("object_id", a.path("id").asText());
                    ref.put("title", a.path("title").asText(null));
                    ref.put("state", a.path("state").asText(null));
                    Source s = new Source("S" + (sources.size() + 1), ref, cut("Existing assessment (" + a.path("state").asText() + ", valid until "
                            + a.path("valid_until").asText("-") + "): " + a.path("statement").asText(""), BRIEF_SOURCE_CHARS), null);
                    if (used + block(s).length() > BRIEF_MATERIAL_CHARS) {
                        break;
                    }
                    used += block(s).length();
                    sources.add(s);
                    if ("verified".equals(a.path("state").asText())) {
                        trusted.add(s.id());
                    }
                }
            } catch (UserDataClient.Rejected e) {
                // 没有结论或无权读取：不影响研判
            }
        }

        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("mode", mode);
        extra.put("language", language);
        extra.put("omitted", Map.of("entities", omittedEntities, "relations", omittedRelations, "tracks", omittedTracks));
        extra.put("trusted", trusted);
        Prompt prompt = prompts.resolve(followup ? "brief.followup" : "brief", null);
        String turnId = Ids.next("CPT");
        String recorded = followup ? question : "(brief)";
        if (sources.isEmpty()) {
            return new Prepared("brief", turnId, sessionId, recorded, sources, null, List.of(), prompt, null, ctx, extra);
        }
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("language", language);
        vars.put("likelihood_terms", Brief.LIKELIHOOD.getOrDefault(language, Brief.LIKELIHOOD.get("en")).stream()
                .map(t -> "\"" + t + "\"").collect(java.util.stream.Collectors.joining(" / ")));
        vars.put("omitted", omittedEntities + omittedRelations + omittedTracks == 0 ? "none"
                : omittedEntities + " entities, " + omittedRelations + " relations and " + omittedTracks
                        + " tracks were left out because the scope is too large");
        if (followup) {
            vars.put("question", question);
            String history = briefHistory(sessionId, ctx.actorId());
            vars.put("history", history.isEmpty() ? "(none)" : history);
        }
        PromptStore.Rendered r = PromptStore.renderText(prompt, vars, material(sources, BRIEF_MATERIAL_CHARS + 2000));
        List<Provider> candidates = candidates("brief", ctx, sources);
        return new Prepared("brief", turnId, sessionId, recorded, sources, candidates.get(0), candidates, prompt, r, ctx, extra);
    }

    private static final JsonNode MISSING = com.fasterxml.jackson.databind.node.MissingNode.getInstance();

    private static final String TRACK_PREFIX = "track:";

    /** 航迹摘要由业务服务算好随请求送来（设计 11.1）：{@code [{id, kind, label, entity_id, from, to, summary}]}。 */
    private List<Map<String, Object>> briefTracks(Object v) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (v == null) {
            return out;
        }
        if (!(v instanceof List<?> l) || l.size() > BRIEF_MAX_TRACKS) {
            throw bad("tracks");
        }
        Set<String> seen = new java.util.HashSet<>();
        for (Object o : l) {
            if (!(o instanceof Map<?, ?> m) || !(m.get("id") instanceof String id) || !id.matches("[A-Za-z0-9]{1,32}")
                    || !(m.get("kind") instanceof String kind) || !Set.of("AIR", "VESSEL").contains(kind)
                    || !(m.get("summary") instanceof Map<?, ?> summary) || json(summary).length() > 4000
                    || m.get("label") != null && !(m.get("label") instanceof String)
                    || m.get("entity_id") != null && !(m.get("entity_id") instanceof String e && e.matches("[A-Za-z0-9_-]{1,40}"))) {
                throw bad("tracks");
            }
            if (!seen.add(id)) {
                continue;
            }
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("id", id);
            t.put("kind", kind);
            t.put("label", m.get("label") == null ? null : cut((String) m.get("label"), 100));
            t.put("entity_id", m.get("entity_id"));
            t.put("from", m.get("from") instanceof String f ? cut(f, 40) : null);
            t.put("to", m.get("to") instanceof String x ? cut(x, 40) : null);
            t.put("summary", summary);
            out.add(t);
        }
        return out;
    }

    private Source trackSource(int n, Map<String, Object> t, Map<String, String> labels) {
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("type", "track");
        ref.put("object_id", t.get("id"));
        ref.put("title", t.get("label") == null ? t.get("id") : t.get("label"));
        ref.put("kind", t.get("kind"));
        ref.put("entity_id", t.get("entity_id"));
        String entity = t.get("entity_id") == null ? "none" : labels.getOrDefault((String) t.get("entity_id"), (String) t.get("entity_id"));
        Map<?, ?> summary = (Map<?, ?>) t.get("summary");
        String text = "Track (" + ("AIR".equals(t.get("kind")) ? "aircraft, ICAO24 " : "vessel, MMSI ") + t.get("id") + ")\n"
                + "Label: " + (t.get("label") == null ? "-" : t.get("label")) + "; linked entity: " + entity + "\n"
                + "Window: " + t.get("from") + " to " + t.get("to") + "\n"
                + (summary.get("points") instanceof Number p && p.intValue() == 0 ? "No recorded positions in the window."
                : "Summary of recorded positions: " + json(summary));
        return new Source("S" + n, ref, cut(text, BRIEF_SOURCE_CHARS), null);
    }

    private String json(Object o) {
        try {
            return this.json.writeValueAsString(o);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw bad("tracks");
        }
    }

    private static List<Map<String, Object>> briefObjects(Object v, boolean hasTracks) {
        if (hasTracks && (v == null || v instanceof List<?> e && e.isEmpty())) {
            return new ArrayList<>();
        }
        if (!(v instanceof List<?> l) || l.isEmpty() || l.size() > BRIEF_MAX_OBJECTS) {
            throw bad("objects");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();
        int entities = 0;
        for (Object o : l) {
            if (!(o instanceof Map<?, ?> m) || !(m.get("type") instanceof String t) || !(m.get("id") instanceof String id)
                    || !Set.of("entity", "relation").contains(t) || !id.matches("[A-Za-z0-9_-]{1,40}")) {
                throw bad("objects");
            }
            if (!seen.add(id)) {
                continue;
            }
            entities += "entity".equals(t) ? 1 : 0;
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("type", t);
            x.put("id", id);
            x.put("focus", Boolean.TRUE.equals(m.get("focus")) && "entity".equals(t));
            x.put("pinned", Boolean.TRUE.equals(m.get("pinned")));
            out.add(x);
        }
        if (entities > BRIEF_MAX_ENTITIES || out.size() - entities > BRIEF_MAX_RELATIONS) {
            throw bad("objects");
        }
        return out;
    }

    private static Map<String, Map<?, ?>> corroborations(Object v) {
        Map<String, Map<?, ?>> out = new LinkedHashMap<>();
        if (v == null) {
            return out;
        }
        if (!(v instanceof List<?> l) || l.size() > BRIEF_MAX_RELATIONS) {
            throw bad("corroborations");
        }
        for (Object o : l) {
            if (!(o instanceof Map<?, ?> m) || !(m.get("relation_id") instanceof String id)) {
                throw bad("corroborations");
            }
            out.put(id, m);
        }
        return out;
    }

    private static String strength(String id, Map<String, JsonNode> relations, Map<String, Map<?, ?>> corroborations) {
        Map<?, ?> c = corroborations.get(id);
        if (c != null && c.get("strength") instanceof String s) {
            return s;
        }
        return relations.get(id).path("corroboration_strength").asText("");
    }

    private static String latest(JsonNode ev) {
        JsonNode items = ev.path("items");
        return items.isArray() && !items.isEmpty() ? items.get(0).path("captured_at").asText("") : "";
    }

    private static boolean touches(JsonNode r, Set<String> focus) {
        return focus.contains(r.path("source_entity_id").asText()) || focus.contains(r.path("target_entity_id").asText());
    }

    private Source entitySource(int n, String id, JsonNode e) {
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("type", "entity");
        ref.put("object_id", id);
        ref.put("title", e.path("label").asText(id));
        ref.put("tier", e.path("tier").asText(null));
        String text = "Entity\n" + describe(e, List.of("type", "label", "aliases", "identifiers", "properties", "tier", "state",
                "first_seen", "last_seen", "public_entity_id", "property_conflicts", "evidence_count"));
        return new Source("S" + n, ref, cut(text, BRIEF_SOURCE_CHARS), null);
    }

    private Source relationSource(String bearer, int n, String id, JsonNode r, Map<?, ?> corroboration, JsonNode ev,
                                  Map<String, String> labels) {
        String src = label(bearer, r.path("source_entity_id").asText(), labels);
        String tgt = label(bearer, r.path("target_entity_id").asText(), labels);
        StringBuilder sb = new StringBuilder("Relation: ").append(src).append(" -[").append(r.path("type").asText()).append("]-> ")
                .append(tgt).append('\n');
        sb.append(describe(r, List.of("tier", "state", "valid_from", "valid_to", "description", "admiralty_reliability",
                "admiralty_credibility", "machine_confidence"))).append('\n');
        if (corroboration != null) {
            sb.append("Corroboration: strength ").append(corroboration.get("strength")).append(", weighted score ")
                    .append(corroboration.get("weighted_score"));
            if (corroboration.get("dimensions") instanceof Map<?, ?> dims) {
                dims.forEach((k, v) -> {
                    if (v instanceof Map<?, ?> d) {
                        sb.append("; ").append(k).append(' ').append(d.get("score"));
                        if (d.get("note") != null) {
                            sb.append(" (").append(d.get("note")).append(')');
                        }
                    }
                });
            }
            if (corroboration.get("missing") instanceof List<?> miss && !miss.isEmpty()) {
                sb.append("; missing: ").append(miss.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(", ")));
            }
            if (corroboration.get("suggested_credibility") != null) {
                sb.append("; suggested credibility ").append(corroboration.get("suggested_credibility"));
            }
            sb.append('\n');
            // 印证引用的航迹（doc/航迹参与交叉印证设计.md 第 5 章）：业务服务写好的说明，计入的和弱关联候选分开标明
            if (corroboration.get("tracks") instanceof List<?> tracks && !tracks.isEmpty()) {
                sb.append("Tracks considered in corroboration (air/sea picture; a track alone does not prove intent):\n");
                int n0 = 0;
                for (Object o : tracks) {
                    if (o instanceof Map<?, ?> t && n0++ < 5) {
                        sb.append("- ").append(Boolean.TRUE.equals(t.get("counted")) ? "[counted] " : "[weak candidate, not counted] ")
                                .append(cut(String.valueOf(t.get("note")), 400)).append('\n');
                    }
                }
            }
        } else if (r.path("corroboration_strength").isTextual()) {
            sb.append("Corroboration: strength ").append(r.path("corroboration_strength").asText()).append('\n');
        }
        String classification = null;
        List<String> levels = props.getClassificationLevels();
        JsonNode items = ev.path("items");
        if (items.isArray() && !items.isEmpty()) {
            sb.append("Evidence (").append(items.size()).append(" of ").append(ev.path("total").asInt(items.size())).append("):\n");
            for (JsonNode e : items) {
                sb.append("- ").append(e.path("source_family").asText()).append(" | ").append(e.path("asset_title").asText("-"))
                        .append(" | ").append(e.path("captured_at").asText("").replaceFirst("T.*", "")).append(" | \"")
                        .append(cut(e.path("snippet").asText(""), 300)).append('"');
                if (e.path("translation").isTextual()) {
                    sb.append(" (translation: ").append(cut(e.path("translation").asText(), 300)).append(')');
                }
                sb.append('\n');
                String c = e.path("classification").asText(null);
                if (c != null) {
                    int i = levels.contains(c) ? levels.indexOf(c) : levels.size() - 1;
                    int cur = classification == null ? -1 : levels.indexOf(classification);
                    if (i > cur) {
                        classification = levels.get(i);
                    }
                }
            }
        }
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("type", "relation");
        ref.put("object_id", id);
        ref.put("title", src + " → " + tgt);
        ref.put("relation_type", r.path("type").asText(null));
        ref.put("tier", r.path("tier").asText(null));
        return new Source("S" + n, ref, cut(sb.toString().strip(), BRIEF_SOURCE_CHARS), classification);
    }

    /** 关系两端的名称：范围内的实体直接取，其余按需读取（每次研判最多再读 60 个）。 */
    private String label(String bearer, String id, Map<String, String> labels) {
        String known = labels.get(id);
        if (known != null) {
            return known;
        }
        String l = id;
        if (labels.size() < BRIEF_MAX_ENTITIES + 60) {
            try {
                JsonNode e = data.get(bearer, "graph/entities/" + id);
                l = (e.has("entity") ? e.path("entity") : e).path("label").asText(id);
            } catch (UserDataClient.Rejected e) {
                // 不可见：用编号
            }
        }
        labels.put(id, l);
        return l;
    }

    /** 同一研判会话中本人最近 3 轮（摘要和追问），只作为上下文。 */
    private String briefHistory(String sessionId, String accountId) {
        List<String> turns = jdbc.query("""
                SELECT question, answer FROM me_copilot_turn WHERE session_id = ? AND account_id = ? AND kind = 'brief'
                  AND status = 'OK' ORDER BY at DESC LIMIT 3""",
                (rs, i) -> "Q: " + cut(rs.getString(1), 500) + "\nA: " + cut(CITE.matcher(String.valueOf(rs.getString(2))).replaceAll(""), 1200),
                sessionId, accountId);
        List<String> ordered = new ArrayList<>(turns);
        Collections.reverse(ordered);
        return String.join("\n", ordered);
    }

    // ---------------------------------------------------------------- 生成

    /**
     * 流式生成并记录。事件：{@code sources}（全部资料的定位信息）→ 若干 {@code delta}（文字片段）→
     * {@code done}（清理后的完整回答、实际引用、{@code unsupported}）；失败时 {@code error}。
     */
    public void stream(Prepared p, Sink sink) {
        List<Map<String, Object>> refs = p.sources().stream().map(CopilotService::refOf).toList();
        Map<String, Object> head = new LinkedHashMap<>();
        head.put("turn_id", p.turnId());
        head.put("session_id", p.sessionId());
        head.put("sources", refs);
        if (p.extra().containsKey("omitted")) {
            head.put("omitted", p.extra().get("omitted"));
        }
        sink.event("sources", head);
        if (p.sources().isEmpty()) {
            save(p, null, List.of(), false, "NO_SOURCES", null);
            sink.event("done", done(p, "", List.of(), false, "NO_SOURCES"));
            return;
        }
        Duration timeout = STREAM_LIMIT;
        // 容量（4.5）：页面调用，可以使用预留名额；都满时等几秒，仍满返回“模型繁忙”
        String org = p.ctx().orgId();
        String capability = p.kind();
        int orgMax = ContextHolder.callWith(p.ctx(), () -> quotas.limits(org, capability).maxConcurrency());
        Duration wait = props.getCapacity().getInteractiveWait();
        long deadline = System.nanoTime() + wait.toNanos();
        Set<String> tried = new java.util.HashSet<>();
        boolean throttled = false;
        boolean rejected = false;
        String failure = ModelErrors.NO_PROVIDER.code();
        while (true) {
            com.basira.model.provider.CapacityGate.Pick pick;
            try {
                pick = gate.pick(p.fallbacks(), tried, org, capability, com.basira.model.provider.Usage.INTERACTIVE, orgMax,
                        breakers, x -> STREAM_LIMIT.plusSeconds(30), deadline);
            } catch (BasiraException e) {
                failure = e.errorCode().code();
                break;
            }
            if (pick == null) {
                break;
            }
            Provider provider = pick.provider();
            boolean[] started = {false};
            long start = System.nanoTime();
            try {
                Duration t = capabilities.timeout(provider, null);
                ModelClient.Chat chat = com.basira.model.provider.ProviderLimiter.withMaxWait(wait, () -> models.chatStream(
                        provider, p.rendered().system(), p.rendered().user(), t.compareTo(timeout) > 0 ? timeout : t, d -> {
                            started[0] = true;
                            sink.event("delta", Map.of("text", d));
                        }));
                breakers.success(provider.id());
                record(p, provider, chat.tokens(), start, "OK");
                Checked c = check(chat.text(), p.sources());
                save(p, c.answer(), c.citations(), c.unsupported(), "OK", provider);
                sink.event("done", done(p, c.answer(), c.citations(), c.unsupported(), "OK"));
                return;
            } catch (ModelCallException e) {
                if (e.countsAgainstProvider()) {
                    breakers.failure(provider.id());
                }
                throttled |= e.rateLimited();
                rejected |= e.contentRejected();
                record(p, provider, 0, start, e.rateLimited() ? "THROTTLED" : "ERROR");
                // 已经输出了部分内容时不能换提供方重来（前端已显示），直接报错
                if (started[0] || !e.retryable()) {
                    break;
                }
            } finally {
                gate.release(pick.token());
            }
        }
        if (rejected && ModelErrors.NO_PROVIDER.code().equals(failure)) {
            failure = ModelErrors.CONTENT_REJECTED.code();
        } else if (throttled && ModelErrors.NO_PROVIDER.code().equals(failure)) {
            failure = ModelErrors.BUSY.code();
        }
        save(p, null, List.of(), false, "FAILED", null);
        sink.event("error", Map.of("code", failure, "turn_id", p.turnId()));
    }

    private com.basira.model.provider.CapacityGate gate;

    public void setCapacity(com.basira.model.provider.CapacityGate gate) {
        this.gate = gate;
    }

    /** 校验结果。 */
    public record Checked(String answer, List<Map<String, Object>> citations, boolean unsupported) {
    }

    /** 删除引用了不存在编号的标注；返回实际引用的资料（按首次出现顺序）。 */
    static Checked check(String answer, List<Source> sources) {
        Map<String, Source> byId = new LinkedHashMap<>();
        for (Source s : sources) {
            byId.put(s.id(), s);
        }
        Set<String> used = new LinkedHashSet<>();
        boolean removed = false;
        StringBuilder out = new StringBuilder();
        Matcher m = CITE.matcher(answer);
        while (m.find()) {
            String id = "S" + Integer.parseInt(m.group(1));
            if (byId.containsKey(id)) {
                used.add(id);
                m.appendReplacement(out, Matcher.quoteReplacement("[" + id + "]"));
            } else {
                removed = true;
                m.appendReplacement(out, "");
            }
        }
        m.appendTail(out);
        List<Map<String, Object>> citations = new ArrayList<>();
        for (String id : used) {
            citations.add(refOf(byId.get(id)));
        }
        String text = out.toString().replaceAll("[ \\t]+([.,;:!?。，；：！？])", "$1").strip();
        return new Checked(text, citations, removed || used.isEmpty());
    }

    // ---------------------------------------------------------------- 记录

    /** {@code GET /v1/copilot/sessions/{id}}：本人的，或有 {@code me.copilot:audit} 时本组织任何人的。 */
    public List<Map<String, Object>> session(String sessionId) {
        BasiraContext ctx = requireOrg();
        boolean audit = ctx.hasPermission("me.copilot:audit");
        return jdbc.query("SELECT * FROM me_copilot_turn WHERE session_id = ?" + (audit ? "" : " AND account_id = ?")
                + " ORDER BY at", (rs, i) -> turn(rs), audit ? new Object[] {sessionId} : new Object[] {sessionId, ctx.actorId()});
    }

    /** {@code GET /v1/copilot/sessions}：本人最近的会话。 */
    public List<Map<String, Object>> mySessions() {
        BasiraContext ctx = requireOrg();
        return jdbc.query("""
                SELECT DISTINCT ON (session_id) session_id, kind, question, at FROM me_copilot_turn
                WHERE account_id = ? ORDER BY session_id, at""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("session_id", rs.getString("session_id"));
            m.put("kind", rs.getString("kind"));
            m.put("first_question", cut(rs.getString("question"), 200));
            m.put("started_at", rs.getTimestamp("at").toInstant().toString());
            return m;
        }, ctx.actorId()).stream().sorted((a, b) -> ((String) b.get("started_at")).compareTo((String) a.get("started_at")))
                .limit(50).toList();
    }

    private Map<String, Object> turn(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("kind", rs.getString("kind"));
        m.put("session_id", rs.getString("session_id"));
        m.put("account_id", rs.getString("account_id"));
        m.put("question", rs.getString("question"));
        m.put("answer", rs.getString("answer"));
        try {
            m.put("citations", json.readValue(rs.getString("citations"), List.class));
        } catch (Exception e) {
            m.put("citations", List.of());
        }
        m.put("unsupported", rs.getBoolean("unsupported"));
        m.put("status", rs.getString("status"));
        m.put("at", rs.getTimestamp("at").toInstant().toString());
        return m;
    }

    private void save(Prepared p, String answer, List<Map<String, Object>> citations, boolean unsupported, String status, Provider provider) {
        ContextHolder.runWith(p.ctx(), () -> tx.executeWithoutResult(st -> {
            try {
                jdbc.update("""
                        INSERT INTO me_copilot_turn (id, org_id, kind, session_id, account_id, question, answer, citations, unsupported,
                          status, provider_id, prompt_version, at) VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?)""",
                        p.turnId(), p.ctx().orgId(), p.kind(), p.sessionId(), p.ctx().actorId(), p.question(), answer,
                        json.writeValueAsString(citations), unsupported, status, provider == null ? null : provider.id(),
                        p.prompt().version(), Timestamp.from(clock.instant()));
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }));
    }

    private void record(Prepared p, Provider provider, long units, long start, String outcome) {
        ContextHolder.runWith(p.ctx(), () -> tx.executeWithoutResult(st -> quotas.record(p.ctx().orgId(), p.kind(), provider.id(),
                provider.network(), null, units, (System.nanoTime() - start) / 1_000_000, outcome)));
    }

    private Map<String, Object> done(Prepared p, String answer, List<Map<String, Object>> citations, boolean unsupported, String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("turn_id", p.turnId());
        m.put("session_id", p.sessionId());
        m.put("status", status);
        m.put("answer", answer);
        m.put("citations", citations);
        m.put("unsupported", unsupported);
        if ("brief".equals(p.kind())) {
            m.put("mode", p.extra().get("mode"));
            m.put("omitted", p.extra().get("omitted"));
            if ("brief".equals(p.extra().get("mode")) && "OK".equals(status)) {
                @SuppressWarnings("unchecked")
                Set<String> trusted = (Set<String>) p.extra().get("trusted");
                Brief.Parsed parsed = Brief.parse(answer, String.valueOf(p.extra().get("language")), trusted);
                m.put("sections", parsed.sections());
                m.put("warnings", parsed.warnings());
            } else {
                m.put("warnings", List.of());
            }
        }
        return m;
    }

    /** 同一会话最近 3 轮（本人的），只作为上下文。 */
    private String history(String sessionId, String accountId) {
        List<String> turns = jdbc.query("""
                SELECT question, answer FROM me_copilot_turn WHERE session_id = ? AND account_id = ? AND kind = 'copilot'
                  AND status = 'OK' ORDER BY at DESC LIMIT 3""",
                (rs, i) -> "Q: " + cut(rs.getString(1), 500) + "\nA: " + cut(CITE.matcher(String.valueOf(rs.getString(2))).replaceAll(""), 800),
                sessionId, accountId);
        List<String> ordered = new ArrayList<>(turns);
        Collections.reverse(ordered);
        return String.join("\n", ordered);
    }

    // ---------------------------------------------------------------- 资料

    /** 检索：先用整句（混合检索，未启用语义检索时退回关键词），没有结果再按关键词逐个检索。 */
    void retrieve(String bearer, String question, List<Source> sources) {
        List<JsonNode> hits = search(bearer, cut(question, 200), "hybrid");
        if (hits.isEmpty()) {
            Set<String> seen = new LinkedHashSet<>();
            for (String term : terms(question)) {
                for (JsonNode h : search(bearer, term, "keyword")) {
                    if (seen.add(h.path("asset_id").asText())) {
                        hits.add(h);
                    }
                }
            }
        }
        List<String> terms = terms(question);
        for (JsonNode h : hits.subList(0, Math.min(5, hits.size()))) {
            if (sources.size() >= MAX_SOURCES) {
                break;
            }
            String assetId = h.path("asset_id").asText();
            List<JsonNode> segs = new ArrayList<>();
            try {
                data.get(bearer, "assets/" + assetId + "/segments").forEach(segs::add);
            } catch (UserDataClient.Rejected e) {
                continue;
            }
            segs.sort((a, b) -> Integer.compare(score(b, terms), score(a, terms)));
            int taken = 0;
            for (JsonNode s : segs) {
                if (taken >= 3 || sources.size() >= MAX_SOURCES || (taken > 0 && score(s, terms) == 0)) {
                    break;
                }
                Map<String, Object> ref = new LinkedHashMap<>();
                ref.put("type", "segment");
                ref.put("asset_id", assetId);
                ref.put("segment_id", s.path("id").asText());
                ref.put("title", h.path("title").asText(null));
                if (s.path("page").isNumber()) {
                    ref.put("page", s.path("page").asInt());
                }
                if (s.path("start_ms").isNumber()) {
                    ref.put("start_ms", s.path("start_ms").asLong());
                }
                String text = s.path("text").asText("");
                if (s.path("translation").isTextual()) {
                    text += "\n(translation) " + s.path("translation").asText();
                }
                add(sources, ref, text, h.path("classification").asText(null));
                taken++;
            }
            if (taken == 0 && h.path("snippet").isTextual()) {
                Map<String, Object> ref = new LinkedHashMap<>();
                ref.put("type", "asset");
                ref.put("asset_id", assetId);
                ref.put("title", h.path("title").asText(null));
                add(sources, ref, h.path("title").asText("") + "\n" + h.path("snippet").asText(), h.path("classification").asText(null));
            }
        }
    }

    /** 知识库：本组织和公共知识中的段落（混合检索；数据服务未启用语义检索时自动退回关键词）。 */
    void retrieveKnowledge(String bearer, String question, List<Source> sources) {
        if (cut(question, 200).strip().length() < 2) {
            return;
        }
        try {
            JsonNode items = data.post(bearer, "kb/search", Map.of("q", cut(question, 200).strip(), "mode", "hybrid", "limit", 4))
                    .path("items");
            for (JsonNode h : items) {
                if (sources.size() >= MAX_SOURCES) {
                    break;
                }
                Map<String, Object> ref = new LinkedHashMap<>();
                ref.put("type", "kb");
                ref.put("document_id", h.path("document_id").asText());
                ref.put("chunk_id", h.path("chunk_id").asText());
                ref.put("title", h.path("title").asText(null));
                if (h.path("heading").isTextual()) {
                    ref.put("heading", h.path("heading").asText());
                }
                add(sources, ref, h.path("text").asText(""), h.path("classification").asText(null));
            }
        } catch (UserDataClient.Rejected e) {
            // 没有知识库权限时只用素材；其他错误记录下来（问答照常进行）
            if (e.status() != 403) {
                org.slf4j.LoggerFactory.getLogger(CopilotService.class).warn("Knowledge base search failed: {}", e.getMessage());
            }
        }
    }

    private List<JsonNode> search(String bearer, String q, String mode) {
        List<JsonNode> out = new ArrayList<>();
        if (q.strip().length() < 2) {
            return out;
        }
        try {
            data.post(bearer, "search", Map.of("q", q.strip(), "mode", mode, "limit", 8)).path("items").forEach(out::add);
        } catch (UserDataClient.Rejected e) {
            if ("hybrid".equals(mode)) {
                return search(bearer, q, "keyword");
            }
        }
        return out;
    }

    /** 关键词：最长的 3 个词（中文等不分词的文字取 2–6 字的片段）。 */
    static List<String> terms(String question) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = TERM.matcher(question.toLowerCase(Locale.ROOT));
        while (m.find()) {
            String t = m.group();
            if (t.length() >= 2 && !STOP.contains(t)) {
                if (t.codePoints().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN) && t.length() > 6) {
                    for (int i = 0; i + 4 <= t.length() && out.size() < 12; i += 2) {
                        out.add(t.substring(i, i + 4));
                    }
                } else {
                    out.add(t);
                }
            }
        }
        return out.stream().sorted((a, b) -> Integer.compare(b.length(), a.length())).limit(3).toList();
    }

    private static int score(JsonNode seg, List<String> terms) {
        String t = (seg.path("text").asText("") + " " + seg.path("translation").asText("")).toLowerCase(Locale.ROOT);
        int n = 0;
        for (String term : terms) {
            if (t.contains(term)) {
                n++;
            }
        }
        return n;
    }

    /** 读取一个对象作为资料（不可见、不存在的跳过）。 */
    void object(String bearer, Map<String, Object> o, List<Source> sources) {
        String type = (String) o.get("type");
        String id = (String) o.get("id");
        if (sources.size() >= MAX_SOURCES * 2) {
            return;
        }
        try {
            switch (type) {
                case "entity" -> {
                    JsonNode e = data.get(bearer, "graph/entities/" + id);
                    JsonNode ent = e.has("entity") ? e.path("entity") : e;
                    add(sources, Map.of("type", "entity", "object_id", id, "title", ent.path("label").asText(id)), describe(ent,
                            List.of("type", "label", "aliases", "identifiers", "properties", "tier", "state", "first_seen", "last_seen")), null);
                }
                case "relation" -> {
                    JsonNode r = data.get(bearer, "graph/relations/" + id);
                    JsonNode rel = r.has("relation") ? r.path("relation") : r;
                    add(sources, Map.of("type", "relation", "object_id", id, "title", rel.path("type").asText(id)), describe(rel,
                            List.of("type", "source_entity_id", "target_entity_id", "source_label", "target_label", "description",
                                    "valid_from", "valid_to", "tier", "state", "admiralty_reliability", "admiralty_credibility")), null);
                }
                case "assessment" -> {
                    JsonNode a = data.get(bearer, "assessments/" + id);
                    add(sources, Map.of("type", "assessment", "object_id", id, "title", a.path("title").asText(id)), describe(a,
                            List.of("title", "conclusion", "confidence", "state", "valid_until", "basis")), null);
                }
                case "asset" -> {
                    JsonNode a = data.get(bearer, "assets/" + id);
                    StringBuilder sb = new StringBuilder(a.path("title").asText(""));
                    int n = 0;
                    for (JsonNode s : data.get(bearer, "assets/" + id + "/segments")) {
                        if (n++ >= 8) {
                            break;
                        }
                        sb.append('\n').append(s.path("text").asText(""));
                    }
                    add(sources, Map.of("type", "asset", "asset_id", id, "title", a.path("title").asText(id)), sb.toString(),
                            a.path("classification").asText(null));
                }
                default -> throw bad("objects");
            }
        } catch (UserDataClient.Rejected e) {
            // 不存在或不可见：不作为资料
        }
    }

    private static String describe(JsonNode n, List<String> fields) {
        StringBuilder sb = new StringBuilder();
        for (String f : fields) {
            JsonNode v = n.path(f);
            if (!v.isMissingNode() && !v.isNull() && !(v.isContainerNode() && v.isEmpty())) {
                sb.append(f).append(": ").append(v.isTextual() ? v.asText() : v.toString()).append('\n');
            }
        }
        return sb.toString().strip();
    }

    private static void add(List<Source> sources, Map<String, Object> ref, String text, String classification) {
        sources.add(new Source("S" + (sources.size() + 1), ref, cut(text, MAX_SOURCE_CHARS), classification));
    }

    private static String block(Source s) {
        return "[" + s.id() + "] " + (s.ref().get("title") == null ? "" : s.ref().get("title") + "\n") + s.text() + "\n\n";
    }

    static String material(List<Source> sources) {
        return material(sources, MAX_MATERIAL_CHARS);
    }

    static String material(List<Source> sources, int limit) {
        StringBuilder sb = new StringBuilder();
        for (Source s : sources) {
            String block = block(s);
            if (sb.length() + block.length() > limit) {
                break;
            }
            sb.append(block);
        }
        return sb.toString().strip();
    }

    private static Map<String, Object> refOf(Source s) {
        Map<String, Object> m = new LinkedHashMap<>(s.ref());
        m.put("id", s.id());
        m.put("snippet", cut(s.text(), 200));
        return m;
    }

    /** 按资料中的最高密级（没有密级的按组织默认，不认识的密级按最高档）选提供方：高密级资料不会交给外部模型。 */
    private List<Provider> candidates(String capability, BasiraContext ctx, List<Source> sources) {
        List<String> levels = props.getClassificationLevels();
        int max = Orgs.PUBLIC.equals(ctx.orgId()) ? 0 : Math.min(1, levels.size() - 1);
        for (Source s : sources) {
            // 不认识的密级（如知识库里填写的自由文本）按最高档处理，不能当作“内部”外发（评审 Z03）
            int i = s.classification() == null ? -1
                    : levels.contains(s.classification()) ? levels.indexOf(s.classification()) : levels.size() - 1;
            max = Math.max(max, i);
        }
        List<Provider> c = router.candidates(new RouteRequest(capability, ctx.orgId(), levels.get(max), ctx.actorId(), null))
                .stream().filter(p -> !p.builtin()).toList();
        if (c.isEmpty()) {
            throw new BasiraException(ModelErrors.NO_PROVIDER);
        }
        return c;
    }

    private static List<Map<String, Object>> objects(Object v, int max) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (v == null) {
            return out;
        }
        if (!(v instanceof List<?> l) || l.size() > max) {
            throw bad("objects");
        }
        for (Object o : l) {
            if (!(o instanceof Map<?, ?> m) || !(m.get("type") instanceof String t) || !(m.get("id") instanceof String id)
                    || !Set.of("entity", "relation", "assessment", "asset").contains(t) || !id.matches("[A-Za-z0-9_:-]{1,40}")) {
                throw bad("objects");
            }
            out.add(Map.of("type", t, "id", id));
        }
        return out;
    }

    private static BasiraContext requireOrg() {
        BasiraContext ctx = ContextHolder.require();
        if (Orgs.PLATFORM.equals(ctx.orgId()) || ctx.isService()) {
            throw new BasiraException(ModelErrors.ORG_NOT_ALLOWED);
        }
        return ctx;
    }

    private static String language(Map<String, Object> in) {
        Object l = in.get("language");
        if (l == null) {
            return "Chinese";
        }
        return switch (l.toString()) {
            case "zh" -> "Chinese";
            case "en" -> "English";
            case "ar" -> "Arabic";
            default -> throw bad("language");
        };
    }

    private static String text(Map<String, Object> in, String key, int max) {
        if (!(in.get(key) instanceof String s) || s.isBlank() || s.length() > max) {
            throw bad(key);
        }
        return s.strip();
    }

    static String cut(String s, int max) {
        return s == null ? null : s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static BasiraException bad(String field) {
        return new BasiraException(ModelErrors.BAD_REQUEST, Msg.of("me.field", field));
    }
}
