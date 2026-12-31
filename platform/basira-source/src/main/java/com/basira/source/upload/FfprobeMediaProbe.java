package com.basira.source.upload;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;

/** 用 ffprobe 读取时长（直接读预签名地址，只取文件头和必要的片段）。镜像中需要安装 ffprobe。 */
public class FfprobeMediaProbe implements MediaProbe {

    private final String ffprobe;

    public FfprobeMediaProbe(String ffprobe) {
        this.ffprobe = ffprobe;
    }

    @Override
    public OptionalLong durationMs(URI url) {
        try {
            Process p = new ProcessBuilder(List.of(ffprobe, "-v", "error", "-show_entries", "format=duration",
                    "-of", "default=noprint_wrappers=1:nokey=1", url.toString())).redirectErrorStream(false).start();
            byte[] out = p.getInputStream().readAllBytes();
            if (!p.waitFor(120, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IllegalStateException("ffprobe timed out");
            }
            if (p.exitValue() != 0) {
                return OptionalLong.empty();
            }
            String s = new String(out, StandardCharsets.US_ASCII).trim();
            double sec = Double.parseDouble(s);
            return sec > 0 ? OptionalLong.of(Math.round(sec * 1000)) : OptionalLong.empty();
        } catch (NumberFormatException e) {
            return OptionalLong.empty();
        } catch (IOException e) {
            throw new IllegalStateException("ffprobe is not available", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
