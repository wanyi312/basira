package com.basira.ntf.web;

import com.basira.ntf.domain.Category;
import com.basira.ntf.domain.Level;
import com.basira.ntf.message.MessageService;
import com.basira.ntf.message.Notification;
import com.basira.ntf.recipient.Audience;
import com.basira.ntf.recipient.RecipientRule;
import com.basira.ntf.support.OrgScope;
import com.basira.sdk.context.Orgs;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * 运维告警（评审 Z58，阶段 0 第 0-3 项）：Alertmanager 的 webhook，把告警写成平台消息发给系统管理员（管理台消息中心）。
 * 只在集群内调用（网关不转发 /internal），用共享令牌（{@code ntf.ops-alert-token}，环境变量 NTF_OPS_ALERT_TOKEN）校验；
 * 未配置令牌时接口关闭。同一次告警（指纹 + 开始时间）只发一条，恢复时再发一条。
 */
@RestController
public class OpsAlertController {

    private final MessageService messages;
    private final OrgScope orgScope;
    private final JdbcTemplate jdbc;
    private final byte[] token;

    public OpsAlertController(MessageService messages, OrgScope orgScope, JdbcTemplate jdbc,
                              @Value("${ntf.ops-alert-token:}") String token) {
        this.messages = messages;
        this.orgScope = orgScope;
        this.jdbc = jdbc;
        this.token = token.getBytes(StandardCharsets.UTF_8);
    }

    @PostMapping("/internal/ops-alerts")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> receive(@RequestHeader(value = "Authorization", required = false) String auth,
                                                       @RequestBody Map<String, Object> body) {
        if (token.length == 0) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        byte[] given = (auth == null ? "" : auth.replaceFirst("^Bearer ", "")).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(token, given)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        int sent = 0;
        for (Object o : (List<Object>) body.getOrDefault("alerts", List.of())) {
            if (o instanceof Map<?, ?> a && notify((Map<String, Object>) a)) {
                sent++;
            }
        }
        return ResponseEntity.ok(Map.of("sent", sent));
    }

    @SuppressWarnings("unchecked")
    private boolean notify(Map<String, Object> a) {
        Map<String, Object> labels = (Map<String, Object>) a.getOrDefault("labels", Map.of());
        Map<String, Object> ann = (Map<String, Object>) a.getOrDefault("annotations", Map.of());
        boolean resolved = "resolved".equals(a.get("status"));
        String fp = String.valueOf(a.getOrDefault("fingerprint", labels.getOrDefault("alertname", "unknown")));
        long start = parse(a.get("startsAt"));
        String source = (resolved ? "OPS-R-" : "OPS-") + fp.replaceAll("[^A-Za-z0-9]", "") + "-" + start;
        String sourceEvent = source.length() > 40 ? source.substring(0, 40) : source;
        String summary = String.valueOf(ann.getOrDefault("summary", labels.getOrDefault("alertname", "")));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("title", (resolved ? "[已恢复] " : "") + summary);
        params.put("alertname", String.valueOf(labels.getOrDefault("alertname", "")));
        Level level = resolved ? Level.NORMAL : "critical".equals(labels.get("severity")) ? Level.CRITICAL : Level.IMPORTANT;
        return orgScope.call(Orgs.PLATFORM, () -> {
            Integer seen = jdbc.queryForObject("SELECT count(*) FROM ntf_message WHERE source_event = ?", Integer.class, sourceEvent);
            if (seen != null && seen > 0) {
                return false;
            }
            messages.send(new Notification(Category.OPS_ALERT, level, params, null, sourceEvent),
                    Audience.of(Orgs.PLATFORM, List.of(RecipientRule.role(Orgs.PLATFORM, "SYS_ADMIN"))));
            return true;
        });
    }

    private static long parse(Object ts) {
        try {
            return ts == null ? 0 : Instant.parse(ts.toString()).getEpochSecond();
        } catch (RuntimeException e) {
            return 0;
        }
    }
}
