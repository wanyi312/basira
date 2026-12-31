package com.basira.model.capability;

import java.util.List;
import java.util.Map;

/**
 * 一个步骤执行时可见的内容：作业信息、参数、同一作业中已完成步骤的输出（按能力编码索引；同一能力出现多次时取最后一个）。
 * {@code history}：已成功步骤用的提供方、模型、网络（只在写入步骤中提供，写进机器结果的处理记录）。
 */
public record StepContext(String jobId, String orgId, String assetId, String sourceType, String mimeType,
                          String language, Long durationMs, String classification, int ontologyVersion,
                          String pipelineCode, int pipelineVersion, Map<String, Object> params,
                          Map<String, Map<String, Object>> outputs, List<Map<String, Object>> history) {

    /** 不带步骤记录（评测、只执行单个能力时）。 */
    public StepContext(String jobId, String orgId, String assetId, String sourceType, String mimeType, String language,
                       Long durationMs, String classification, int ontologyVersion, String pipelineCode, int pipelineVersion,
                       Map<String, Object> params, Map<String, Map<String, Object>> outputs) {
        this(jobId, orgId, assetId, sourceType, mimeType, language, durationMs, classification, ontologyVersion, pipelineCode,
                pipelineVersion, params, outputs, List.of());
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> segments() {
        // 文字识别（OCR）补上扫描页后的结果优先于文本提取的结果
        for (String c : List.of("transcript.load", "asr", "ocr", "text.extract", "text.load")) {
            Map<String, Object> o = outputs.get(c);
            if (o != null && o.get("segments") instanceof List<?> l) {
                return (List<Map<String, Object>>) l;
            }
        }
        return List.of();
    }

    /** 素材语种：语种识别结果 → 转写识别的语种 → 素材元数据。 */
    public String detectedLanguage() {
        for (String c : List.of("lang.detect", "transcript.load", "asr")) {
            Map<String, Object> o = outputs.get(c);
            if (o != null && o.get("language") instanceof String s && !s.isBlank()) {
                return s;
            }
        }
        return Texts.normalizeLang(language);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> output(String capability) {
        return outputs.getOrDefault(capability, Map.of());
    }

    @SuppressWarnings("unchecked")
    public <T> List<T> list(String capability, String key) {
        Object v = output(capability).get(key);
        return v instanceof List<?> l ? (List<T>) l : List.of();
    }
}
