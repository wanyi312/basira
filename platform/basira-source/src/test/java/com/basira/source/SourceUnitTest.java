package com.basira.source;

import static org.assertj.core.api.Assertions.assertThat;

import com.basira.source.adapter.Normalized.TrackPoint;
import com.basira.source.collect.EgressHttpClient;
import com.basira.source.collect.HealthEvaluator;
import com.basira.source.collect.SourceRecord;
import com.basira.source.text.Fingerprints;
import com.basira.source.text.TextCleaner;
import com.basira.source.track.MemoryTrackSink;
import com.basira.source.track.TrackPipeline;
import com.basira.source.upload.ClamdScanner;
import com.basira.source.upload.FileTypes;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.ByteArrayOutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class SourceUnitTest {

    static final String TEXT = "The ministry said on Tuesday that the new port facility would open next spring, "
            + "after delays caused by flooding and a dispute with the main contractor over the cost of the breakwater.";

    @Test
    void simhashSeparatesRewritesFromDifferentArticles() {
        long a = Fingerprints.simhash(TEXT);
        long rewrite = Fingerprints.simhash(TEXT.replace("Tuesday", "Wednesday"));
        long other = Fingerprints.simhash("Heavy rain is expected across the northern provinces this weekend, forecasters warned.");
        assertThat(Fingerprints.hamming(a, rewrite)).isLessThanOrEqualTo(3);
        assertThat(Fingerprints.hamming(a, other)).isGreaterThan(10);
        // 汉明距离不超过 3 时至少有一段完全相同
        boolean bandMatch = false;
        for (int i = 0; i < 4; i++) {
            bandMatch |= Fingerprints.band(a, i) == Fingerprints.band(rewrite, i);
        }
        assertThat(bandMatch).isTrue();
        assertThat(Fingerprints.contentHash("Title ", "Body  text")).isEqualTo(Fingerprints.contentHash("title", "body text"));
    }

    @Test
    void textCleanerStripsMarkupAndInvisibleCharacters() {
        assertThat(TextCleaner.htmlToText("<p>one</p><script>evil()</script><p>two &amp; three</p>")).isEqualTo("one\ntwo & three");
        assertThat(TextCleaner.clean("a​b‮c\u0000d  e")).isEqualTo("abcd e");
        assertThat(TextCleaner.clean("é")).isEqualTo("é"); // NFC
    }

    @Test
    void fileTypesAreDetectedFromContent() {
        assertThat(FileTypes.detect("RIFF\0\0\0\0WAVEfmt ".getBytes(StandardCharsets.ISO_8859_1))).contains(FileTypes.WAV);
        assertThat(FileTypes.detect(new byte[] {(byte) 0xFF, (byte) 0xFB, (byte) 0x90, 0})).contains(FileTypes.MP3);
        assertThat(FileTypes.detect("\0\0\0 ftypM4A \0\0\0\0".getBytes(StandardCharsets.ISO_8859_1))).contains(FileTypes.M4A);
        assertThat(FileTypes.detect("%PDF-1.7".getBytes(StandardCharsets.US_ASCII))).contains(FileTypes.PDF);
        assertThat(FileTypes.detect(new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A})).contains(FileTypes.PNG);
        assertThat(FileTypes.detect("PK\u0003\u0004....[Content_Types].xml....word/document.xml".getBytes(StandardCharsets.ISO_8859_1)))
                .contains(FileTypes.DOCX);
        assertThat(FileTypes.detect("PK\u0003\u0004....xl/workbook.xml".getBytes(StandardCharsets.ISO_8859_1))).isEmpty();
        assertThat(FileTypes.detect("مرحبا، هذا نص".getBytes(StandardCharsets.UTF_8))).contains(FileTypes.TXT);
        assertThat(FileTypes.detect("MZ\u0090\0\u0003\0".getBytes(StandardCharsets.ISO_8859_1))).isEmpty(); // Windows 可执行文件
        assertThat(FileTypes.byExtension("exe")).isEmpty();
    }

    @Test
    void trackPipelineRejectsBadPoints() {
        Instant now = Instant.parse("2026-12-15T08:00:00Z");
        MemoryTrackSink sink = new MemoryTrackSink();
        TrackPipeline p = new TrackPipeline(sink, Clock.fixed(now, ZoneOffset.UTC), 3);
        assertThat(p.accept(pt("V1", "VESSEL", now.minusSeconds(60), 25.0, 55.0))).isEqualTo(TrackPipeline.Verdict.ACCEPTED);
        // 船舶一分钟移动约 6 海里（360 节）：超过 60 节上限
        assertThat(p.accept(pt("V1", "VESSEL", now, 25.1, 55.0))).isEqualTo(TrackPipeline.Verdict.REJECTED);
        assertThat(p.accept(pt("V1", "VESSEL", now, 25.0005, 55.0))).isEqualTo(TrackPipeline.Verdict.ACCEPTED);
        assertThat(p.accept(pt("X", "AIR", now, 91, 0))).isEqualTo(TrackPipeline.Verdict.REJECTED);
        assertThat(p.accept(pt("X", "AIR", now, 0, 0))).isEqualTo(TrackPipeline.Verdict.REJECTED);
        assertThat(p.accept(pt("X", "AIR", now.plusSeconds(600), 10, 10))).isEqualTo(TrackPipeline.Verdict.REJECTED);
        assertThat(sink.batches).isEmpty();
        // 累计 3 个点立即发出
        p.accept(pt("A1", "AIR", now, 10, 10));
        assertThat(sink.batches).hasSize(2);
        assertThat(sink.batches.stream().filter(b -> b.trackKey().equals("V1")).findFirst().orElseThrow().points()).hasSize(2);
    }

    static TrackPoint pt(String key, String kind, Instant ts, double lat, double lng) {
        return new TrackPoint(key, kind, ts, lat, lng, null, null, null, null, null, null, "test", "SRC-T");
    }

    @Test
    void egressDomainsMatchExactlyOrAsSubdomain() {
        List<String> d = List.of("example.com", "api.adsb.lol");
        assertThat(EgressHttpClient.allowed("example.com", d)).isTrue();
        assertThat(EgressHttpClient.allowed("news.example.com", d)).isTrue();
        assertThat(EgressHttpClient.allowed("evilexample.com", d)).isFalse();
        assertThat(EgressHttpClient.allowed("example.com.evil.io", d)).isFalse();
        assertThat(EgressHttpClient.allowed("adsb.lol", d)).isFalse();
        assertThat(EgressHttpClient.allowed(null, d)).isFalse();
    }

    @Test
    void healthRules() {
        Instant now = Instant.parse("2026-12-15T08:00:00Z");
        SourceRecord online = source("news", "ONLINE", true);
        assertThat(HealthEvaluator.evaluate(online, 0, List.of("SUCCESS"), now.minusSeconds(60), now, 3, 0.3)).isEqualTo("ONLINE");
        assertThat(HealthEvaluator.evaluate(online, 1, List.of("FAILED", "SUCCESS"), null, now, 3, 0.3)).isEqualTo("ONLINE");
        assertThat(HealthEvaluator.evaluate(online, 3, List.of("FAILED"), null, now, 3, 0.3)).isEqualTo("OFFLINE");
        assertThat(HealthEvaluator.evaluate(online, 0, List.of("SUCCESS", "FAILED", "FAILED", "SUCCESS", "FAILED", "SUCCESS"),
                null, now, 3, 0.3)).isEqualTo("DEGRADED");
        assertThat(HealthEvaluator.evaluate(online, 0, List.of("SUCCESS"), now.minusSeconds(3 * 3600), now, 3, 0.3)).isEqualTo("DELAYED");
        assertThat(HealthEvaluator.evaluate(source("adsb", "ONLINE", true), 0, List.of("SUCCESS"), now.minusSeconds(180), now, 3, 0.3))
                .isEqualTo("DELAYED");
        assertThat(HealthEvaluator.evaluate(source("news", "OFFLINE", false), 5, List.of(), null, now, 3, 0.3)).isEqualTo("MAINTENANCE");
    }

    static SourceRecord source(String type, String status, boolean enabled) {
        return new SourceRecord("S", type, type, "S", "POLL", new ObjectMapper().createObjectNode(), null, List.of("x.io"), 60,
                null, null, 'B', status, new ObjectMapper().createObjectNode(), null, enabled, Instant.EPOCH, 0, null, null, 1);
    }

    @Test
    void clamdInstreamProtocol() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            Thread t = Thread.ofVirtual().start(() -> {
                for (int i = 0; i < 2; i++) {
                    try (Socket s = server.accept()) {
                        DataInputStream in = new DataInputStream(s.getInputStream());
                        byte[] cmd = new byte[10];
                        in.readFully(cmd);
                        ByteArrayOutputStream data = new ByteArrayOutputStream();
                        int n;
                        while ((n = in.readInt()) > 0) {
                            byte[] chunk = new byte[n];
                            in.readFully(chunk);
                            data.write(chunk);
                        }
                        boolean ok = new String(cmd, StandardCharsets.US_ASCII).equals("zINSTREAM\0");
                        String reply = ok && data.toString(StandardCharsets.US_ASCII).contains("EICAR")
                                ? "stream: Eicar-Signature FOUND\0" : "stream: OK\0";
                        s.getOutputStream().write(reply.getBytes(StandardCharsets.US_ASCII));
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }
            });
            ClamdScanner c = new ClamdScanner("127.0.0.1", server.getLocalPort());
            byte[] big = new byte[200_000]; // 多个数据块
            assertThat(c.scan(new ByteArrayInputStream(big))).isNull();
            assertThat(c.scan(new ByteArrayInputStream("xxEICARxx".getBytes(StandardCharsets.US_ASCII)))).isEqualTo("Eicar-Signature");
            t.join(5000);
        }
        // 未配置时不放行
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ClamdScanner("", 3310).scan(new ByteArrayInputStream(new byte[1])))
                .isInstanceOf(java.io.IOException.class);
    }

    @org.junit.jupiter.api.Test
    void gpsjamHeaderVariantsAreAcceptedAndUnknownOnesRejected() {
        java.time.LocalDate day = java.time.LocalDate.parse("2026-12-15");
        for (String head : new String[] {"hex,count_good_aircraft,count_bad_aircraft", "hex_id,good,bad", "good,bad,hex"}) {
            String csv = head.startsWith("good") ? head + "\n80,20,841f91dffffffff\n" : head + "\n841f91dffffffff,80,20\n";
            var o = com.basira.source.adapter.gnss.GpsJamAdapter.parse(day, csv);
            assertThat(o.get("rows").get(0).toString()).isEqualTo("[\"841f91dffffffff\",\"80\",\"20\"]");
        }
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> com.basira.source.adapter.gnss.GpsJamAdapter.parse(day, "cell,ok,ko\nx,1,2\n"))
                .isInstanceOf(IllegalStateException.class);
    }
}
