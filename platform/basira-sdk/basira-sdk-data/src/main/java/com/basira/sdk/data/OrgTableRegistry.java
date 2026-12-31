package com.basira.sdk.data;

import com.baomidou.mybatisplus.core.metadata.TableInfo;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 记录哪些表按组织隔离。来源：MyBatis-Plus 已加载的实体上的 {@link OrgScoped}，以及显式注册的表（没有实体的表）。
 * 实体是 MyBatis 懒加载的，所以每次查询时会补充扫描一次新加载的实体。
 */
public class OrgTableRegistry {

    public static final String ORG_COLUMN = "org_id";

    private final Map<String, Boolean> tables = new ConcurrentHashMap<>();
    private volatile int scannedTableInfos = -1;

    public void register(String table, boolean publicReadable) {
        tables.put(normalize(table), publicReadable);
    }

    /** @return 是否对所有组织公开读；表不受组织隔离时为空 */
    public Optional<Boolean> policyOf(String table) {
        refreshFromEntities();
        return Optional.ofNullable(tables.get(normalize(table)));
    }

    public boolean isOrgScoped(String table) {
        return policyOf(table).isPresent();
    }

    private void refreshFromEntities() {
        var infos = TableInfoHelper.getTableInfos();
        if (infos.size() == scannedTableInfos) {
            return;
        }
        for (TableInfo info : infos) {
            OrgScoped ann = info.getEntityType().getAnnotation(OrgScoped.class);
            if (ann != null) {
                tables.put(normalize(info.getTableName()), ann.publicReadable());
            }
        }
        scannedTableInfos = infos.size();
    }

    static String normalize(String table) {
        String t = table.replace("\"", "").replace("`", "");
        int dot = t.lastIndexOf('.');
        return (dot >= 0 ? t.substring(dot + 1) : t).toLowerCase(Locale.ROOT);
    }
}
