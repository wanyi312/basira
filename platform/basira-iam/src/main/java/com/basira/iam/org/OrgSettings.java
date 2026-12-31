package com.basira.iam.org;

import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.SdkErrors;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 组织设置：键和类型固定，未设置的键取默认值。
 * <ul>
 *   <li>{@code workbench_watermark}（布尔，默认 false）：工作台页面加“姓名 · 工号 · 时间”水印（待确认问题第 31 项）。</li>
 * </ul>
 */
public final class OrgSettings {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, Object> DEFAULTS = Map.of("workbench_watermark", false);

    private OrgSettings() {
    }

    /** 数据库中的 JSON → 完整设置（带默认值）。 */
    public static Map<String, Object> parse(String stored) {
        Map<String, Object> out = new LinkedHashMap<>(DEFAULTS);
        if (stored != null && !stored.isBlank()) {
            try {
                Map<String, Object> m = JSON.readValue(stored, new TypeReference<Map<String, Object>>() { });
                m.forEach((k, v) -> {
                    if (DEFAULTS.containsKey(k)) {
                        out.put(k, v);
                    }
                });
            } catch (Exception e) {
                // 保持默认值
            }
        }
        return out;
    }

    /** 校验修改：只接受已知的键和正确的类型；返回合并后的完整设置。 */
    public static Map<String, Object> merge(Map<String, Object> current, Map<String, Object> changes) {
        if (changes == null || changes.isEmpty()) {
            throw new BasiraException(SdkErrors.VALIDATION);
        }
        Map<String, Object> out = new LinkedHashMap<>(current);
        for (var e : changes.entrySet()) {
            Object def = DEFAULTS.get(e.getKey());
            if (def == null || e.getValue() == null || !def.getClass().isInstance(e.getValue())) {
                throw new BasiraException(SdkErrors.VALIDATION, Map.of("field", e.getKey()));
            }
            out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    public static String toJson(Map<String, Object> settings) {
        try {
            return JSON.writeValueAsString(settings);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
