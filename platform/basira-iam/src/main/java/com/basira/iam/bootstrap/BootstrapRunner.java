package com.basira.iam.bootstrap;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 安装时执行一次：
 * <pre>
 * java -jar basira-iam.jar --iam.bootstrap.sys-admin=A001 --iam.bootstrap.sec-admin=A002 --iam.bootstrap.auditor=A003 \
 *      --iam.bootstrap.output-dir=/root/basira-init
 * </pre>
 * 三员分立（评审 Z21）：三个初始密码分别写入 output-dir 下的三个文件（只有属主可读，如 A001-SYS_ADMIN.txt），
 * 屏幕上只显示文件路径，不显示密码；由安装负责人把每个文件分别交给本人，交接后删除。
 * 首次登录强制修改密码并绑定双因素。每个账号的创建记入审计（iam.platform.bootstrap）。
 */
@Component
@ConditionalOnProperty(prefix = "iam.bootstrap", name = "sys-admin")
public class BootstrapRunner implements ApplicationRunner {

    private final BootstrapService service;
    private final Environment env;

    public BootstrapRunner(BootstrapService service, Environment env) {
        this.service = service;
        this.env = env;
    }

    @Override
    public void run(ApplicationArguments args) {
        Path dir = Path.of(env.getRequiredProperty("iam.bootstrap.output-dir"));
        prepare(dir);
        var issued = com.basira.iam.config.SystemContext.call(() -> service.bootstrapByRole(
                env.getRequiredProperty("iam.bootstrap.sys-admin"), env.getRequiredProperty("iam.bootstrap.sec-admin"),
                env.getRequiredProperty("iam.bootstrap.auditor")));
        System.out.println("==== Basira 平台初始化完成。初始密码已按角色分别写入以下文件，请分别交给本人，交接后删除 ====");
        for (var i : issued) {
            Path f = dir.resolve(i.employeeNo() + "-" + i.role().name() + ".txt");
            write(f, """
                    工号：%s
                    角色：%s
                    初始密码：%s
                    首次登录须修改密码并绑定双因素。本文件只交给本人，交接后删除。
                    """.formatted(i.employeeNo(), i.role().name(), i.initialPassword()));
            System.out.println(i.role().name() + "  " + i.employeeNo() + "  " + f);
        }
    }

    /** 输出目录只有属主可访问；不允许覆盖已有文件。 */
    private static void prepare(Path dir) {
        try {
            if (!Files.exists(dir)) {
                Files.createDirectories(dir);
            }
            trySetPosix(dir, "rwx------");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void write(Path f, String content) {
        try {
            Files.writeString(f, content, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            trySetPosix(f, "rw-------");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void trySetPosix(Path p, String perms) throws IOException {
        try {
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(perms));
        } catch (UnsupportedOperationException ignored) {
            // 非 POSIX 文件系统（如 Windows）：由安装负责人自行限制访问
        }
    }
}
