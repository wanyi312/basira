package com.basira.biz;

import com.basira.sdk.core.text.MatchKeys;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.yaml.snakeyaml.Yaml;

/**
 * 模拟：账号权限服务（公钥、服务令牌、权限快照按 permissions.yml 的预置角色生成、按角色查账号）、
 * 数据/知识服务（/data 下，内存中的素材、实体、关系、证据、研判结论）、通知交付服务的授权核对（/ntf 下）。
 */
final class StubServices {

    static final ObjectMapper JSON = new ObjectMapper();

    record Account(String id, String org, String role) {
    }

    static final List<Account> ACCOUNTS = List.of(
            new Account("A-REV1", "ORG-A", "REVIEWER"), new Account("A-REV2", "ORG-A", "REVIEWER"),
            new Account("A-MEM", "ORG-A", "MEMBER"), new Account("A-ADM", "ORG-A", "ORG_ADMIN"),
            new Account("B-REV1", "ORG-B", "REVIEWER"), new Account("B-REV2", "ORG-B", "REVIEWER"),
            new Account("B-ADM", "ORG-B", "ORG_ADMIN"),
            new Account("C-MEM", "ORG-C", "MEMBER"), new Account("C-ADM", "ORG-C", "ORG_ADMIN"),
            new Account("D-REV1", "ORG-D", "REVIEWER"), new Account("D-ADM", "ORG-D", "ORG_ADMIN"),
            new Account("E-REV1", "ORG-E", "REVIEWER"), new Account("E-ADM", "ORG-E", "ORG_ADMIN"),
            new Account("F-REV1", "ORG-F", "REVIEWER"), new Account("F-MEM", "ORG-F", "MEMBER"), new Account("F-ADM", "ORG-F", "ORG_ADMIN"),
            new Account("F-MEM2", "ORG-F", "MEMBER"), new Account("F-MEM3", "ORG-F", "MEMBER"),
            new Account("G-REV1", "ORG-G", "REVIEWER"), new Account("G-ADM", "ORG-G", "ORG_ADMIN"),
            new Account("P-CUR1", "PUBLIC", "PUBLIC_CURATOR"), new Account("P-CUR2", "PUBLIC", "PUBLIC_CURATOR"));

    final HttpServer server;
    // ---- 数据/知识服务的状态
    final Map<String, Map<String, Object>> assets = new ConcurrentHashMap<>();
    final Map<String, Map<String, Object>> entities = new ConcurrentHashMap<>();
    /** 可能同一目标（实体 → 候选），以及最近一次查询的参数。 */
    final Map<String, List<Map<String, Object>>> similar = new java.util.concurrent.ConcurrentHashMap<>();
    volatile Map<String, Object> lastSimilarQuery;

    /** 收到的 /graph/demote 请求体（评审 Z31）。 */
    final List<Map<String, Object>> demotes = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** 收到的 /graph/changes 请求体（按顺序）。 */
    final List<Map<String, Object>> changeBodies = new java.util.concurrent.CopyOnWriteArrayList<>();
    final List<String[]> modelCalls = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    final Map<String, Map<String, Object>> relations = new ConcurrentHashMap<>();
    final List<Map<String, Object>> evidence = new CopyOnWriteArrayList<>();
    final Map<String, Map<String, Object>> assessments = new ConcurrentHashMap<>();
    final Map<String, Object> idempotent = new ConcurrentHashMap<>();
    final List<String> calls = new CopyOnWriteArrayList<>();
    final List<Map<String, Object>> promotes = new CopyOnWriteArrayList<>();
    final List<Map<String, Object>> segments = new CopyOnWriteArrayList<>();
    final List<Map<String, Object>> merges = new CopyOnWriteArrayList<>();
    final List<Map<String, Object>> splits = new CopyOnWriteArrayList<>();
    final List<Map<String, Object>> corrections = new CopyOnWriteArrayList<>();
    final AtomicInteger seq = new AtomicInteger();
    volatile boolean entityFails;
    volatile boolean summarizeFails;
    volatile boolean promoteFails;
    /** 合并保留这个实体时返回版本冲突（评审 Z26：审批通过后执行失败）。 */
    volatile String mergeConflictKeep;
    /** 最近一次说话人身份确认 / 撤销请求（方法 路径 和请求体）。 */
    volatile String lastSpeakerCall;
    volatile Map<String, Object> lastSpeakerBody;

