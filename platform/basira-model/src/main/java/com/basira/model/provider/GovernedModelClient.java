package com.basira.model.provider;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

/**
 * 在每次调用提供方前后执行限流处理（{@link ProviderLimiter}）：每分钟上限、429 冷却与有效并发调整、令牌计数。
 * 所有调用模型的路径（作业步骤、同步调用、问答、声纹、评测）都经过这里。
 */
public class GovernedModelClient implements ModelClient {

    private final ModelClient delegate;
    private final ProviderLimiter limiter;

    public GovernedModelClient(ModelClient delegate, ProviderLimiter limiter) {
        this.delegate = delegate;
        this.limiter = limiter;
    }

    private <T> T call(Provider p, Supplier<T> body, ToLongFunction<T> tokens) {
        limiter.pace(p);
        try {
            T r = body.get();
            limiter.succeeded(p, tokens.applyAsLong(r));
            return r;
        } catch (ModelCallException e) {
            if (e.rateLimited() && !"per-minute limit reached".equals(e.getMessage())) {
                limiter.throttled(p, e.retryAfter());
            }
            throw e;
        }
    }

    @Override
    public Chat chat(Provider p, String system, String user, Map<String, Object> jsonSchema, Duration timeout) {
        return call(p, () -> delegate.chat(p, system, user, jsonSchema, timeout), Chat::tokens);
    }

    @Override
    public Chat chatStream(Provider p, String system, String user, Duration timeout, Consumer<String> onDelta) {
        return call(p, () -> delegate.chatStream(p, system, user, timeout, onDelta), Chat::tokens);
    }

    @Override
    public Embeddings embed(Provider p, List<String> texts, Duration timeout) {
        return call(p, () -> delegate.embed(p, texts, timeout), Embeddings::tokens);
    }

    @Override
    public Transcript transcribe(Provider p, byte[] audio, String fileName, String language, Duration timeout) {
        return call(p, () -> delegate.transcribe(p, audio, fileName, language, timeout), t -> 0);
    }

    @Override
    public List<OcrBlock> ocr(Provider p, byte[] image, String fileName, Duration timeout) {
        return call(p, () -> delegate.ocr(p, image, fileName, timeout), t -> 0);
    }

    @Override
    public List<Turn> diarize(Provider p, byte[] audio, String fileName, Duration timeout) {
        return call(p, () -> delegate.diarize(p, audio, fileName, timeout), t -> 0);
    }

    @Override
    public List<Voiceprint> voiceprints(Provider p, byte[] audio, String fileName, List<Turn> turns, Duration timeout) {
        return call(p, () -> delegate.voiceprints(p, audio, fileName, turns, timeout), t -> 0);
    }
}
