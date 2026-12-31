package com.basira.source.collect;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 按引用读取信源凭据：密钥管理系统（Kubernetes Secret）挂载为目录，文件名即引用。每次使用时读取，轮换后无需重启。
 * 凭据不写日志、不写数据库、不出现在接口返回中。
 */
public class CredentialStore {

    private static final Pattern REF = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");

    private final Path dir;

    public CredentialStore(String dir) {
        this.dir = dir == null ? null : Path.of(dir);
    }

    public static boolean validRef(String ref) {
        return ref != null && REF.matcher(ref).matches() && !ref.contains("..");
    }

    public Optional<String> read(String ref) {
        if (ref == null || dir == null) {
            return Optional.empty();
        }
        if (!validRef(ref)) {
            throw new IllegalArgumentException("Invalid credential reference");
        }
        Path f = dir.resolve(ref);
        try {
            return Optional.of(Files.readString(f, StandardCharsets.UTF_8).strip());
        } catch (IOException e) {
            throw new IllegalStateException("Credential " + ref + " is not available");
        }
    }
}