    StubServices(RSAKey key) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        String jwks = new JWKSet(key.toPublicJWK()).toString();
        Map<String, List<String>> rolePerms = rolePermissions();
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            Map<String, List<String>> q = query(ex.getRequestURI().getRawQuery());
            try {
                if (path.equals("/.well-known/jwks.json")) {
                    send(ex, 200, jwks.getBytes(StandardCharsets.UTF_8));
                } else if (path.equals("/internal/service-token")) {
                    ok(ex, Map.of("token", "svc-token", "expires_at", "2099-01-01T00:00:00Z"));
                } else if (path.equals("/internal/permission-snapshot")) {
                    Map<String, Object> rp = new LinkedHashMap<>();
                    for (String org : List.of("ORG-A", "ORG-B", "ORG-C", "ORG-D", "ORG-E", "ORG-F", "ORG-G", "ORG-T", "PUBLIC")) {
                        for (String r : List.of("ORG_ADMIN", "REVIEWER", "MEMBER", "PUBLIC_CURATOR")) {
                            rp.put(org + ":" + r, rolePerms.getOrDefault(r, List.of()));
                        }
                    }
                    rp.put("ROLE-SYS_ADMIN", rolePerms.getOrDefault("SYS_ADMIN", List.of()));
                    ok(ex, Map.of("version", 1, "role_permissions", rp));
                } else if (path.matches("/internal/accounts/[^/]+/authz")) {
                    ok(ex, Map.of("authz_version", 1, "status", "ACTIVE"));
                } else if (path.equals("/internal/permissions/register")) {
                    ok(ex, Map.of("snapshot_version", 1));
                } else if (path.equals("/internal/roles")) {
                    // 角色的状态、权限点、持有人数（没有 org_id 时为角色模板）
                    List<Map<String, Object>> out = new ArrayList<>();
                    String org = first(q, "org_id");
                    for (String code : first(q, "codes").split(",")) {
                        if (!rolePerms.containsKey(code) || "SYS_ADMIN".equals(code)) {
                            continue;
                        }
                        Map<String, Object> r = new LinkedHashMap<>();
                        r.put("code", code);
                        r.put("status", "ACTIVE");
                        r.put("permissions", rolePerms.get(code));
                        if (org != null) {
                            r.put("holders", ACCOUNTS.stream().filter(a -> a.org().equals(org) && a.role().equals(code)).count());
                        }
                        out.add(r);
                    }
                    ok(ex, out);
                } else if (path.equals("/internal/orgs")) {
                    List<Map<String, Object>> out = new ArrayList<>();
                    ACCOUNTS.stream().map(Account::org).distinct().forEach(o -> out.add(Map.of("id", o, "type",
                            "PUBLIC".equals(o) ? "PUBLIC" : "TENANT", "name", o)));
                    ok(ex, out);
                } else if (path.equals("/internal/accounts")) {
                    List<Map<String, Object>> out = new ArrayList<>();
                    Set<String> ids = q.containsKey("ids") ? Set.of(q.get("ids").get(0).split(",")) : null;
                    List<String> need = first(q, "permissions") == null ? List.of() : List.of(first(q, "permissions").split(","));
                    for (Account a : ACCOUNTS) {
                        boolean match = ids != null ? ids.contains(a.id())
                                : a.org().equals(first(q, "org_id")) && (first(q, "role_code") == null || a.role().equals(first(q, "role_code")))
                                && rolePerms.getOrDefault(a.role(), List.of()).containsAll(need);
                        if (match) {
                            out.add(Map.of("id", a.id(), "org_id", a.org(), "employee_no", a.id(), "display_name", "Name " + a.id()));
                        }
                    }
                    ok(ex, out);
                } else if (path.startsWith("/ntf/internal/grants/")) {
                    ok(ex, Map.of("valid", path.endsWith("/GRANT-OK")));
                } else if (path.startsWith("/data/")) {
                    data(ex, path.substring("/data".length()), q);
                } else if (path.startsWith("/model/")) {
                    // 模型引擎：记录转发的请求（令牌、正文），问答和起草返回 SSE
                    String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    modelCalls.add(new String[] {ex.getRequestMethod() + " " + path, ex.getRequestHeaders().getFirst("Authorization"), body});
                    if (path.equals("/model/v1/copilot") || path.equals("/model/v1/draft")) {
                        byte[] sse = ("event:sources\ndata:{\"sources\":[]}\n\nevent:delta\ndata:{\"text\":\"你好\"}\n\n"
                                + "event:done\ndata:{\"answer\":\"你好\"}\n\n").getBytes(StandardCharsets.UTF_8);
                        ex.getResponseHeaders().add("Content-Type", "text/event-stream");
                        ex.sendResponseHeaders(200, sse.length);
                        ex.getResponseBody().write(sse);
                        ex.close();
                    } else if (path.equals("/model/v1/brief")) {
                        // AI 研判：sources、delta、done（done 由业务服务保存）
                        String done = JSON.writeValueAsString(Map.of("turn_id", "CPT-B" + seq.incrementAndGet(), "status", "OK",
                                "mode", body.contains("followup") ? "followup" : "brief", "answer", "Bottom line [S1].",
                                "sections", Map.of("bluf", "Bottom line [S1]."), "warnings", List.of()));
                        byte[] sse = ("event:sources\ndata:{\"sources\":[]}\n\nevent:delta\ndata:{\"text\":\"Bottom\"}\n\n"
                                + "event:done\ndata:" + done + "\n\n").getBytes(StandardCharsets.UTF_8);
                        ex.getResponseHeaders().add("Content-Type", "text/event-stream");
                        ex.sendResponseHeaders(200, sse.length);
                        ex.getResponseBody().write(sse);
                        ex.close();
                    } else if (path.equals("/model/v1/fact-check")) {
                        if (factClaims == null) {
                            send(ex, 503, "{\"code\":\"ME-UNAVAIL-0001\"}".getBytes(StandardCharsets.UTF_8));
                        } else {
                            ok(ex, Map.of("claims", factClaims, "model_name", "stub-llm"));
                        }
                    } else if (path.equals("/model/v1/summarize")) {
                        if (summarizeFails) {
                            send(ex, 429, "{\"code\":\"ME-LIMIT-0001\"}".getBytes(StandardCharsets.UTF_8));
                        } else {
                            ok(ex, Map.of("summary", "一架飞机发出紧急代码，需立即核实。", "model_name", "stub-llm"));
                        }
                    } else {
                        ok(ex, List.of(Map.of("session_id", "CPS-1")));
                    }
                } else {
                    send(ex, 404, "{}".getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                send(ex, 500, e.toString().getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, List<String>> rolePermissions() {
        Map<String, List<String>> out = new HashMap<>();
        try (InputStream in = StubServices.class.getResourceAsStream("/permissions.yml")) {
            Map<String, Object> y = new Yaml().load(in);
            for (Map<String, Object> p : (List<Map<String, Object>>) y.get("permissions")) {
                for (Object r : (List<Object>) p.get("preset")) {
                    out.computeIfAbsent(r.toString(), k -> new ArrayList<>()).add((String) p.get("code"));
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    String uri() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    // ------------------------------------------------------------------ 数据/知识服务

    /** 同一事件的平台数（GET /assets/{id}/same-event），没有设置时为 1。 */
    final Map<String, Integer> sameEvents = new java.util.concurrent.ConcurrentHashMap<>();
    /** 同一事件的其他报道（事实检测的对照材料）。 */
    final Map<String, List<Map<String, Object>>> sameEventReports = new java.util.concurrent.ConcurrentHashMap<>();
    /** 以用户令牌转发到数据服务的请求。 */
    final List<String> userDataCalls = new CopyOnWriteArrayList<>();
    volatile Map<String, Object> lastEvidenceQuery;
    /** 航迹点（航迹键 → 点，按时间排序）和读取记录（“键 from to”）。 */
    final Map<String, List<Map<String, Object>>> trackPoints = new java.util.concurrent.ConcurrentHashMap<>();
    final List<String> trackPointCalls = new java.util.concurrent.CopyOnWriteArrayList<>();
    volatile Map<String, List<String>> lastAssessmentQuery;
    /** 事实检测的模型回答（claims）；为 null 时返回 503。 */
    volatile List<Map<String, Object>> factClaims;

    private static String method(HttpExchange ex) {
        return ex.getRequestMethod();
    }

    void putAsset(String id, String org, Map<String, Object> asset, List<Map<String, Object>> mentions,
                  List<Map<String, Object>> assertions, List<Map<String, Object>> segments) {
        Map<String, Object> a = new LinkedHashMap<>(asset);
        a.put("id", id);
        a.put("org_id", org);
        assets.put(id, Map.of("asset", a, "mentions", mentions, "assertions", assertions, "segments", segments));
    }

    Map<String, Object> putEntity(String id, String org, String type, String label, Map<String, String> ids) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("id", id);
        e.put("org_id", org);
        e.put("type", type);
        e.put("label", label);
        e.put("identifiers", ids);
        e.put("public_entity_id", null);
        e.put("tier", "CANDIDATE");
        e.put("state", "active");
        e.put("version", 1);
        entities.put(id, e);
        return e;
    }

    private static boolean visible(Map<String, Object> o, String org) {
        return o != null && (org.equals(o.get("org_id")) || "PUBLIC".equals(o.get("org_id")));
    }

    @SuppressWarnings("unchecked")
    private void data(HttpExchange ex, String path, Map<String, List<String>> q) throws IOException {
        String headerOrg = ex.getRequestHeaders().getFirst("X-Basira-Org-Id");
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        if (headerOrg == null && auth != null && auth.startsWith("Bearer ")) {
            // 以用户本人的令牌转发的请求：组织取自令牌
            String[] parts = auth.substring(7).split("\\.");
            Map<String, Object> claims = JSON.readValue(java.util.Base64.getUrlDecoder().decode(parts[1]), new TypeReference<Map<String, Object>>() { });
            headerOrg = (String) claims.get("org_id");
            userDataCalls.add(method(ex) + " " + path + " " + headerOrg);
        }
        final String org = headerOrg;
        String method = ex.getRequestMethod();
        calls.add(method + " " + path + " " + org);
        Map<String, Object> body = method.equals("GET") ? Map.of()
                : JSON.readValue(ex.getRequestBody().readAllBytes(), new TypeReference<Map<String, Object>>() { });
        String key = ex.getRequestHeaders().getFirst("Idempotency-Key");
        if (key != null && idempotent.containsKey(org + "|" + key)) {
            ok(ex, idempotent.get(org + "|" + key));
            return;
        }
        String[] p = path.substring(1).split("/");
        Object result;
        if (p[0].equals("assets") && p.length == 3 && p[2].equals("transcript") && "POST".equals(method)) {
            lastSpeakerCall = method + " " + path;
            lastSpeakerBody = body;
            ok(ex, Map.of("asset_id", p[1], "version", 1, "changed_seqs", List.of(0)));
            return;
        }
        if (p[0].equals("assets") && p.length == 3 && (p[2].equals("archive") || p[2].equals("restore"))) {
            lastSpeakerCall = method + " " + path;
            lastSpeakerBody = body;
            ok(ex, Map.of("id", p[1], "status", p[2].equals("archive") ? "ARCHIVED" : "STORED"));
            return;
        }
        if (p[0].equals("assets") && p.length == 5 && p[2].equals("speakers") && p[4].startsWith("identity")) {
            lastSpeakerCall = method + " " + path;
            lastSpeakerBody = body;
            Map<String, Object> r = new LinkedHashMap<>(body);
            r.put("label", p[3]);
            ok(ex, r);
            return;
        }
        if (p[0].equals("assets") && !path.equals("/assets/graph-objects")) {
            Map<String, Object> a = assets.get(p[1]);
            if (a == null || !visible((Map<String, Object>) a.get("asset"), org)) {
                error(ex, 404, "DATA-NOTFOUND-0001");
                return;
            }
            if (p.length == 3 && p[2].equals("correct")) {
                Map<String, Object> rec = new LinkedHashMap<>(body);
                rec.put("asset_id", p[1]);
                corrections.add(rec);
                Map<String, Object> as = (Map<String, Object>) a.get("asset");
                if (body.get("classification") != null) {
                    as.put("classification", body.get("classification"));
                }
                if (body.get("language") != null) {
                    as.put("language", body.get("language"));
                }
                result = as;
            } else if (p.length == 3 && p[2].equals("same-event")) {
                Map<String, Object> se = new LinkedHashMap<>();
                se.put("asset_id", p[1]);
                se.put("hours", 48);
                se.put("platform_count", sameEvents.getOrDefault(p[1], 1));
                se.put("reports", sameEventReports.getOrDefault(p[1], List.of()));
                result = se;
            } else if (p.length == 3 && p[2].equals("acquisitions")) {
                result = Map.of("acquisitions", List.of(), "corrections",
                        corrections.stream().filter(c -> p[1].equals(c.get("asset_id"))).toList());
            } else {
                result = p.length == 2 ? a.get("asset") : a.get(p[2]);
            }
        } else if (path.equals("/graph/entities")) {
            String needle = q.getOrDefault("q", List.of("")).get(0).toLowerCase(java.util.Locale.ROOT);
            String onlyOrg = q.getOrDefault("org", List.of("")).get(0);
            List<Map<String, Object>> items = entities.values().stream()
                    .filter(e -> visible(e, org) && !"merged".equals(e.get("state")))
                    .filter(e -> onlyOrg.isEmpty() || onlyOrg.equals(e.get("org_id")))
                    .filter(e -> String.valueOf(e.get("label")).toLowerCase(java.util.Locale.ROOT).contains(needle)).toList();
            result = Map.of("items", items, "total", items.size(), "has_more", false);
        } else if (path.equals("/graph/resolve")) {
            Set<String> keys = new LinkedHashSet<>(q.getOrDefault("keys", List.of()));
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> e : entities.values()) {
                boolean withDenied = q.getOrDefault("include_denied", List.of()).contains("true");
                if (!visible(e, org) || "merged".equals(e.get("state")) || (!withDenied && "denied".equals(e.get("state")))) {
                    continue;
                }
                Set<String> ek = MatchKeys.keys((String) e.get("label"), (List<String>) e.getOrDefault("aliases", List.of()),
                        (Map<String, String>) e.get("identifiers"));
                List<String> matched = ek.stream().filter(keys::contains).toList();
                if (!matched.isEmpty()) {
                    out.add(Map.of("entity", e, "matched_keys", matched, "identifier_match", matched.stream().anyMatch(k -> k.startsWith("id:"))));
                }
            }
            result = out;
        } else if (p[0].equals("graph") && p[1].equals("entities") && p.length == 4 && p[3].equals("property-values")) {
            Map<String, Object> e = entities.get(p[2]);
            if (!visible(e, org)) {
                error(ex, 404, "DATA-NOTFOUND-0002");
                return;
            }
            result = List.of(Map.of("id", "PV-S1", "entity_id", p[2], "property", "flag", "value", "US", "source_kind", "extracted",
                    "include_retracted", q.getOrDefault("include_retracted", List.of()).contains("true")));
        } else if (p[0].equals("graph") && p[1].equals("entities") && p.length == 3) {
            if (entityFails) {
                error(ex, 503, "DATA-UNAVAIL-0001");
                return;
            }
            Map<String, Object> e = entities.get(p[2]);
            if (!visible(e, org)) {
                error(ex, 404, "DATA-NOTFOUND-0002");
                return;
            }
            result = e;
        } else if (p[0].equals("graph") && p[1].equals("relations")) {
            Map<String, Object> r = relations.get(p[2]);
            if (!visible(r, org)) {
                error(ex, 404, "DATA-NOTFOUND-0002");
                return;
            }
            result = r;
        } else if (p[0].equals("lineage")) {
            Map<String, Object> r = relations.get(p[2]);
            if (!visible(r, org)) {
                error(ex, 404, "DATA-NOTFOUND-0002");
                return;
            }
            List<Map<String, Object>> ends = new ArrayList<>();
            for (String k : List.of("source_entity_id", "target_entity_id")) {
                Map<String, Object> e = entities.get(String.valueOf(r.get(k)));
                ends.add(visible(e, org) ? e : null);
            }
            result = Map.of("object", r, "evidence", evidence.stream().filter(e -> p[2].equals(e.get("relation_id"))).toList(),
                    "endpoints", ends);
        } else if (path.equals("/graph/subgraph")) {
            List<String> seeds = (List<String>) body.get("seed_ids");
            List<String> types = (List<String>) body.getOrDefault("relation_types", List.of());
            List<Map<String, Object>> edges = relations.values().stream().filter(r -> visible(r, org))
                    .filter(r -> seeds.contains(r.get("source_entity_id")) || seeds.contains(r.get("target_entity_id")))
                    .filter(r -> types.isEmpty() || types.contains(r.get("type"))).toList();
            java.util.Set<String> ids = new java.util.LinkedHashSet<>(seeds);
            edges.forEach(r -> {
                ids.add((String) r.get("source_entity_id"));
                ids.add((String) r.get("target_entity_id"));
            });
            List<Map<String, Object>> nodes = ids.stream().map(entities::get).filter(e -> visible(e, org)).toList();
            result = Map.of("nodes", nodes, "edges", edges, "truncated", false);
        } else if (path.equals("/graph/evidence:query")) {
            lastEvidenceQuery = body;
            Map<String, Object> rels = new LinkedHashMap<>();
            for (String rid : (List<String>) body.getOrDefault("relation_ids", List.of())) {
                List<Map<String, Object>> items = evidence.stream().filter(e -> rid.equals(e.get("relation_id"))).toList();
                if (!items.isEmpty() && visible(relations.get(rid), org)) {
                    rels.put(rid, Map.of("total", items.size(), "items", items));
                }
            }
            result = Map.of("relations", rels, "entities", Map.of());
        } else if (path.equals("/assets/graph-objects")) {
            List<String> found = new ArrayList<>();
            java.util.Set<String> ents = new java.util.LinkedHashSet<>();
            java.util.Set<String> rels = new java.util.LinkedHashSet<>();
            for (String aid : (List<String>) body.get("asset_ids")) {
                Map<String, Object> a = assets.get(aid);
                if (a == null || !visible((Map<String, Object>) a.get("asset"), org)) {
                    continue;
                }
                found.add(aid);
                for (Map<String, Object> e : evidence) {
                    if (aid.equals(e.get("asset_id")) && e.get("relation_id") != null) {
                        Map<String, Object> r = relations.get(e.get("relation_id"));
                        rels.add((String) r.get("id"));
                        ents.add((String) r.get("source_entity_id"));
                        ents.add((String) r.get("target_entity_id"));
                    } else if (aid.equals(e.get("asset_id")) && e.get("entity_id") != null) {
                        ents.add((String) e.get("entity_id"));
                    }
                }
            }
            result = Map.of("asset_ids", found, "entity_ids", new ArrayList<>(ents), "relation_ids", new ArrayList<>(rels));
        } else if (p[0].equals("assessments") && p.length == 1 && method.equals("GET") && q.containsKey("basis_any")) {
            lastAssessmentQuery = q;
            List<String> any = q.get("basis_any");
            List<String> states = q.getOrDefault("states", List.of());
            result = assessments.values().stream().filter(a -> visible(a, org))
                    .filter(a -> states.isEmpty() || states.contains(a.get("state")))
                    .filter(a -> ((List<Map<String, Object>>) a.getOrDefault("basis", List.of())).stream()
                            .anyMatch(b -> any.contains(b.get("type") + ":" + b.get("id")))).toList();
        } else if (path.matches("/tracks/[^/]+/points") && "GET".equals(method)) {
            String from = q.get("from").get(0), to = q.get("to").get(0);
            trackPointCalls.add(p[1] + " " + from + " " + to);
            java.time.Instant f = java.time.Instant.parse(from), t = java.time.Instant.parse(to);
            result = Map.of("track_key", p[1], "truncated", false, "points", trackPoints.getOrDefault(p[1], List.of()).stream()
                    .filter(x -> { java.time.Instant ts = java.time.Instant.parse((String) x.get("ts")); return !ts.isBefore(f) && ts.isBefore(t); })
                    .toList());
        } else if (path.matches("/tracks/[^/]+/segments")) {
            segments.add(new LinkedHashMap<>(body));
            segments.get(segments.size() - 1).put("track_key", p[1]);
            segments.get(segments.size() - 1).put("org_id", org);
            result = Map.of("id", "TSG-" + segments.size(), "point_count", 3, "created", true);
        } else if (path.equals("/graph/changes")) {
            Object r = changes(org, body);
            if (r instanceof Integer status) {
                error(ex, status, "DATA-CONFLICT-0001");
                return;
            }
            result = r;
        } else if (path.equals("/graph/demote")) {
            // 可信降级（评审 Z31）
            Map<String, Object> rec = new LinkedHashMap<>(body);
            rec.put("org", org);
            demotes.add(rec);
            Map<String, Object> o = "entity".equals(body.get("type")) ? entities.get(body.get("id")) : relations.get(body.get("id"));
            o.put("tier", "CANDIDATE");
            o.put("version", (Integer) o.get("version") + 1);
            result = Map.of("demoted", Map.of("object_type", body.get("type"), "object_id", body.get("id")));
        } else if (path.equals("/graph/promote")) {
            if (promoteFails) {
                error(ex, 409, "DATA-CONFLICT-0001");
                return;
            }
            Map<String, Object> rec = new LinkedHashMap<>(body);
            rec.put("org", org);
            promotes.add(rec);
            for (Map<String, Object> a : (List<Map<String, Object>>) body.getOrDefault("assessments", List.of())) {
                Map<String, Object> as = assessments.get(a.get("id"));
                as.put("state", "verified");
                as.put("version", (Integer) as.get("version") + 1);
            }
            for (Map<String, Object> rr : (List<Map<String, Object>>) body.getOrDefault("relations", List.of())) {
                relations.get(rr.get("id")).put("tier", "TRUSTED");
            }
            result = Map.of("approval_id", body.get("approval_id"), "promoted", List.of());
        } else if (p[0].equals("graph") && p[1].equals("entities") && p.length == 4 && p[3].equals("similar")) {
            lastSimilarQuery = body;
            result = similar.getOrDefault(p[2], List.of());
        } else if (p[0].equals("graph") && p[1].equals("entities") && p.length == 4 && p[3].equals("merges")) {
            result = merges.stream().filter(m -> p[2].equals(m.get("keep")) && org.equals(m.get("org")))
                    .flatMap(m -> ((List<?>) m.get("merge_ids")).stream()
                            .filter(id -> splits.stream().noneMatch(x -> id.equals(x.get("merged_id")) && p[2].equals(x.get("keep"))))
                            .map(id -> Map.<String, Object>of("id", "MRG-" + id, "merged_id", id, "merged_label",
                                    entities.containsKey(id) ? entities.get(id).get("label") : id, "evidence_after", 1, "relations_after", 0)))
                    .toList();
        } else if (p[0].equals("graph") && p[1].equals("entities") && p.length == 4 && p[3].equals("split")) {
            Map<String, Object> rec = new LinkedHashMap<>(body);
            rec.put("keep", p[2]);
            rec.put("org", org);
            splits.add(rec);
            result = Map.of("id", p[2], "split_id", body.get("merged_id"));
        } else if (p[0].equals("graph") && p[1].equals("entities") && p.length == 4 && p[3].equals("merge")) {
            if (p[2].equals(mergeConflictKeep)) {
                send(ex, 409, JSON.writeValueAsBytes(Map.of("code", "DATA-CONFLICT-0001", "message", "提交审批之后 " + p[2] + " 已被修改（label）")));
                return;
            }
            Map<String, Object> rec = new LinkedHashMap<>(body);
            rec.put("keep", p[2]);
            rec.put("org", org);
            merges.add(rec);
            result = Map.of("id", p[2]);
        } else if (p[0].equals("assessments")) {
            if (method.equals("POST") && p.length == 3 && p[2].equals("rebaseline")) {
                Map<String, Object> a = assessments.get(p[1]);
                a.put("rebaseline_reason", body.get("reason"));
                a.put("version", (Integer) a.get("version") + 1);
                result = Map.of("id", p[1], "version", a.get("version"), "reviewed_changes", List.of());
            } else if (method.equals("POST")) {
                String id = "ASM-" + seq.incrementAndGet();
                Map<String, Object> a = new LinkedHashMap<>(body);
                a.put("id", id);
                a.put("org_id", org);
                a.put("version", 1);
                assessments.put(id, a);
                result = a;
            } else {
                Map<String, Object> a = assessments.get(p[1]);
                if (!visible(a, org)) {
                    error(ex, 404, "DATA-NOTFOUND-0003");
                    return;
                }
                if (method.equals("PUT")) {
                    if (!a.get("version").equals(body.get("expected_version"))) {
                        error(ex, 409, "DATA-CONFLICT-0001");
                        return;
                    }
                    a.putAll(body);
                    a.remove("expected_version");
                    a.put("version", (Integer) a.get("version") + 1);
                }
                result = a;
            }
        } else {
            error(ex, 404, "DATA-NOTFOUND-0000");
            return;
        }
        if (key != null && !method.equals("GET")) {
            idempotent.put(org + "|" + key, result);
        }
        ok(ex, result);
    }

    /** 简化的 /graph/changes：新建（ref）或按 ID 修改（核对 expected_version），证据追加。 */
    @SuppressWarnings("unchecked")
    private synchronized Object changes(String org, Map<String, Object> body) {
        changeBodies.add(body);
        Map<String, String> refs = new HashMap<>();
        List<Map<String, Object>> outE = new ArrayList<>();
        for (Map<String, Object> in : (List<Map<String, Object>>) body.getOrDefault("entities", List.of())) {
            if (in.get("id") != null) {
                Map<String, Object> e = entities.get(in.get("id"));
                if (!e.get("version").equals(in.get("expected_version"))) {
                    return 409;
                }
                in.forEach((k, v) -> {
                    if (!k.equals("id") && !k.equals("expected_version")) {
                        e.put(k, v);
                    }
                });
                e.put("version", (Integer) e.get("version") + 1);
                outE.add(Map.of("id", e.get("id"), "version", e.get("version"), "changed", true));
            } else {
                String id = "ENT-" + seq.incrementAndGet();
                Map<String, Object> e = putEntity(id, org, (String) in.get("type"), (String) in.get("label"),
                        (Map<String, String>) in.getOrDefault("identifiers", Map.of()));
                e.put("public_entity_id", in.get("public_entity_id"));
                if (in.get("aliases") != null) {
                    e.put("aliases", in.get("aliases"));
                }
                refs.put((String) in.get("ref"), id);
                outE.add(Map.of("id", id, "version", 1, "changed", true));
            }
        }
        List<Map<String, Object>> outR = new ArrayList<>();
        Map<String, String> relRefs = new HashMap<>();
        for (Map<String, Object> in : (List<Map<String, Object>>) body.getOrDefault("relations", List.of())) {
            if (in.get("id") != null) {
                Map<String, Object> r = relations.get(in.get("id"));
                if (!r.get("version").equals(in.get("expected_version"))) {
                    return 409;
                }
                in.forEach((k, v) -> {
                    if (!k.equals("id") && !k.equals("expected_version")) {
                        r.put(k, v);
                    }
                });
                r.put("version", (Integer) r.get("version") + 1);
                outR.add(Map.of("id", r.get("id"), "version", r.get("version"), "changed", true));
            } else {
                String id = "REL-" + seq.incrementAndGet();
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("id", id);
                r.put("org_id", org);
                r.put("source_entity_id", resolveRef((Map<String, Object>) in.get("source"), refs));
                r.put("target_entity_id", resolveRef((Map<String, Object>) in.get("target"), refs));
                r.put("type", in.get("type"));
                r.put("tier", "CANDIDATE");
                r.put("state", in.getOrDefault("state", "system_discovered"));
                r.put("corroboration_strength", null);
                r.put("version", 1);
                relations.put(id, r);
                relRefs.put((String) in.get("ref"), id);
                outR.add(Map.of("id", id, "version", 1, "changed", true));
            }
        }
        List<String> evIds = new ArrayList<>();
        for (Map<String, Object> in : (List<Map<String, Object>>) body.getOrDefault("evidence", List.of())) {
            // 与数据服务一致：证据挂在关系或实体上（二选一）
            String rid = in.get("relation") == null ? null : resolveRef((Map<String, Object>) in.get("relation"), relRefs);
            String eid = in.get("entity") == null ? null : resolveRef((Map<String, Object>) in.get("entity"), refs);
            String id = "EVD-" + seq.incrementAndGet();
            Map<String, Object> asset = (Map<String, Object>) assets.get(in.get("asset_id")).get("asset");
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("id", id);
            ev.put("relation_id", rid);
            ev.put("entity_id", eid);
            ev.put("segment_id", in.get("segment_id"));
            ev.put("asset_id", in.get("asset_id"));
            ev.put("source_family", in.get("source_family"));
            ev.put("captured_at", asset.get("captured_at"));
            ev.put("snippet", in.get("snippet"));
            ev.put("kind", in.getOrDefault("kind", "machine"));
            evidence.add(ev);
            evIds.add(id);
        }
        return Map.of("entities", outE, "relations", outR, "evidence_ids", evIds);
    }

    private static String resolveRef(Map<String, Object> r, Map<String, String> refs) {
        return r.get("id") != null ? (String) r.get("id") : refs.get((String) r.get("ref"));
    }

    // ------------------------------------------------------------------ 工具

    private static String first(Map<String, List<String>> q, String k) {
        List<String> v = q.get(k);
        return v == null || v.isEmpty() ? null : v.get(0);
    }

    private static Map<String, List<String>> query(String raw) {
        Map<String, List<String>> out = new HashMap<>();
        if (raw != null) {
            for (String kv : raw.split("&")) {
                int i = kv.indexOf('=');
                String k = URLDecoder.decode(i < 0 ? kv : kv.substring(0, i), StandardCharsets.UTF_8);
                String v = i < 0 ? "" : URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8);
                out.computeIfAbsent(k, x -> new ArrayList<>()).add(v);
            }
        }
        return out;
    }

    private static void ok(HttpExchange ex, Object data) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "OK");
        body.put("data", data);
        send(ex, 200, JSON.writeValueAsBytes(body));
    }

    private static void error(HttpExchange ex, int status, String code) throws IOException {
        send(ex, status, JSON.writeValueAsBytes(Map.of("code", code, "message", code)));
    }

    private static void send(HttpExchange ex, int status, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            ex.getResponseBody().write(body);
        }
        ex.close();
    }

    static List<String> ids(Collection<Map<String, Object>> l) {
        return l.stream().map(m -> (String) m.get("id")).toList();
    }
}
