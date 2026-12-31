package com.basira.iam.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/** 代管访问的状态机，见《账号权限服务与公共SDK详细设计》1.8。 */
public enum DelegationStatus {
    PENDING_SECURITY, PENDING_ORG, ACTIVE, REJECTED, CANCELLED, EXPIRED, REVOKED;

    private static final Map<DelegationStatus, Set<DelegationStatus>> NEXT = Map.of(
            PENDING_SECURITY, EnumSet.of(PENDING_ORG, REJECTED, CANCELLED),
            PENDING_ORG, EnumSet.of(ACTIVE, REJECTED, CANCELLED),
            ACTIVE, EnumSet.of(EXPIRED, REVOKED),
            REJECTED, EnumSet.noneOf(DelegationStatus.class),
            CANCELLED, EnumSet.noneOf(DelegationStatus.class),
            EXPIRED, EnumSet.noneOf(DelegationStatus.class),
            REVOKED, EnumSet.noneOf(DelegationStatus.class));

    public boolean canMoveTo(DelegationStatus next) {
        return NEXT.get(this).contains(next);
    }
}
