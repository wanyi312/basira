package com.basira.gateway.audit;

import com.basira.gateway.filter.Exchanges;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.security.TokenClaims;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.server.ServerWebExchange;

/**
 * 网关拒绝、下游看不到的安全事件（《API网关详细设计》第 7 章）。结构与 SDK 的审计事件一致，
 * 网关没有数据库，不走 outbox：直接发送，失败时写本地日志（告警规则按此日志配置）。
 */
public class GatewayAudit {

    public static final String TOPIC = "audit.events";
    private static final Logger log = LoggerFactory.getLogger(GatewayAudit.class);

    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final Clock clock;
    private final String instance;
    private final AtomicLong seq = new AtomicLong();
    /** 发送函数：参数为 (key, JSON)。 */
    private final Sender sender;

    @FunctionalInterface
    public interface Sender {
        void send(String key, String payload, Consumer<Throwable> onFailure);
    }

    /** 网关的审计签名密钥（环境变量 AUDIT_SIGNING_KEY，评审 Z18）；为空时不签名。 */
    private String signingKey;

    public GatewayAudit signingKey(String key) {
        this.signingKey = key;
        return this;
    }

    public GatewayAudit(Clock clock, String instance, Sender sender) {
        this.clock = clock;
        this.instance = instance;
        this.sender = sender;
    }

    public void adminIpDenied(ServerWebExchange e) {
        emit(e, "gateway.admin.ip-denied", Map.of("path", e.getRequest().getPath().value()));
    }

    public void serviceTokenRejected(ServerWebExchange e) {
        emit(e, "gateway.service-token.rejected", Map.of("path", e.getRequest().getPath().value()));
    }

    public void tokenProbing(ServerWebExchange e, int failures) {
        emit(e, "gateway.token.probing", Map.of("failures_per_minute", failures));
    }

    private void emit(ServerWebExchange e, String action, Map<String, Object> detail) {
        TokenClaims c = Exchanges.claims(e);
        Map<String, Object> actor = new LinkedHashMap<>();
        // 未登录的请求：类型 ANON、账号 anonymous（审计记录的 actor_type 最长 8 个字符、actor.id 必填；
        // 原来的 ANONYMOUS 超长，网关的安全事件自 2026-12-23 起全部被审计服务当作不合格事件拒收，2026-12-27 发现）
        actor.put("type", c == null ? "ANON" : c.isService() ? "SERVICE" : "USER");
        if (c == null) {
            actor.put("id", "anonymous");
        } else {
            actor.put("id", c.subject());
            actor.put("org_id", c.orgId());
            actor.put("roles", List.copyOf(c.roles()));
        }
        actor.put("ip", Exchanges.clientIp(e));
        String ua = e.getRequest().getHeaders().getFirst("User-Agent");
        if (ua != null) {
            actor.put("user_agent", ua);
        }
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("audit_id", Ids.next("AUD"));
        ev.put("occurred_at", clock.instant().toString());
        ev.put("service", "basira-gateway");
        ev.put("producer_instance", instance);
        ev.put("producer_seq", seq.incrementAndGet());
        ev.put("trace_id", Exchanges.traceId(e));  // 可能为空，序列化时保留 null
        ev.put("actor", actor);
        ev.put("org_id", c != null && c.orgId() != null ? c.orgId() : "PLATFORM");
        ev.put("action", action);
        String traceId = Exchanges.traceId(e) == null ? "-" : Exchanges.traceId(e);
        ev.put("object", Map.of("type", "REQUEST", "id", traceId));
        ev.put("outcome", "DENIED");
        ev.put("changes", Map.of("detail", List.of(detail)));
        ev.put("level", "SECURITY");
        String payload;
        try {
            payload = com.basira.sdk.core.audit.AuditSignature.sign(json.writeValueAsString(ev), signingKey);
        } catch (Exception ex) {
            log.error("AUDIT_SEND_FAILED cannot serialize {}", action, ex);
            return;
        }
        try {
            sender.send(Exchanges.clientIp(e), payload,
                    ex -> log.error("AUDIT_SEND_FAILED {}", payload, ex));
        } catch (RuntimeException ex) {
            log.error("AUDIT_SEND_FAILED {}", payload, ex);
        }
    }
}
