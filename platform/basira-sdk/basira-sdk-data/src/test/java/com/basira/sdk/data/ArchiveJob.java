package com.basira.sdk.data;

import java.util.List;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

public class ArchiveJob {

    private final IntelItemMapper mapper;

    public ArchiveJob(IntelItemMapper mapper) {
        this.mapper = mapper;
    }

    @CrossOrgAccess(reason = "组织归档")
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<String> allOrgs() {
        return mapper.allIdsWithoutInterceptor();
    }
}
