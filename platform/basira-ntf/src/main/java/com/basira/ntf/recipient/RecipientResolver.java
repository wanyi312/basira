package com.basira.ntf.recipient;

import com.basira.sdk.iamclient.IamClient;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** 把收件规则解析为账号。收件人所在组织必须等于 {@link Audience#orgId()}（《通知交付服务详细设计》第 2 章）。 */
@Component
public class RecipientResolver {

    private static final Logger log = LoggerFactory.getLogger(RecipientResolver.class);

    private final Directory directory;

    public RecipientResolver(Directory directory) {
        this.directory = directory;
    }

    /** @return 账号 ID → 账号，按规则顺序去重 */
    public Map<String, IamClient.AccountInfo> resolve(Audience audience) {
        Map<String, IamClient.AccountInfo> out = new LinkedHashMap<>();
        List<String> ids = new ArrayList<>();
        for (RecipientRule r : audience.rules()) {
            switch (r.kind()) {
                case "ACCOUNT" -> ids.add(r.accountId());
                case "ROLE", "ORG" -> {
                    if (!audience.orgId().equals(r.orgId())) {
                        log.warn("Dropped recipient rule for org {} in audience of org {}", r.orgId(), audience.orgId());
                        continue;
                    }
                    directory.inRole(r.orgId(), "ROLE".equals(r.kind()) ? r.roleCode() : null)
                            .forEach(a -> out.putIfAbsent(a.id(), a));
                }
                default -> log.warn("Unknown recipient kind {}", r.kind());
            }
        }
        for (IamClient.AccountInfo a : directory.byIds(ids.stream().distinct().toList())) {
            if (audience.orgId().equals(a.orgId())) {
                out.putIfAbsent(a.id(), a);
            } else {
                log.warn("Dropped recipient {} of org {} from audience of org {}", a.id(), a.orgId(), audience.orgId());
            }
        }
        audience.exclude().forEach(out::remove);
        return out;
    }
}
