package com.basira.iam.config;

import com.basira.iam.domain.PasswordPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 读取 iam_security_policy。策略修改不频繁，这里每次读库，保证修改立即生效。 */
@Component
public class SecurityPolicyStore {

    public record Lockout(int maxFailures, Duration lockDuration) {
    }

    public record SessionPolicy(Duration idle, Duration absolute, int adminMaxSessions, int userMaxSessions) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public SecurityPolicyStore(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    private JsonNode get(String key) {
        try {
            return json.readTree(jdbc.queryForObject("SELECT value::text FROM iam_security_policy WHERE key = ?",
                    String.class, key));
        } catch (Exception e) {
            throw new IllegalStateException("Security policy missing: " + key, e);
        }
    }

    public PasswordPolicy password() {
        JsonNode n = get("password");
        return new PasswordPolicy(n.path("min_length").asInt(10), n.path("min_classes").asInt(3),
                n.path("max_age_days").asInt(90), n.path("history").asInt(5));
    }

    public Lockout lockout() {
        JsonNode n = get("lockout");
        return new Lockout(n.path("max_failures").asInt(5), Duration.ofMinutes(n.path("lock_minutes").asInt(15)));
    }

    public SessionPolicy session() {
        JsonNode n = get("session");
        return new SessionPolicy(Duration.ofMinutes(n.path("idle_minutes").asInt(30)),
                Duration.ofHours(n.path("absolute_hours").asInt(8)), n.path("admin_max_sessions").asInt(1),
                n.path("user_max_sessions").asInt(3));
    }
}
