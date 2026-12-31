package com.basira.source.upload;

import java.io.IOException;
import java.io.InputStream;

/** 病毒扫描。扫描器不可用时抛出 {@link IOException}，上传保持“校验中”，稍后重试（不放行）。 */
public interface VirusScanner {

    /** @return 发现的病毒名；没有发现时为 null */
    String scan(InputStream content) throws IOException;
}
