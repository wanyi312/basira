package com.basira.model.provider;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** 调用模型提供方。实现：{@link OpenAiCompatibleClient}（大模型、向量、语音转写、图片文字识别）。 */
public interface ModelClient {

    record Chat(String text, long tokens) {
    }

    record Embeddings(List<float[]> vectors, long tokens) {
    }

    record Transcript(String language, double durationSeconds, List<Map<String, Object>> segments) {
    }

    /** @param jsonSchema 不为空时请求结构化输出（推理服务支持时由引导解码约束） */
    Chat chat(Provider p, String system, String user, Map<String, Object> jsonSchema, Duration timeout);

    /**
     * 流式对话：每收到一段文字调用一次 {@code onDelta}，返回完整结果。默认实现不流式，整段回调一次。
     */
    default Chat chatStream(Provider p, String system, String user, Duration timeout, java.util.function.Consumer<String> onDelta) {
        Chat c = chat(p, system, user, null, timeout);
        onDelta.accept(c.text());
        return c;
    }

    Embeddings embed(Provider p, List<String> texts, Duration timeout);

    Transcript transcribe(Provider p, byte[] audio, String fileName, String language, Duration timeout);

    /** 说话人分离的一段：说话人标签和起止时间。 */
    record Turn(String speaker, long startMs, long endMs) {
    }

    /** 一个说话人的声纹向量。 */
    record Voiceprint(String speaker, float[] vector, long durationMs) {
    }

    /** 图片文字识别的一个版面块：按阅读顺序排列的行，块的平均置信度（可能为空）。 */
    record OcrBlock(List<String> lines, Double confidence) {
    }

    /** 图片文字识别：一张图片（一页）的版面块，按阅读顺序。 */
    default List<OcrBlock> ocr(Provider p, byte[] image, String fileName, Duration timeout) {
        throw new UnsupportedOperationException("ocr");
    }

    /** 说话人分离：返回按时间排列的说话人分段。 */
    default List<Turn> diarize(Provider p, byte[] audio, String fileName, Duration timeout) {
        throw new UnsupportedOperationException("diarize");
    }

    /** 声纹提取：对每个说话人（由 turns 给出的时间范围）返回一个声纹向量。 */
    default List<Voiceprint> voiceprints(Provider p, byte[] audio, String fileName, List<Turn> turns, Duration timeout) {
        throw new UnsupportedOperationException("voiceprint");
    }
}
