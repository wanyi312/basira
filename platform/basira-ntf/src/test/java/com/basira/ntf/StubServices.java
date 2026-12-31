package com.basira.ntf;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

/** 模拟账号权限服务（内部接口、公钥）和业务服务（报告快照、未完成审批任务）。 */
final class StubServices {

    record Account(String id, String orgId, String employeeNo, String displayName, List<String> roles) {
    }

    record Call(String path, Map<String, String> headers) {
    }

    static final List<Account> ACCOUNTS = List.of(
            new Account("A-ADMIN", "ORG-A", "E100", "甲管理员", List.of("ORG_ADMIN")),
            new Account("A-REV", "ORG-A", "E101", "甲审核员", List.of("REVIEWER")),
            new Account("A-M1", "ORG-A", "E102", "甲成员一", List.of("MEMBER")),
            new Account("A-M2", "ORG-A", "E103", "甲成员二", List.of("MEMBER")),
            new Account("B-ADMIN", "ORG-B", "E200", "乙管理员", List.of("ORG_ADMIN")),
            new Account("B-M1", "ORG-B", "E201", "乙成员一", List.of("MEMBER")),
            new Account("B-M2", "ORG-B", "E202", "乙成员二", List.of("MEMBER")),
            new Account("P-SYS", "PLATFORM", "A001", "系统管理员", List.of("SYS_ADMIN")),
            new Account("P-SEC", "PLATFORM", "A002", "安全管理员", List.of("SEC_ADMIN")));

    static final Map<String, List<String>> ROLE_PERMISSIONS = Map.of(
            "ORG_ADMIN", List.of("ntf.message:read", "ntf.delivery:read-stats", "ntf.grant:read-in", "ntf.grant:read-out",
                    "ntf.grant:assign", "ntf.grant:revoke"),
            "REVIEWER", List.of("ntf.message:read", "ntf.delivery:read-stats", "ntf.grant:read-in", "ntf.grant:read-out",
                    "ntf.grant:revoke"),
            "MEMBER", List.of("ntf.message:read", "ntf.grant:read-in"),
            "SYS_ADMIN", List.of("ntf.platform-message:read", "ntf.template:manage", "ntf.reconcile:read"),
            "SEC_ADMIN", List.of("ntf.platform-message:read"));

    static final ObjectMapper JSON = new ObjectMapper();

    final HttpServer server;
    final List<Call> bizCalls = new CopyOnWriteArrayList<>();
    final Map<String, List<Map<String, Object>>> openTasks = new java.util.concurrent.ConcurrentHashMap<>();

    StubServices(RSAKey key) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        String jwks = new JWKSet(key.toPublicJWK()).toString();
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            Map<String, String> q = query(ex.getRequestURI().getRawQuery());
            ex.getRequestBody().readAllBytes();
            try {
                if (path.equals("/.well-known/jwks.json")) {
                    send(ex, 200, "application/json", jwks.getBytes(StandardCharsets.UTF_8));
                } else if (path.equals("/internal/service-token")) {
                    ok(ex, Map.of("token", "svc-token", "expires_at", "2099-01-01T00:00:00Z"));
                } else if (path.equals("/internal/permission-snapshot")) {
                    if ("1".equals(q.get("since_version"))) {
                        ok(ex, null);
                        return;
                    }
                    Map<String, Object> rp = new LinkedHashMap<>();
                    for (String org : List.of("ORG-A", "ORG-B")) {
                        for (String r : List.of("ORG_ADMIN", "REVIEWER", "MEMBER")) {
                            rp.put(org + ":" + r, ROLE_PERMISSIONS.get(r));
                        }
                    }
                    rp.put("ROLE-SYS_ADMIN", ROLE_PERMISSIONS.get("SYS_ADMIN"));
                    rp.put("ROLE-SEC_ADMIN", ROLE_PERMISSIONS.get("SEC_ADMIN"));
                    ok(ex, Map.of("version", 1, "role_permissions", rp));
                } else if (path.matches("/internal/accounts/[^/]+/authz")) {
                    ok(ex, Map.of("authz_version", 1, "status", "ACTIVE"));
                } else if (path.equals("/internal/permissions/register")) {
                    ok(ex, Map.of("snapshot_version", 1));
                } else if (path.equals("/internal/orgs")) {
                    ok(ex, List.of(Map.of("id", "ORG-A", "type", "TENANT", "name", "甲"),
                            Map.of("id", "ORG-B", "type", "TENANT", "name", "乙")));
                } else if (path.equals("/internal/accounts")) {
                    List<Map<String, Object>> out = new ArrayList<>();
                    List<String> ids = q.containsKey("ids") ? Arrays.asList(q.get("ids").split(",")) : null;
                    for (Account a : ACCOUNTS) {
                        boolean match = ids != null ? ids.contains(a.id())
                                : a.orgId().equals(q.get("org_id")) && (q.get("role_code") == null || a.roles().contains(q.get("role_code")));
                        if (match) {
                            out.add(Map.of("id", a.id(), "org_id", a.orgId(), "employee_no", a.employeeNo(),
                                    "display_name", a.displayName()));
                        }
                    }
                    ok(ex, out);
                } else if (path.startsWith("/internal/reports/")) {
                    bizCalls.add(new Call(path + "?" + ex.getRequestURI().getRawQuery(), headers(ex)));
                    if (path.endsWith(".pdf")) {
                        send(ex, 200, "application/pdf", pdf());
                    } else {
                        ok(ex, Map.of("title", "联合研判报告", "body", "正文"));
                    }
                } else if (path.equals("/internal/approvals/open-tasks")) {
                    bizCalls.add(new Call(path + "?" + ex.getRequestURI().getRawQuery(), headers(ex)));
                    ok(ex, openTasks.getOrDefault(q.get("org_id"), List.of()));
                } else {
                    send(ex, 404, "application/json", "{\"code\":\"NOT_FOUND\"}".getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                send(ex, 500, "text/plain", e.toString().getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
    }

    String uri() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    static Map<String, String> headers(HttpExchange ex) {
        Map<String, String> h = new LinkedHashMap<>();
        ex.getRequestHeaders().forEach((k, v) -> h.put(k.toLowerCase(java.util.Locale.ROOT), v.get(0)));
        return h;
    }

    static byte[] pdf() throws IOException {
        try (PDDocument doc = new PDDocument()) {
            for (int i = 1; i <= 2; i++) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    cs.newLineAtOffset(50, 700);
                    cs.showText("Report page " + i);
                    cs.endText();
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    private static void ok(HttpExchange ex, Object data) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "OK");
        body.put("data", data);
        send(ex, 200, "application/json", JSON.writeValueAsBytes(body));
    }

    private static void send(HttpExchange ex, int status, String type, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(status, body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> m = new LinkedHashMap<>();
        if (raw != null) {
            for (String p : raw.split("&")) {
                int i = p.indexOf('=');
                if (i > 0) {
                    m.put(p.substring(0, i), URLDecoder.decode(p.substring(i + 1), StandardCharsets.UTF_8));
                }
            }
        }
        return m;
    }
}
