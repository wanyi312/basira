package com.basira.source.upload;

import java.net.URI;
import java.util.OptionalLong;

/** 读取音频时长。 */
public interface MediaProbe {

    /** @return 时长（毫秒）；读不出（文件损坏）时为空 */
    OptionalLong durationMs(URI url);
}
