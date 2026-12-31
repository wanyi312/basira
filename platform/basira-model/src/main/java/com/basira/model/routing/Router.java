package com.basira.model.routing;

import com.basira.model.config.ModelProperties;
import com.basira.model.provider.CircuitBreakers;
import com.basira.model.provider.Provider;
import com.basira.model.provider.ProviderRepository;
import com.basira.sdk.context.Orgs;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 能力路由（《模型引擎服务详细设计》4.2）。返回按尝试顺序排列的候选提供方；为空表示当前没有可用的提供方。
 * <ol>
 *   <li>过滤：未停用；用途相符（4.5）；允许的最高密级不低于数据密级；熔断器未打开；外部提供方须满足外部处理规则；</li>
 *   <li>灰度：CANARY 提供方按 {@code hash(素材 ID) % 100 < rollout_percent} 选中；</li>
 *   <li>按优先级排序，同优先级按权重（以素材 ID 为种子，结果稳定）。</li>
 * </ol>
 * 外部处理规则：高于外部密级上限（默认 INTERNAL）的一律不发往外部；公开数据需系统管理员为该能力开启；
 * 组织数据需该组织的外部处理开关已批准，并且问答、起草这类汇总组织内多份资料的能力不发往外部。
 */
public class Router {

    /** 汇总组织内多份资料的能力：问答、报告起草（同步摘要在 SyncService 中另行限制）。 */
    public static final java.util.Set<String> AGGREGATING = java.util.Set.of("copilot", "draft", "factcheck", "brief");

    private final ProviderRepository providers;
    private final CircuitBreakers breakers;
    private final JdbcTemplate jdbc;
    private final ModelProperties props;

    public Router(ProviderRepository providers, CircuitBreakers breakers, JdbcTemplate jdbc, ModelProperties props) {
        this.providers = providers;
        this.breakers = breakers;
        this.jdbc = jdbc;
        this.props = props;
    }

    /** 能否把该组织、该密级的数据交给外部提供方处理。 */
    public boolean externalAllowed(String capability, String orgId, String classification) {
        if (!props.externalPermits(classification)) {
            return false;
        }
        if (Orgs.PUBLIC.equals(orgId)) {
            return providers.externalPublicAllowed(capability);
        }
        // 临时措施（评审 Z01）：派生的实体、关系、结论还没有密级，问答和起草汇总的资料无法可靠定密，
        // 组织数据上一律只用内部提供方，直到派生对象密级在服务端计算。
        if (AGGREGATING.contains(capability)) {
            return false;
        }
        Boolean approved = jdbc.queryForObject("SELECT me_org_external_approved(?)", Boolean.class, orgId);
        return Boolean.TRUE.equals(approved);
    }

    /** 同步调用：不含工作节点（WORKER 只处理异步作业步骤）。 */
    public List<Provider> candidates(RouteRequest r) {
        return candidates(r, false);
    }

    /** @param allowWorker 作业步骤可以交给外部工作节点（经 {@code me.work.<能力>} 主题领取） */
    public List<Provider> candidates(RouteRequest r, boolean allowWorker) {
        int level = props.rank(r.classification());
        Boolean external = null; // 按需计算一次
        int bucket = bucket(r.stickyKey(), "rollout");
        List<Provider> ok = new ArrayList<>();
        for (Provider p : providers.forCapability(r.capability())) {
            if (("WORKER".equals(p.kind()) && !allowWorker) || r.exclude().contains(p.id()) || !p.servesUsage(r.usage())) {
                continue;
            }
            if (props.rank(p.maxClassification()) < level || breakers.isOpen(p.id())) {
                continue;
            }
            if ("CANARY".equals(p.status()) && bucket >= p.rolloutPercent()) {
                continue;
            }
            if (p.external()) {
                if (external == null) {
                    external = externalAllowed(r.capability(), r.orgId(), r.classification());
                }
                if (!external) {
                    continue;
                }
            }
            ok.add(p);
        }
        return order(ok, r.stickyKey());
    }

    /** 每个优先级内按权重做稳定的加权排序（Efraimidis–Spirakis，随机数来自素材 ID 与提供方 ID 的哈希）。 */
    static List<Provider> order(List<Provider> ps, String stickyKey) {
        Map<Integer, List<Provider>> byPriority = new TreeMap<>();
        for (Provider p : ps) {
            byPriority.computeIfAbsent(p.priority(), k -> new ArrayList<>()).add(p);
        }
        List<Provider> out = new ArrayList<>();
        for (List<Provider> group : byPriority.values()) {
            group.sort(Comparator.comparingDouble((Provider p) -> {
                double u = (bucket(stickyKey, p.id()) + 0.5) / 100.0;
                return -Math.pow(u, 1.0 / p.weight());
            }).thenComparing(Provider::id));
            out.addAll(group);
        }
        return out;
    }

    static int bucket(String key, String salt) {
        CRC32 c = new CRC32();
        c.update(((key == null ? "" : key) + "|" + salt).getBytes(StandardCharsets.UTF_8));
        return (int) (c.getValue() % 100);
    }
}
