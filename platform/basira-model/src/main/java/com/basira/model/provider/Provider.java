package com.basira.model.provider;

/**
 * 模型提供方（《模型引擎服务详细设计》4.1）。{@code usage}：ALL、PIPELINE（只用于批量处理）、INTERACTIVE（只用于页面调用）；
 * {@code rpmLimit}、{@code tpmLimit}：每分钟请求数、令牌数上限，为空表示不限（4.5）。
 * {@code extraParams}：附加请求参数，调用对话、向量接口时合并进请求体（16.8）；值为 null 的键表示去掉默认参数。为空表示没有。
 * {@code queryTemplate}、{@code documentTemplate}：向量模型的输入模板，{@code {text}} 为原文（16.11）。
 */
public record Provider(String id, String capability, String name, String kind, String apiStyle, String network,
                       String maxClassification, String endpoint, String credentialRef, String modelName,
                       String modelVersion, String modelFamily, int priority, int weight, int rolloutPercent,
                       int timeoutBaseMs, Float rtf, int concurrency, String status, int version, String usage,
                       Integer rpmLimit, Long tpmLimit, java.util.Map<String, Object> extraParams,
                       String queryTemplate, String documentTemplate) {

    /** 向量化输入的用途：查询（检索时的问题）或文档（被检索的内容）。 */
    public enum EmbedInput { QUERY, DOCUMENT }

    /** 按向量模型的输入模板改写文本（16.11）；没有配置模板时原样返回。 */
    public java.util.List<String> embedInputs(java.util.List<String> texts, EmbedInput kind) {
        String t = kind == EmbedInput.QUERY ? queryTemplate : documentTemplate;
        if (t == null || t.isEmpty()) {
            return texts;
        }
        return texts.stream().map(x -> t.replace("{text}", x)).toList();
    }

    public boolean external() {
        return "EXTERNAL".equals(network);
    }

    public boolean builtin() {
        return "LOCAL".equals(kind);
    }

    /**
     * 把附加请求参数合并进请求体：覆盖同名默认参数（如 temperature、response_format），值为 null 的键删除该参数。
     * 决定调用本身的键（model、messages、input、stream 等）在录入时已拒绝，这里再跳过一次。
     */
    public java.util.Map<String, Object> withExtras(java.util.Map<String, Object> body) {
        if (extraParams == null || extraParams.isEmpty()) {
            return body;
        }
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>(body);
        extraParams.forEach((k, v) -> {
            if (RESERVED_PARAMS.contains(k)) {
                return;
            }
            if (v == null) {
                out.remove(k);
            } else {
                out.put(k, v);
            }
        });
        return out;
    }

    /** 不能通过附加参数修改的键：由引擎决定，改了会让调用、计量或结果解析出错。 */
    public static final java.util.Set<String> RESERVED_PARAMS = java.util.Set.of("model", "messages", "input", "stream",
            "stream_options", "n", "file", "user");

    /** 是否可用于该用途（{@link Usage}）。 */
    public boolean servesUsage(Usage u) {
        return usage == null || "ALL".equals(usage) || u.name().equals(usage);
    }
}
