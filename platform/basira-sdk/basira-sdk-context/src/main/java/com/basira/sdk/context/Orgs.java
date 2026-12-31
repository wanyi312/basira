package com.basira.sdk.context;

/** 两个保留组织的 ID。 */
public final class Orgs {

    public static final String PLATFORM = "PLATFORM";
    public static final String PUBLIC = "PUBLIC";

    private Orgs() {
    }

    public static boolean isReserved(String orgId) {
        return PLATFORM.equals(orgId) || PUBLIC.equals(orgId);
    }
}
