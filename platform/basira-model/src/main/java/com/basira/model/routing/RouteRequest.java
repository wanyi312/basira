package com.basira.model.routing;

import com.basira.model.provider.Usage;
import java.util.Set;

/**
 * 一次路由的输入。{@code stickyKey} 用于灰度与同优先级分流（素材 ID：同一素材的多次处理落在同一个模型上）；
 * {@code usage} 决定能用哪些提供方（4.5：提供方可以只用于批量处理或只用于页面调用）。
 */
public record RouteRequest(String capability, String orgId, String classification, String stickyKey, Set<String> exclude,
                           Usage usage) {

    public RouteRequest {
        exclude = exclude == null ? Set.of() : Set.copyOf(exclude);
        usage = usage == null ? Usage.INTERACTIVE : usage;
    }

    /** 页面上的同步调用。 */
    public RouteRequest(String capability, String orgId, String classification, String stickyKey, Set<String> exclude) {
        this(capability, orgId, classification, stickyKey, exclude, Usage.INTERACTIVE);
    }
}
