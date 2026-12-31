package com.basira.gateway;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Function;

/** 模拟下游服务和账号权限服务的公钥接口，记录收到的请求。 */
final class StubDownstream {

    record Received(String method, String path, Map<String, List<String>> headers, String body) {
        String header(String name) {
            return headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(name))
                    .findFirst().map(e -> e.getValue().get(0)).orElse(null);
        }
    }

    record Reply(int status, String json, Map<String, String> headers, long delayMillis) {
        static Reply ok(String json) {
            return new Reply(200, json, Map.of(), 0);
        }
    }

    final HttpServer server;
    final List<Received> received = new CopyOnWriteArrayList<>();
    final Map<String, Function<Received, Reply>> handlers = new ConcurrentHashMap<>();

    StubDownstream(RSAKey key) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        String jwks = new JWKSet(key.toPublicJWK()).toString();
        server.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String path = ex.getRequestURI().getRawPath();
            if (path.equals("/.well-known/jwks.json")) {
                send(ex, Reply.ok(jwks));
                return;
            }
            Received r = new Received(ex.getRequestMethod(), path, new LinkedHashMap<>(ex.getRequestHeaders()), body);
            received.add(r);
            Reply reply = handlers.getOrDefault(path, x -> Reply.ok("{\"code\":\"OK\",\"data\":{\"echo\":true}}")).apply(r);
            if (reply.delayMillis() > 0) {
                try {
                    Thread.sleep(reply.delayMillis());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            send(ex, reply);
        });
        server.start();
    }

    String uri() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    Received last() {
        return received.get(received.size() - 1);
    }

    void reset() {
        received.clear();
        handlers.clear();
    }

    private static void send(HttpExchange ex, Reply reply) throws IOException {
        byte[] b = reply.json().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.getResponseHeaders().set("Server", "stub/1.0");
        reply.headers().forEach((k, v) -> ex.getResponseHeaders().add(k, v));
        ex.sendResponseHeaders(reply.status(), b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }
}
