package com.basira.sdk.core.error;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * 一条可翻译的说明：消息键加参数。文本在 {@code META-INF/basira/messages_<语言>.properties} 中，
 * 参数用 {@code {0}}、{@code {1}} 引用。
 *
 * @param key  消息键，形如 {@code iam.password.min_length}
 * @param args 参数，按 {@link String#valueOf(Object)} 原样插入（数字始终使用西方数字）
 */
public record Msg(String key, List<Object> args) {

    public Msg {
        Objects.requireNonNull(key, "key");
        args = args == null ? List.of() : Collections.unmodifiableList(Arrays.asList(args.toArray()));
    }

    public static Msg of(String key, Object... args) {
        return new Msg(key, args == null ? List.of() : Arrays.asList(args));
    }
}
