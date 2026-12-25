package com.yohannzhang.aigit.dsh;

import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.progress.ProgressIndicator;
import com.yohannzhang.aigit.config.PromptSettings;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 定位本机 dsh 并调用它自己的能力。
 * 模型、接口地址、密钥一律沿用 dsh 自己的配置（~/.dsh 或登录 shell 里的环境变量），
 * 插件不再维护第二套模型配置，也不向 dsh 注入任何覆盖项。
 */
public final class DshRuntime {

    private static final Logger LOG = Logger.getInstance(DshRuntime.class);
    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    private static final long HEADLESS_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(5);
    private static final List<String> WINDOWS_ENV_KEYS = List.of(
            "HKCU\\Environment",
            "HKLM\\SYSTEM\\CurrentControlSet\\Control\\Session Manager\\Environment");

    private static volatile String cachedExecutable;
    private static volatile Map<String, String> cachedShellEnv;
    private static volatile String cachedWindowsRegistryPath;
    private static final Map<String, String> cachedWindowsEnv = new HashMap<>();

    private DshRuntime() {
    }

    public static String notFoundMessage() {
        return WINDOWS
                ? "未找到 dsh。请先安装（npm i -g @deepseek-ai/dsh），并确认命令行里可以直接执行 dsh；也可在 Settings > Tools > DSH Pilot 或环境变量 DSH_PATH 中指定 dsh.cmd 的完整路径。"
                : "未找到 dsh。请先安装（npm i -g @deepseek-ai/dsh），并确认终端里可以直接执行 dsh；也可在 Settings > Tools > DSH Pilot 中指定 dsh 路径。";
    }

    /**
     * 本机 dsh 可执行文件绝对路径；找不到返回 null
     */
    public static String executable() {
        String cached = cachedExecutable;
        if (cached != null) {
            return cached;
        }
        String found = findSystemDshExecutable(configuredDshPath());
        if (found != null) {
            cachedExecutable = found;
        }
        return found;
    }

    /**
     * 清除探测缓存，让接下来重新读取设置与 PATH（修改 dsh 路径后调用）
     */
    public static void resetCache() {
        cachedExecutable = null;
        cachedWindowsRegistryPath = null;
        synchronized (cachedWindowsEnv) {
            cachedWindowsEnv.clear();
        }
    }

    private static String configuredDshPath() {
        try {
            String configured = PromptSettings.getInstance().getDshPath();
            if (configured != null && !configured.isBlank()) {
                return configured.trim();
            }
        } catch (RuntimeException ignored) {
            // 设置不可用时退回环境变量
        }
        String fromEnv = System.getenv("DSH_PATH");
        return fromEnv == null ? null : fromEnv.trim();
    }

    /**
     * 设置页“检测”按钮：按指定路径（留空则自动探测）检测并返回可读结果
     */
    public static String describeDetection(String candidatePath) {
        String candidate = candidatePath == null ? "" : candidatePath.trim();
        String found;
        if (candidate.isEmpty()) {
            resetCache();
            found = findSystemDshExecutable("");
            if (found != null) {
                cachedExecutable = found;
            }
        } else {
            found = resolveOverride(candidate);
        }
        if (found == null) {
            if (candidate.isEmpty()) {
                return notFoundMessage();
            }
            return "未找到 dsh：路径不存在或不是可执行文件\n" + candidate;
        }
        String version = readVersion(found);
        return "已找到 dsh：" + found + (version == null || version.isBlank() ? "" : "\n版本：" + version);
    }

