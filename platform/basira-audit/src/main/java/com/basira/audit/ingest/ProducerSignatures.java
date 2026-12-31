package com.basira.audit.ingest;

import com.basira.sdk.core.audit.AuditSignature;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 审计事件的发送方核对（评审 Z18 / R3-P14）。密钥目录中每个文件一个服务：文件名为服务名（如 basira-biz），
 * 内容为该服务的签名密钥（Secret {@code basira-audit-signing} 挂载而来）。
 * <ul>
 *   <li>{@code off}：不校验；</li>
 *   <li>{@code warn}：校验，不合格的照常入库并记日志（切换期，确认各服务都已带签名）；</li>
 *   <li>{@code enforce}：不合格的（无签名、签名错误、未登记的服务）存入 {@code au_malformed} 并告警，不进入哈希链。</li>
 * </ul>
 */
public class ProducerSignatures {

    public enum Mode { OFF, WARN, ENFORCE }

    private static final Logger log = LoggerFactory.getLogger(ProducerSignatures.class);

    private final Mode mode;
    private final Map<String, String> keys;
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    public ProducerSignatures(Mode mode, Map<String, String> keys) {
        this.mode = mode;
        this.keys = Map.copyOf(keys);
    }

    public static ProducerSignatures fromDirectory(String mode, String dir) {
        Mode m = Mode.valueOf(mode == null || mode.isBlank() ? "OFF" : mode.strip().toUpperCase());
        Map<String, String> keys = new TreeMap<>();
        if (dir != null && !dir.isBlank() && Files.isDirectory(Path.of(dir))) {
            try (Stream<Path> files = Files.list(Path.of(dir))) {
                files.filter(f -> !f.getFileName().toString().startsWith(".")).filter(Files::isRegularFile).forEach(f -> {
                    try {
                        String k = Files.readString(f, StandardCharsets.UTF_8).strip();
                        if (!k.isEmpty()) {
                            keys.put(f.getFileName().toString(), k);
                        }
                    } catch (IOException e) {
                        throw new IllegalStateException("Cannot read audit producer key " + f, e);
                    }
                });
            } catch (IOException e) {
                throw new IllegalStateException("Cannot list audit producer keys in " + dir, e);
            }
        }
        if (m == Mode.ENFORCE && keys.isEmpty()) {
            throw new IllegalStateException("audit.signature.mode=enforce but no producer keys in " + dir);
        }
        log.info("Audit producer signatures: mode={}, services={}", m, keys.keySet());
        return new ProducerSignatures(m, keys);
    }

    public Mode mode() {
        return mode;
    }

    /** @return null 表示接受；否则为拒收原因（只在 enforce 模式返回） */
    public String check(String service, byte[] raw) {
        if (mode == Mode.OFF) {
            return null;
        }
        String key = keys.get(service);
        String problem;
        if (key == null) {
            problem = "signature: unknown service " + service;
        } else {
            AuditSignature.Check c = AuditSignature.verify(new String(raw, StandardCharsets.UTF_8), key);
            problem = c == AuditSignature.Check.VALID ? null : "signature: " + c.name().toLowerCase() + " for " + service;
        }
        if (problem == null) {
            return null;
        }
        if (mode == Mode.ENFORCE) {
            return problem;
        }
        if (warned.size() < 1000 && warned.add(problem)) {
            log.warn("Audit event accepted without a valid producer signature ({}); enforce mode would reject it", problem);
        }
        return null;
    }
}
