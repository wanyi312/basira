package com.basira.source.upload;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 上传文件类型白名单与按文件头识别（《信源服务详细设计》3.4）。不信任扩展名和浏览器声明的类型。
 */
public final class FileTypes {

    public record Type(String mime, String category, Set<String> extensions) {
    }

    public static final Type WAV = new Type("audio/wav", "audio", Set.of("wav"));
    public static final Type MP3 = new Type("audio/mpeg", "audio", Set.of("mp3"));
    public static final Type M4A = new Type("audio/mp4", "audio", Set.of("m4a"));
    public static final Type FLAC = new Type("audio/flac", "audio", Set.of("flac"));
    public static final Type OGG = new Type("audio/ogg", "audio", Set.of("ogg", "oga", "opus"));
    public static final Type AMR = new Type("audio/amr", "audio", Set.of("amr"));
    public static final Type PDF = new Type("application/pdf", "document", Set.of("pdf"));
    public static final Type DOCX = new Type("application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "document", Set.of("docx"));
    public static final Type TXT = new Type("text/plain", "document", Set.of("txt"));
    public static final Type JPEG = new Type("image/jpeg", "image", Set.of("jpg", "jpeg"));
    public static final Type PNG = new Type("image/png", "image", Set.of("png"));
    public static final Type TIFF = new Type("image/tiff", "image", Set.of("tif", "tiff"));

    private static final Map<String, Type> BY_EXT = Map.ofEntries(
            Map.entry("wav", WAV), Map.entry("mp3", MP3), Map.entry("m4a", M4A), Map.entry("flac", FLAC),
            Map.entry("ogg", OGG), Map.entry("oga", OGG), Map.entry("opus", OGG), Map.entry("amr", AMR),
            Map.entry("pdf", PDF), Map.entry("docx", DOCX), Map.entry("txt", TXT), Map.entry("jpg", JPEG),
            Map.entry("jpeg", JPEG), Map.entry("png", PNG), Map.entry("tif", TIFF), Map.entry("tiff", TIFF));

    private FileTypes() {
    }

    public static String extension(String fileName) {
        int i = fileName == null ? -1 : fileName.lastIndexOf('.');
        return i < 0 ? "" : fileName.substring(i + 1).toLowerCase(Locale.ROOT);
    }

    /** 扩展名对应的白名单类型；不在白名单时为空。 */
    public static Optional<Type> byExtension(String ext) {
        return Optional.ofNullable(BY_EXT.get(ext));
    }

    /** 按文件头识别。识别不出或不在白名单时为空。{@code head} 建议至少 64 KB。 */
    public static Optional<Type> detect(byte[] h) {
        if (h.length >= 12 && ascii(h, 0, "RIFF") && ascii(h, 8, "WAVE")) {
            return Optional.of(WAV);
        }
        if (h.length >= 3 && ascii(h, 0, "ID3")) {
            return Optional.of(MP3);
        }
        if (h.length >= 2 && (h[0] & 0xFF) == 0xFF && (h[1] & 0xE0) == 0xE0 && (h[1] & 0x06) != 0) {
            return Optional.of(MP3); // MPEG 音频帧同步字，layer 不为保留值
        }
        if (h.length >= 12 && ascii(h, 4, "ftyp")) {
            String brand = new String(h, 8, 4, StandardCharsets.ISO_8859_1);
            if (Set.of("M4A ", "M4B ", "mp42", "isom", "iso2", "mp41", "dash").contains(brand) && !hasVideoHint(h)) {
                return Optional.of(M4A);
            }
            return Optional.empty();
        }
        if (h.length >= 4 && ascii(h, 0, "fLaC")) {
            return Optional.of(FLAC);
        }
        if (h.length >= 4 && ascii(h, 0, "OggS")) {
            return Optional.of(OGG);
        }
        if (h.length >= 5 && ascii(h, 0, "#!AMR")) {
            return Optional.of(AMR);
        }
        if (h.length >= 5 && ascii(h, 0, "%PDF-")) {
            return Optional.of(PDF);
        }
        if (h.length >= 4 && h[0] == 'P' && h[1] == 'K' && h[2] == 3 && h[3] == 4) {
            // ZIP：本地文件头中出现 word/ 目录和 [Content_Types].xml 才是 Word 文档
            String s = new String(h, StandardCharsets.ISO_8859_1);
            return s.contains("[Content_Types].xml") && s.contains("word/") ? Optional.of(DOCX) : Optional.empty();
        }
        if (h.length >= 3 && (h[0] & 0xFF) == 0xFF && (h[1] & 0xFF) == 0xD8 && (h[2] & 0xFF) == 0xFF) {
            return Optional.of(JPEG);
        }
        if (h.length >= 8 && (h[0] & 0xFF) == 0x89 && ascii(h, 1, "PNG") && h[4] == 0x0D && h[5] == 0x0A) {
            return Optional.of(PNG);
        }
        if (h.length >= 4 && (h[0] == 'I' && h[1] == 'I' && h[2] == 42 && h[3] == 0 || h[0] == 'M' && h[1] == 'M' && h[2] == 0 && h[3] == 42)) {
            return Optional.of(TIFF);
        }
        return isText(h) ? Optional.of(TXT) : Optional.empty();
    }

    /** 纯文本：合法 UTF-8（允许末尾被截断的多字节字符），不含 NUL 和其他二进制控制字符。 */
    static boolean isText(byte[] h) {
        if (h.length == 0) {
            return false;
        }
        for (byte b : h) {
            int c = b & 0xFF;
            if (c == 0 || c < 0x09 || c == 0x0B || c > 0x0D && c < 0x20 && c != 0x1B || c == 0x7F) {
                return false;
            }
        }
        int end = h.length;
        // 截取的开头可能切断了一个多字节字符
        for (int i = 0; i < 3 && end > 0 && (h[end - 1] & 0xC0) == 0x80; i++) {
            end--;
        }
        if (end > 0 && (h[end - 1] & 0xC0) == 0xC0) {
            end--;
        }
        try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(h, 0, end));
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    private static boolean hasVideoHint(byte[] h) {
        String s = new String(h, StandardCharsets.ISO_8859_1);
        return s.contains("vide") && !s.contains("soun");
    }

    private static boolean ascii(byte[] h, int off, String s) {
        if (h.length < off + s.length()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (h[off + i] != s.charAt(i)) {
                return false;
            }
        }
        return true;
    }
}