    private static String readVersion(String executable) {
        List<String> argv = new ArrayList<>();
        String lower = executable.toLowerCase(Locale.ROOT);
        if (WINDOWS && (lower.endsWith(".cmd") || lower.endsWith(".bat"))) {
            argv.add(systemExecutable("cmd.exe"));
            argv.add("/c");
        } else if (lower.endsWith(".js")) {
            String node = WINDOWS ? resolveNodeExecutable(executable) : null;
            argv.add(node != null ? node : "node");
        }
        argv.add(executable);
        argv.add("--version");
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(argv);
            prepareEnvironment(builder);
            builder.redirectErrorStream(true);
            process = builder.start();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            if (process.exitValue() != 0) {
                return null;
            }
            byte[] raw = process.getInputStream().readAllBytes();
            String output = WINDOWS ? decodeOutput(raw) : new String(raw, StandardCharsets.UTF_8);
            for (String line : output.split("\n")) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    return trimmed.length() > 200 ? trimmed.substring(0, 200) : trimmed;
                }
            }
        } catch (IOException e) {
            LOG.info("读取 dsh 版本失败: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
        return null;
    }

    /**
     * 拼出 dsh 的启动命令；Windows 上 dsh 通常是 .cmd，需要 cmd.exe 转发
     */
    public static List<String> command(String executable, String profile, List<String> args) {
        List<String> argv = new ArrayList<>();
        String lower = executable.toLowerCase(Locale.ROOT);
        if (WINDOWS && !lower.endsWith(".cmd") && !lower.endsWith(".bat")
                && !lower.endsWith(".exe") && !lower.endsWith(".js")) {
            // where 可能命中了 npm 生成的无扩展名 Unix shim，Windows 无法直接执行，改用同目录的 .cmd
            try {
                Path cmdShim = Paths.get(executable).resolveSibling("dsh.cmd");
                if (Files.isRegularFile(cmdShim)) {
                    executable = cmdShim.toString();
                    lower = executable.toLowerCase(Locale.ROOT);
                }
            } catch (InvalidPathException ignored) {
                // 非法路径保持原样
            }
        }
        if (lower.endsWith(".cmd") || lower.endsWith(".bat")) {
            argv.add("cmd.exe");
            argv.add("/c");
        } else if (lower.endsWith(".js")) {
            String node = WINDOWS ? resolveNodeExecutable(executable) : null;
            argv.add(node != null ? node : "node");
        }
        argv.add(executable);
        argv.add("--profile");
        argv.add(profile);
        argv.addAll(args);
        return argv;
    }

    /**
     * 用 dsh 的 headless profile 执行一次性任务，stdout 就是最终答案。
     * dsh 的模型与接口地址来自它自己的配置，这里只负责启动、超时与取消。
     *
     * @param workingDir 工作目录，决定 dsh 读取哪个项目的上下文
     * @param prompt     任务提示词
     * @param indicator  进度条，取消时杀掉子进程并返回空串
     * @return dsh 的最终输出（已去除首尾空白）
     */
    public static String runHeadless(Path workingDir, String prompt, ProgressIndicator indicator)
            throws IOException, InterruptedException {
        String executable = executable();
        if (executable == null) {
            throw new IOException(notFoundMessage());
        }
        // 任务优先通过 stdin 传入：不传 "-" 等位置参数，避免 Windows 命令行长度上限，
        // 也兼容会把 "-" 当成普通任务内容的 dsh 版本
        long startedAt = System.currentTimeMillis();
        HeadlessResult result = executeHeadless(
                command(executable, "headless", List.of()), workingDir, prompt, indicator);
        if (result.cancelled) {
            return "";
        }
        if (result.exitCode != 0
                && result.stderr.toLowerCase(Locale.ROOT).contains("a task is required")) {
            // dsh 0.1.5 及更早版本不支持 stdin，只接受位置参数，改用完整提示词重试
            LOG.info("当前 dsh 不支持 stdin 传参，改用位置参数重试");
            result = executeHeadless(
                    positionalHeadlessCommand(executable, prompt), workingDir, null, indicator);
            if (result.cancelled) {
                return "";
            }
        }
        LOG.info("dsh headless 耗时 " + (System.currentTimeMillis() - startedAt)
                + "ms, exit=" + result.exitCode);
        if (result.exitCode != 0) {
            throw new IOException("dsh 执行失败（exit=" + result.exitCode + "）" + errorHint(result.stderr));
        }
        if (result.stdout.isEmpty()) {
            throw new IOException("dsh 未返回任何内容" + errorHint(result.stderr));
        }
        return result.stdout;
    }

    private static final class HeadlessResult {
        final String stdout;
        final String stderr;
        final int exitCode;
        final boolean cancelled;

        HeadlessResult(String stdout, String stderr, int exitCode, boolean cancelled) {
            this.stdout = stdout;
            this.stderr = stderr;
            this.exitCode = exitCode;
            this.cancelled = cancelled;
        }
    }

    private static HeadlessResult executeHeadless(List<String> command, Path workingDir, String stdinText,
                                                   ProgressIndicator indicator)
            throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(command);
        if (workingDir != null) {
            builder.directory(workingDir.toFile());
        }
        prepareEnvironment(builder);

        Process process = builder.start();
        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        Thread outReader = drain(process.getInputStream(), stdout, null);
        Thread errReader = drain(process.getErrorStream(), stderr, "[dsh] ");
        if (stdinText != null) {
            Thread inWriter = new Thread(() -> {
                try (OutputStream stdin = process.getOutputStream()) {
                    stdin.write(stdinText.getBytes(StandardCharsets.UTF_8));
                } catch (IOException ignored) {
                    // 进程提前退出时忽略
                }
            }, "dsh-headless-stdin");
            inWriter.setDaemon(true);
            inWriter.start();
        } else {
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
                // 进程提前退出时忽略
            }
        }

        long deadline = System.currentTimeMillis() + HEADLESS_TIMEOUT_MS;
        while (true) {
            if (indicator != null && indicator.isCanceled()) {
                process.destroy();
                return new HeadlessResult("", "", -1, true);
            }
            if (process.waitFor(200, TimeUnit.MILLISECONDS)) {
                break;
            }
            if (System.currentTimeMillis() > deadline) {
                process.destroy();
                throw new IOException("dsh 执行超时（超过 5 分钟），已终止");
            }
        }

        outReader.join(2000);
        errReader.join(500);
        String text;
        synchronized (stdout) {
            text = stdout.toString().trim();
        }
        String error;
        synchronized (stderr) {
            error = stderr.toString();
        }
        return new HeadlessResult(text, error, process.exitValue(), false);
    }

    /**
     * 位置参数方式只用于兼容不支持 stdin 的旧版 dsh。
     * Windows 上用 node 直接启动 dsh 的 bin.js，避开 cmd.exe 的引号规则与 8191 字符上限。
     */
    private static List<String> positionalHeadlessCommand(String executable, String prompt) {
        String task = prompt.startsWith("-") ? " " + prompt : prompt;
        if (!WINDOWS) {
            return command(executable, "headless", List.of(task));
        }
        // CreateProcess 命令行上限约 32767 字符，截断以留出安全余量
        String windowsTask = task.length() > 24000 ? task.substring(0, 24000) : task;
        List<String> direct = directNodeHeadlessCommand(executable, windowsTask);
        if (direct != null) {
            return direct;
        }
        String lower = executable.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".exe") || lower.endsWith(".js")) {
            return command(executable, "headless", List.of(windowsTask));
        }
        // 无法定位 node 或 bin.js 时退回 cmd.exe；此时受 cmd 命令行长度限制
        String cmdTask = windowsTask.length() > 7000 ? windowsTask.substring(0, 7000) : windowsTask;
        return command(executable, "headless", List.of(cmdTask));
    }

    private static List<String> directNodeHeadlessCommand(String executable, String task) {
        Path script = resolveDshScript(executable);
        if (script == null) {
            LOG.info("未定位到 dsh 的 bin.js，回退 cmd.exe 执行");
            return null;
        }
        String node = resolveNodeExecutable(executable);
        if (node == null) {
            LOG.info("未定位到 node.exe，回退 cmd.exe 执行");
            return null;
        }
        List<String> argv = new ArrayList<>();
        argv.add(node);
        argv.add(script.toString());
        argv.add("--profile");
        argv.add("headless");
        argv.add(task);
        return argv;
    }

    private static Path resolveDshScript(String executable) {
        Path exePath;
        try {
            exePath = Paths.get(executable).toAbsolutePath();
        } catch (InvalidPathException e) {
            return null;
        }
        String lower = executable.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".js")) {
            return Files.isRegularFile(exePath) ? exePath : null;
        }
        Path parent = exePath.getParent();
        if (parent == null) {
            return null;
        }
        for (String relative : List.of(
                "node_modules/@deepseek-ai/dsh/lib/bin.js",
                "lib/node_modules/@deepseek-ai/dsh/lib/bin.js")) {
            Path candidate = parent.resolve(relative);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        // npm/pnpm 生成的 .cmd shim 可能直接引用 bin.js（含 %dp0% / %~dp0 前缀）
        try {
            String content = Files.readString(exePath, StandardCharsets.UTF_8);
            Matcher matcher = Pattern.compile(
                    "(?i)\"([^\"]*@deepseek-ai[\\\\/]dsh[\\\\/]lib[\\\\/]bin\\.js)\"").matcher(content);
            while (matcher.find()) {
                String raw = matcher.group(1);
                Matcher dp0 = Pattern.compile("(?i)%~?dp0%?").matcher(raw);
                StringBuilder expanded = new StringBuilder();
                int last = 0;
                while (dp0.find()) {
                    expanded.append(raw, last, dp0.start());
                    String replacement = parent.toString();
                    boolean nextIsSeparator = dp0.end() < raw.length()
                            && (raw.charAt(dp0.end()) == '\\' || raw.charAt(dp0.end()) == '/');
                    expanded.append(nextIsSeparator ? replacement : replacement + File.separator);
                    last = dp0.end();
                }
                expanded.append(raw, last, raw.length());
                String path = expanded.toString()
                        .replace('/', File.separatorChar)
                        .replace('\\', File.separatorChar);
                try {
                    Path candidate = Paths.get(path);
                    if (!candidate.isAbsolute()) {
                        candidate = parent.resolve(candidate);
                    }
                    if (Files.isRegularFile(candidate)) {
                        return candidate;
                    }
                } catch (InvalidPathException ignored) {
                    // 跳过无法解析的路径
                }
            }
        } catch (IOException | SecurityException ignored) {
            // 非文本 shim 时忽略
        }
        return null;
    }

    private static String resolveNodeExecutable(String dshExecutable) {
        try {
            Path parent = Paths.get(dshExecutable).toAbsolutePath().getParent();
            if (parent != null) {
                Path sibling = parent.resolve("node.exe");
                if (Files.isRegularFile(sibling)) {
                    return sibling.toString();
                }
            }
        } catch (InvalidPathException ignored) {
            // 忽略非法路径
        }
        return findNodeExecutable();
    }

    private static String findNodeExecutable() {
        String fromPath = findExecutable("node.exe", buildChildPath(null));
        if (fromPath != null) {
            return fromPath;
        }
        for (String dir : dshSearchDirs()) {
            try {
                Path candidate = Paths.get(dir, "node.exe");
                if (Files.isRegularFile(candidate)) {
                    return candidate.toString();
                }
            } catch (InvalidPathException ignored) {
                // 忽略非法路径
            }
        }
        return resolveNodeViaWhere();
    }

    private static String resolveNodeViaWhere() {
        if (!WINDOWS) {
            return null;
        }
        try {
            ProcessBuilder builder = new ProcessBuilder(
                    systemExecutable("cmd.exe"), "/c", "where", "node.exe");
            builder.redirectErrorStream(true);
            builder.environment().put("PATH", buildChildPath(null));
            Process process = builder.start();
            byte[] raw = process.getInputStream().readAllBytes();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            for (String line : decodeOutput(raw).split("\n")) {
                String path = line.trim();
                if (path.isEmpty()) {
                    continue;
                }
                try {
                    Path candidate = Paths.get(path);
                    if (Files.isRegularFile(candidate)
                            && candidate.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".exe")) {
                        return candidate.toString();
                    }
                } catch (InvalidPathException ignored) {
                    // 非路径行跳过
                }
            }
        } catch (IOException e) {
            LOG.info("通过 where 解析 node 失败: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return null;
    }

    /**
     * 子进程环境：macOS/Linux 用登录 shell 的环境，这样 dsh 自己配置的密钥和 PATH 都能生效；
     * Windows 补上注册表 PATH，避免 IDE 继承的 PATH 过旧导致找不到 npm/node/dsh
     */
    public static void prepareEnvironment(ProcessBuilder builder) {
        if (WINDOWS) {
            builder.environment().put("PATH", buildChildPath(null));
            return;
        }
        Map<String, String> shellEnv = loginShellEnv();
        builder.environment().putAll(shellEnv);
        builder.environment().put("PATH", buildChildPath(shellEnv.get("PATH")));
    }

    private static Thread drain(InputStream stream, StringBuilder sink, String logPrefix) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (logPrefix != null) {
                        LOG.info(logPrefix + line);
                    }
                    synchronized (sink) {
                        sink.append(line).append('\n');
                    }
                }
            } catch (IOException ignored) {
                // 进程退出时忽略
            }
        }, logPrefix == null ? "dsh-headless-stdout" : "dsh-headless-stderr");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static String errorHint(String stderr) {
        String tail = stderr == null ? "" : stderr.trim();
        if (tail.isEmpty()) {
            return "";
        }
        for (String line : tail.split("\n")) {
            String text = line.trim();
            if (text.startsWith("Error") || text.startsWith("TypeError") || text.startsWith("RangeError")
                    || text.contains("dsh: ")) {
                return "：" + text;
            }
        }
        int from = Math.max(0, tail.length() - 500);
        return "：" + tail.substring(from).replace("\n", " ");
    }

    /**
     * 从交互式登录 shell 取环境变量（~/.zshrc 里的 PATH、API Key 等）
     */
    public static Map<String, String> loginShellEnv() {
        Map<String, String> cached = cachedShellEnv;
        if (cached != null) {
            return cached;
        }
        Map<String, String> env = new HashMap<>();
        Path zsh = Paths.get("/bin/zsh");
        if (!Files.isExecutable(zsh)) {
            return env;
        }
        Process process = null;
        try {
            process = new ProcessBuilder(zsh.toString(), "-ilc", "env").start();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                int count = 0;
                while ((line = reader.readLine()) != null && count++ < 500) {
                    int index = line.indexOf('=');
                    if (index <= 0) {
                        continue;
                    }
                    String key = line.substring(0, index);
                    if (key.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                        env.put(key, line.substring(index + 1));
                    }
                }
            }
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroy();
            }
            if (!env.isEmpty()) {
                cachedShellEnv = env;
            }
        } catch (Exception e) {
            LOG.info("读取登录 shell 环境失败", e);
        } finally {
            if (process != null && process.isAlive()) {
                process.destroy();
            }
        }
        return env;
    }

    /**
     * 在给定 PATH 里查找可执行文件
     */
    public static String findExecutable(String name, String path) {
        if (path == null || path.isEmpty()) {
            return null;
        }
        for (String dir : pathDirs(path)) {
            Path candidate;
            try {
                candidate = Paths.get(dir, name);
            } catch (InvalidPathException e) {
                LOG.info("跳过非法 PATH 段: " + dir);
                continue;
            }
            if (WINDOWS ? Files.isRegularFile(candidate) : Files.isExecutable(candidate)) {
                return candidate.toString();
            }
        }
        return null;
    }

    private static List<String> pathDirs(String path) {
        List<String> dirs = new ArrayList<>();
        if (path == null || path.isEmpty()) {
            return dirs;
        }
        for (String raw : path.split(Pattern.quote(File.pathSeparator))) {
            String dir = raw.trim();
            // 有些环境变量会带引号（如 PATH="..."），直接拼进路径会抛 InvalidPathException
            if (dir.length() >= 2 && dir.startsWith("\"") && dir.endsWith("\"")) {
                dir = dir.substring(1, dir.length() - 1).trim();
            }
            if (!dir.isEmpty()) {
                dirs.add(dir);
            }
        }
        return dirs;
    }

    private static String joinPath(List<String> segments) {
        LinkedHashSet<String> dirs = new LinkedHashSet<>();
        for (String segment : segments) {
            dirs.addAll(pathDirs(segment));
        }
        return String.join(File.pathSeparator, dirs);
    }

    /**
     * 子进程 PATH：Windows 先补注册表 PATH，再补 node 的常见安装目录与 shell PATH
     */
    public static String buildChildPath(String shellPath) {
        List<String> segments = new ArrayList<>();
        if (WINDOWS) {
            String registryPath = windowsRegistryPath();
            if (!registryPath.isEmpty()) {
                segments.add(registryPath);
            }
        }
        segments.addAll(candidateDirs());
        if (shellPath != null && !shellPath.isEmpty()) {
            segments.add(shellPath);
        }
        String existing = System.getenv("PATH");
        if (existing != null && !existing.isEmpty()) {
            segments.add(existing);
        }
        return joinPath(segments);
    }

    /**
     * node 及全局包的常见安装目录
     */
    private static List<String> candidateDirs() {
        List<String> dirs = new ArrayList<>();
        String dshHome = System.getenv("DSH_HOME");
        if (dshHome != null) {
            dirs.add(dshHome + "/bin");
            dirs.add(dshHome);
        }
        String home = System.getProperty("user.home", "");
        if (WINDOWS) {
            String appData = System.getenv("APPDATA");
            String localAppData = System.getenv("LOCALAPPDATA");
            String programData = System.getenv("ProgramData");
            String programFiles = System.getenv("ProgramFiles");
            String nvmHome = System.getenv("NVM_HOME");
            String nvmSymlink = System.getenv("NVM_SYMLINK");
            if (appData != null) {
                dirs.add(Paths.get(appData, "npm").toString());
            }
            if (localAppData != null) {
                dirs.add(Paths.get(localAppData, "pnpm").toString());
                dirs.add(Paths.get(localAppData, "Volta", "bin").toString());
                dirs.add(Paths.get(localAppData, "Programs", "dsh").toString());
                dirs.add(Paths.get(localAppData, "Yarn", "bin").toString());
            }
            if (programData != null) {
                dirs.add(Paths.get(programData, "chocolatey", "bin").toString());
            }
            if (programFiles != null) {
                dirs.add(Paths.get(programFiles, "nodejs").toString());
            }
            if (nvmHome != null) {
                dirs.add(nvmHome);
            }
            if (nvmSymlink != null) {
                dirs.add(nvmSymlink);
            }
            dirs.add(Paths.get(home, "scoop", "shims").toString());
            return dirs;
        }
        Path nvmRoot = Paths.get(home, ".nvm/versions/node");
        if (Files.isDirectory(nvmRoot)) {
            try (Stream<Path> versions = Files.list(nvmRoot)) {
                // 版本倒序：dsh 依赖较新的 node（如 node:util 的 parseEnv），旧版本会直接启动失败
                versions.sorted(java.util.Comparator.reverseOrder())
                        .map(version -> version.resolve("bin"))
                        .filter(Files::isDirectory)
                        .forEach(path -> dirs.add(path.toString()));
            } catch (IOException e) {
                LOG.info("scan nvm node dirs failed", e);
            }
        }
        dirs.add("/usr/local/bin");
        dirs.add("/opt/homebrew/bin");
        return dirs;
    }

    /**
     * 找到系统 dsh 可执行文件，找不到返回 null。
     * 按“准确性优先、逐步放宽”的顺序找：手动指定 → 用户环境解析 → 包管理器目录 → PATH → node 同目录 → 受限深度扫描
     */
    private static String findSystemDshExecutable(String override) {
        // 0. 显式指定（设置页或 DSH_PATH）：便于内网机器把 dsh 装在自定义目录时直接定位
        String explicit = resolveOverride(override);
        if (explicit != null) {
            return explicit;
        }
        // 1. 登录 shell / cmd 解析出的路径：最贴近用户实际环境（IDE 进程的 PATH 常常是旧的）
        String fromShell = resolveViaShell();
        if (fromShell != null) {
            return fromShell;
        }
        // 2. 各包管理器与 Node 版本管理器的固定目录
        for (String dir : dshSearchDirs()) {
            String found = probeDir(dir);
            if (found != null) {
                return found;
            }
        }
        // 3. 子进程 PATH（Windows 含注册表 PATH；Unix 含登录 shell 的 PATH 与 node 常见目录）
        String childPath = buildChildPath(loginShellEnv().get("PATH"));
        if (WINDOWS) {
            for (String dir : pathDirs(childPath)) {
                String found = probeDir(dir);
                if (found != null) {
                    return found;
                }
            }
        }
        String fromPath = findExecutable(dshName(), childPath);
        if (fromPath != null) {
            return fromPath;
        }
        // 4. 自定义 Node 目录（如 D:\soft\nodejs\node-v24...）下可能直接放着 dsh.cmd 或 bin.js
        String nearNode = findDshNearNode();
        if (nearNode != null) {
            return nearNode;
        }
        // 5. 受限深度扫描：覆盖手工解压、绿色安装等放在非常规目录的情况
        return deepScan();
    }

    private static String resolveOverride(String override) {
        if (override == null || override.isBlank()) {
            return null;
        }
        String trimmed = override.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
        }
        try {
            Path path = Paths.get(trimmed).toAbsolutePath().normalize();
            if (Files.isDirectory(path)) {
                return probeDir(path.toString());
            }
            if (Files.isRegularFile(path)) {
                return path.toString();
            }
        } catch (InvalidPathException ignored) {
            // 忽略非法路径
        }
        return null;
    }

    private static String findDshNearNode() {
        if (!WINDOWS) {
            return null;
        }
        String node = findNodeExecutable();
        if (node == null) {
            return null;
        }
        try {
            Path parent = Paths.get(node).toAbsolutePath().getParent();
            if (parent == null) {
                return null;
            }
            String found = probeDir(parent.toString());
            if (found != null) {
                return found;
            }
            for (String relative : List.of(
                    "node_modules/@deepseek-ai/dsh/lib/bin.js",
                    "lib/node_modules/@deepseek-ai/dsh/lib/bin.js")) {
                Path script = parent.resolve(relative);
                if (Files.isRegularFile(script)) {
                    return script.toString();
                }
            }
        } catch (InvalidPathException ignored) {
            // 忽略非法路径
        }
        return null;
    }

    private static String dshName() {
        return WINDOWS ? "dsh.cmd" : "dsh";
    }

    /**
     * 逐个尝试目录下的所有可能的 dsh 文件名
     */
    private static String probeDir(String dir) {
        for (String name : dshFileNames()) {
            try {
                Path candidate = Paths.get(dir, name);
                if (Files.isRegularFile(candidate)) {
                    return candidate.toString();
                }
            } catch (InvalidPathException ignored) {
                // 非法 PATH 段跳过
            }
        }
        return null;
    }

    private static List<String> dshFileNames() {
        return WINDOWS ? List.of("dsh.cmd", "dsh.exe", "dsh.bat") : List.of("dsh");
    }

    /**
     * 让用户自己的 shell 去解析 dsh：macOS/Linux 用登录 shell 的 command -v，
     * Windows 用 where。这一步能覆盖 nvm/fnm/volta/pnpm 等运行时动态拼出来的 PATH
     */
    private static String resolveViaShell() {
        List<String> argv;
        if (WINDOWS) {
            argv = List.of(systemExecutable("cmd.exe"), "/c", "where", "dsh");
        } else {
            String shell = Files.isExecutable(Paths.get("/bin/zsh")) ? "/bin/zsh" : "/bin/sh";
            argv = List.of(shell, "-ilc", "command -v dsh || true");
        }
        try {
            ProcessBuilder builder = new ProcessBuilder(argv);
            builder.redirectErrorStream(true);
            if (WINDOWS) {
                builder.environment().put("PATH", buildChildPath(null));
            }
            Process process = builder.start();
            byte[] raw = process.getInputStream().readAllBytes();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            String output = WINDOWS ? decodeOutput(raw) : new String(raw, StandardCharsets.UTF_8);
            List<Path> matches = new ArrayList<>();
            for (String line : output.split("\n")) {
                String path = line.trim();
                if (path.isEmpty() || path.startsWith("dsh") || path.contains("not found")
                        || path.contains("不是内部或外部命令")) {
                    continue;
                }
                try {
                    Path candidate = Paths.get(path);
                    if (Files.isRegularFile(candidate)) {
                        matches.add(candidate);
                    }
                } catch (InvalidPathException ignored) {
                    // 非路径行跳过
                }
            }
            if (WINDOWS) {
                // where 同时会列出 npm 生成的无扩展名 Unix shim（dsh），需优先取 Windows 可执行的 shim
                for (String ext : List.of(".cmd", ".exe", ".bat")) {
                    for (Path match : matches) {
                        if (match.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(ext)) {
                            return match.toString();
                        }
                    }
                }
                for (Path match : matches) {
                    Path cmdShim = match.resolveSibling("dsh.cmd");
                    if (Files.isRegularFile(cmdShim)) {
                        return cmdShim.toString();
                    }
                }
                return null;
            }
            if (!matches.isEmpty()) {
                return matches.get(0).toString();
            }
        } catch (IOException e) {
            LOG.info("通过 shell 解析 dsh 失败: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return null;
    }

    /**
     * 各平台常见的 dsh 安装位置：node 版本管理器、包管理器、桌面安装包、自定义 DSH_HOME
     */
    private static List<String> dshSearchDirs() {
        List<String> dirs = new ArrayList<>(candidateDirs());
        if (!WINDOWS) {
            String home = System.getProperty("user.home", "");
            dirs.add(Paths.get(home, ".volta", "bin").toString());
            dirs.add(Paths.get(home, "Library", "pnpm").toString());
            dirs.add(Paths.get(home, ".local", "share", "pnpm").toString());
            dirs.add(Paths.get(home, ".bun", "bin").toString());
            dirs.add(Paths.get(home, ".yarn", "bin").toString());
            dirs.add(Paths.get(home, ".config", "yarn", "global", "node_modules", ".bin").toString());
            dirs.add(Paths.get(home, ".asdf", "shims").toString());
            dirs.add(Paths.get(home, ".local", "bin").toString());
            dirs.add(Paths.get(home, "bin").toString());
            dirs.add("/opt/homebrew/bin");
            dirs.add("/usr/local/bin");
        }
        return dirs;
    }

    private static String systemExecutable(String name) {
        String root = System.getenv("SystemRoot");
        if (root == null || root.isBlank()) {
            root = System.getenv("windir");
        }
        if (root != null && !root.isBlank()) {
            try {
                Path candidate = Paths.get(root, "System32", name);
                if (Files.isRegularFile(candidate)) {
                    return candidate.toString();
                }
            } catch (InvalidPathException ignored) {
                // 回退到 PATH 解析
            }
        }
        return name;
    }

    private static String decodeOutput(byte[] bytes) {
        try {
            CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            try {
                return new String(bytes, Charset.forName("GB18030"));
            } catch (Exception ignored) {
                return new String(bytes, StandardCharsets.UTF_8);
            }
        }
    }

    /**
     * Windows 注册表里的 PATH（HKCU + HKLM），展开 %VAR% 后返回。
     * IDE 从快捷方式或旧会话启动时进程 PATH 可能过期，注册表才能反映用户当前配置。
     */
    private static String windowsRegistryPath() {
        if (!WINDOWS) {
            return "";
        }
        String cached = cachedWindowsRegistryPath;
        if (cached != null) {
            return cached;
        }
        List<String> parts = new ArrayList<>();
        for (String key : WINDOWS_ENV_KEYS) {
            String value = queryWindowsRegistryValue(key, "Path");
            if (value != null && !value.isBlank()) {
                parts.add(expandWindowsEnv(value));
            }
        }
        String result = String.join(File.pathSeparator, parts);
        cachedWindowsRegistryPath = result;
        return result;
    }

    private static String expandWindowsEnv(String value) {
        String result = value;
        Pattern pattern = Pattern.compile("%([^%]+)%");
        for (int pass = 0; pass < 3; pass++) {
            Matcher matcher = pattern.matcher(result);
            StringBuffer sb = new StringBuffer();
            boolean changed = false;
            while (matcher.find()) {
                String replacement = windowsEnvValue(matcher.group(1));
                if (replacement != null) {
                    matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
                    changed = true;
                } else {
                    matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group()));
                }
            }
            matcher.appendTail(sb);
            result = sb.toString();
            if (!changed) {
                break;
            }
        }
        return result;
    }

    private static String windowsEnvValue(String name) {
        if (name.equalsIgnoreCase("PATH")) {
            return System.getenv("PATH");
        }
        String direct = System.getenv(name);
        if (direct != null) {
            return direct;
        }
        synchronized (cachedWindowsEnv) {
            if (cachedWindowsEnv.containsKey(name)) {
                String cached = cachedWindowsEnv.get(name);
                return cached.isEmpty() ? null : cached;
            }
        }
        String found = null;
        for (String key : WINDOWS_ENV_KEYS) {
            String value = queryWindowsRegistryValue(key, name);
            if (value != null) {
                found = value;
                break;
            }
        }
        synchronized (cachedWindowsEnv) {
            cachedWindowsEnv.put(name, found == null ? "" : found);
        }
        return found;
    }

    private static String queryWindowsRegistryValue(String key, String valueName) {
        try {
            ProcessBuilder builder = new ProcessBuilder(
                    systemExecutable("reg.exe"), "query", key, "/v", valueName);
            builder.redirectErrorStream(true);
            Process process = builder.start();
            byte[] raw = process.getInputStream().readAllBytes();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            String text = decodeOutput(raw);
            Pattern pattern = Pattern.compile(
                    "(?im)^\\s*" + Pattern.quote(valueName) + "\\s+REG_[A-Z_]+\\s+(.*?)\\s*$");
            Matcher matcher = pattern.matcher(text);
            if (matcher.find()) {
                String value = matcher.group(1).trim();
                return value.isEmpty() ? null : value;
            }
        } catch (IOException e) {
            LOG.info("读取 Windows 注册表失败: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return null;
    }

    /**
     * 受限深度扫描：只扫常见的安装根目录，深度不超过 3 层、目录数不超过 2000，
     * 跳过 node_modules 等噪音目录，避免拖慢 IDE 启动
     */
    private static String deepScan() {
        List<Path> roots = new ArrayList<>();
        String home = System.getProperty("user.home", "");
        if (WINDOWS) {
            String localAppData = System.getenv("LOCALAPPDATA");
            String programFiles = System.getenv("ProgramFiles");
            if (localAppData != null) {
                roots.add(Paths.get(localAppData, "Programs"));
            }
            if (programFiles != null) {
                roots.add(Paths.get(programFiles));
            }
            roots.add(Paths.get(home));
        } else {
            roots.add(Paths.get(home));
            roots.add(Paths.get("/opt/homebrew"));
            roots.add(Paths.get("/usr/local"));
        }
        int[] budget = {2000};
        for (Path root : roots) {
            String found = scanForDsh(root, 0, budget);
            if (found != null) {
                LOG.info("深度扫描找到 dsh: " + found);
                return found;
            }
        }
        return null;
    }

    private static String scanForDsh(Path dir, int depth, int[] budget) {
        if (depth > 3 || budget[0]-- <= 0 || !Files.isDirectory(dir)) {
            return null;
        }
        String direct = probeDir(dir.toString());
        if (direct != null) {
            return direct;
        }
        try (Stream<Path> children = Files.list(dir)) {
            List<Path> subDirs = new ArrayList<>();
            children.filter(Files::isDirectory)
                    .filter(child -> {
                        String name = child.getFileName().toString();
                        // 跳过明显无关、体量巨大的目录
                        return !name.equals("node_modules") && !name.equals(".git") && !name.equals("Library")
                                && !name.equals(".Trash") && !name.equals("AppData");
                    })
                    .forEach(subDirs::add);
            for (Path child : subDirs) {
                String found = scanForDsh(child, depth + 1, budget);
                if (found != null) {
                    return found;
                }
            }
        } catch (IOException | SecurityException e) {
            // 无权限的目录直接跳过
        }
        return null;
    }
}
