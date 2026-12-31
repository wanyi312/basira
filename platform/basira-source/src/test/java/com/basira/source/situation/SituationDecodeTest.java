package com.basira.source.situation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;

class SituationDecodeTest {

    private static byte[] gzip(byte[] raw) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream z = new GZIPOutputStream(out)) {
            z.write(raw);
        }
        return out.toByteArray();
    }

    @Test
    void gzipBodiesAreDecodedByHeaderOrMagic() throws Exception {
        byte[] raw = {10, 20, 30};
        assertThat(SituationService.decoded(gzip(raw), "gzip")).containsExactly(raw);
        // 上游没给 Content-Encoding 但内容是 gzip
        assertThat(SituationService.decoded(gzip(raw), "")).containsExactly(raw);
        // PNG 瓦片原样返回
        byte[] png = {(byte) 0x89, 'P', 'N', 'G'};
        assertThat(SituationService.decoded(png, "")).isSameAs(png);
    }

    @Test
    void decodedSizeIsCapped() throws Exception {
        byte[] bomb = gzip(new byte[5 * 1024 * 1024]);
        assertThatThrownBy(() -> SituationService.decoded(bomb, "gzip")).hasMessageContaining("too large");
    }

    @org.junit.jupiter.api.Test
    void fillsTileCoordinatesAndEncodedKey() {
        String t = "https://basemaps.cartocdn.com/dark_all/{z}/{x}/{y}.png?key={key}";
        org.assertj.core.api.Assertions.assertThat(SituationService.tileUrl(t, 4, 11, 6, "ab+c/d"))
                .isEqualTo("https://basemaps.cartocdn.com/dark_all/4/11/6.png?key=ab%2Bc%2Fd");
        org.assertj.core.api.Assertions.assertThat(SituationService.tileUrl("https://x/{z}/{y}/{x}", 2, 1, 3, ""))
                .isEqualTo("https://x/2/3/1");
    }
}
