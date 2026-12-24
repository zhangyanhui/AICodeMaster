package com.yohannzhang.aigit.acp;

import com.intellij.openapi.diagnostic.Logger;
import com.yohannzhang.aigit.config.ApiKeySettings;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 插件自带的 dsh 运行时：首次使用时用 npm 把 @deepseek-ai/dsh 装到用户目录下的缓存中，
 * 之后启动不再依赖系统里全局安装的 dsh。安装位置和 npm 源都取自插件设置。
 */
public final class DshRuntime {

    private static final Logger LOG = Logger.getInstance(DshRuntime.class);
    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    private static final String PACKAGE = "@deepseek-ai/dsh";
    /** 包内的启动入口，和 npm 全局安装后的 dsh 命令是同一个脚本 */
    private static final String ENTRY = "node_modules/@deepseek-ai/dsh/lib/bin.js";
    private static final long INSTALL_TIMEOUT_MINUTES = 10L;
    private static final int OUTPUT_TAIL_LIMIT = 6000;

    private DshRuntime() {
    }

    /**
     * 运行时根目录：默认 ~/.aicodemaster/runtime，可在设置里改
     */
    public static Path root(ApiKeySettings settings) {
        String configured = settings.getDshRuntimeDir();
        if (!configured.isBlank()) {
            return Paths.get(configured);
        }
        return Paths.get(System.getProperty("user.home", "."), ".aicodemaster", "runtime");
    }

    private static Path versionDir(ApiKeySettings settings) {
        String version = settings.getDshVersion();
        return root(settings).resolve("dsh").resolve(version.isBlank() ? "latest" : version);
    }

    /**
     * 已安装的启动入口；没装过返回 null
     */
    public static Path installedEntry(ApiKeySettings settings) {
        Path entry = versionDir(settings).resolve(ENTRY);
        return Files.isRegularFile(entry) ? entry : null;
    }

    /**
     * 确保运行时可用：已装好直接返回入口，否则用 npm 安装一次
     *
     * @param progress 进度文案回调，用于在工具窗提示用户
     */
    public static Path ensureInstalled(ApiKeySettings settings, Consumer<String> progress) throws IOException {
        Path entry = installedEntry(settings);
        if (entry != null) {
            return entry;
        }
        synchronized (DshRuntime.class) {
            entry = installedEntry(settings);
            if (entry != null) {
                return entry;
            }
            Map<String, String> shellEnv = AcpClient.loginShellEnv();
            String path = AcpClient.buildChildPath(shellEnv.get("PATH"));
            requireNode(path);
            if (progress != null) {
                progress.accept("首次使用，正在准备 dsh 运行环境，可能需要几分钟…");
            }
            install(settings, shellEnv, path);
            entry = installedEntry(settings);
            if (entry == null) {
                throw new IOException("dsh 安装完成后未找到启动入口：" + versionDir(settings).resolve(ENTRY));
            }
            return entry;
        }
    }

    /**
     * dsh 是 Node 脚本，没有 node 装好也跑不起来，先给出明确提示
     */
    private static void requireNode(String path) throws IOException {
        if (AcpClient.findExecutable(WINDOWS ? "node.exe" : "node", path) == null) {
            throw new IOException("未找到 Node.js（需要 20 及以上），自动安装 dsh 依赖它；"
                    + "请安装 Node.js，或在设置里指定已安装的 dsh 路径");
        }
    }

    private static void install(ApiKeySettings settings, Map<String, String> shellEnv, String path)
            throws IOException {
        Path dir = versionDir(settings);
        Files.createDirectories(dir);

        List<String> command = new ArrayList<>();
        command.add(WINDOWS ? "npm.cmd" : "npm");
        command.add("install");
        command.add("--prefix");
        command.add(dir.toString());
        command.add("--no-audit");
        command.add("--no-fund");
        command.add("--omit=dev");
        String registry = settings.getDshRegistry();
        if (!registry.isBlank()) {
            command.add("--registry");
            command.add(registry);
        }
        String version = settings.getDshVersion();
        command.add(version.isBlank() ? PACKAGE : PACKAGE + "@" + version);

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(dir.toFile());
        builder.redirectErrorStream(true);
        builder.environment().putAll(shellEnv);
        builder.environment().put("PATH", path);

        LOG.info("安装 dsh 运行时: " + String.join(" ", command));
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            throw new IOException("未找到 npm，请安装 Node.js（20 及以上，自带 npm），"
                    + "或在设置里直接指定已安装的 dsh 路径", e);
        }

        StringBuilder output = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                output.append(line).append('\n');
                if (output.length() > OUTPUT_TAIL_LIMIT) {
                    output.delete(0, output.length() - OUTPUT_TAIL_LIMIT);
                }
            }
        }
        try {
            if (!process.waitFor(INSTALL_TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                throw new IOException("dsh 安装超时，请检查网络后重试");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("dsh 安装被中断", e);
        }
        if (process.exitValue() != 0) {
            LOG.warn("dsh 安装失败: " + output);
            throw new IOException("dsh 安装失败（退出码 " + process.exitValue() + "）：" + lastLine(output));
        }
    }

    private static String lastLine(StringBuilder output) {
        String text = output.toString().trim();
        int index = text.lastIndexOf('\n');
        return index >= 0 ? text.substring(index + 1).trim() : text;
    }
}
