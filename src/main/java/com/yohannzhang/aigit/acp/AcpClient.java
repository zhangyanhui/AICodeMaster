package com.yohannzhang.aigit.acp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.diagnostic.Logger;
import com.yohannzhang.aigit.util.JsonUtil;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * dsh ACP（Agent Client Protocol）客户端：通过 stdio 上的行分隔 JSON-RPC 驱动本机 dsh agent。
 * 只负责协议收发，业务语义（会话、消息渲染）由调用方处理。
 */
public final class AcpClient implements AutoCloseable {

    private static final Logger LOG = Logger.getInstance(AcpClient.class);
    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    /** 0.1.5 起 dsh 才会自动创建 acp profile，更早的版本复用会启动失败 */
    private static final String MIN_SYSTEM_DSH_VERSION = "0.1.5";

    /**
     * agent 主动通知的回调
     */
    public interface Listener {
        void onSessionUpdate(String sessionId, JsonObject update);
    }

    /**
     * 工具权限确认回调：返回选中的 optionId，返回 null 表示取消
     */
    public interface PermissionHandler {
        String choose(JsonObject request);
    }

    private final Process process;
    private final BufferedWriter writer;
    private final Listener listener;
    private final String preferredModel;
    private final Path patchFile;
    private final PermissionHandler permissionHandler;
    private final AtomicLong requestIds = new AtomicLong();
    private final Map<Long, CompletableFuture<JsonObject>> pending = new ConcurrentHashMap<>();
    private final StringBuilder errorTail = new StringBuilder();
    private volatile boolean closed;

    /**
     * 启动 dsh acp 子进程；工作目录决定 agent 操作的工程根目录。
     * macOS/Linux 上 dsh 是 node 脚本，需要补 PATH；Windows 上通常是 .cmd，需要用 cmd.exe 启动。
     *
     * @param pluginEnv     插件配置的模型地址与密钥（DEEPSEEK_BASE_URL / DEEPSEEK_API_KEY）
     * @param preferredModel 插件里选中的模型名，通过 --patch 叠加到 dsh 的模型目录
     * @param baseUrl       插件里配置的地址，同时写入 patch 与环境变量
     */
    public static AcpClient start(Path workingDir, String configuredCommand, Map<String, String> pluginEnv,
                                  String preferredModel, String baseUrl, Listener listener,
                                  PermissionHandler permissionHandler) throws IOException {
        List<List<String>> commands;
        Map<String, String> shellEnv = Map.of();
        String path = null;
        if (WINDOWS) {
            commands = windowsCommands(configuredCommand);
        } else {
            // IDE 进程通常拿不到 shell 的 PATH 与环境变量（如 DEEPSEEK_API_KEY），
            // 先从用户的交互式登录 shell 里取一份环境再启动 dsh
            shellEnv = loginShellEnv();
            path = buildChildPath(shellEnv.get("PATH"));
            commands = unixCommands(configuredCommand, path);
        }

        // dsh 的模型是内置白名单，插件里的模型要能用，必须通过 --patch 覆盖 llm-deepseek 的模型目录
        Path patchFile = writeModelPatch(preferredModel, baseUrl);

        IOException lastError = null;
        for (List<String> baseArgv : commands) {
            List<String> argv = new ArrayList<>(baseArgv);
            if (patchFile != null) {
                argv.add("--patch");
                argv.add(patchFile.toString());
            }
            try {
                ProcessBuilder builder = new ProcessBuilder(argv);
                builder.directory(workingDir.toFile());
                if (!WINDOWS) {
                    builder.environment().putAll(shellEnv);
                    builder.environment().put("PATH", path);
                }
                // 插件里配置的地址/密钥优先级最高，覆盖 dsh 自带配置
                builder.environment().putAll(pluginEnv);
                return new AcpClient(builder.start(), preferredModel, patchFile, listener, permissionHandler);
            } catch (IOException e) {
                lastError = e;
            }
        }
        deleteQuietly(patchFile);
        String hint = configuredCommand == null || configuredCommand.isBlank()
                ? notFoundMessage()
                : "无法启动配置的 dsh：" + configuredCommand + "，请检查路径是否正确";
        throw new IOException(hint, lastError);
    }

    /**
     * 生成 dsh 的 --patch 叠加文件：地址 + 模型目录都取插件配置
     */
    private static Path writeModelPatch(String model, String baseUrl) {
        if ((model == null || model.isBlank()) && (baseUrl == null || baseUrl.isBlank())) {
            return null;
        }
        StringBuilder yaml = new StringBuilder();
        yaml.append("- id: llm-deepseek\n");
        yaml.append("  config:\n");
        if (baseUrl != null && !baseUrl.isBlank()) {
            yaml.append("    baseURL: ").append(yamlString(baseUrl)).append('\n');
        }
        if (model != null && !model.isBlank()) {
            yaml.append("    models:\n");
            yaml.append("      - id: ").append(yamlString(model)).append('\n');
            yaml.append("        name: ").append(yamlString(model)).append('\n');
            yaml.append("        contextWindow: 128000\n");
            yaml.append("        maxTokens: 8192\n");
        }
        Path file = null;
        try {
            file = Files.createTempFile("aicodemaster-dsh", ".yml");
            Files.write(file, yaml.toString().getBytes(StandardCharsets.UTF_8));
            file.toFile().deleteOnExit();
            return file;
        } catch (IOException e) {
            LOG.info("生成 dsh patch 文件失败", e);
            deleteQuietly(file);
            return null;
        }
    }

    private static String yamlString(String value) {
        return "'" + value.replace("'", "''") + "'";
    }

    private static void deleteQuietly(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // 临时文件删除失败不影响使用
        }
    }

    /**
     * 用户显式配置的路径优先：目录则找其中的 dsh 可执行文件，脚本则按类型决定启动方式
     */
    private static List<List<String>> configuredCommands(String configuredCommand) {
        List<List<String>> commands = new ArrayList<>();
        if (configuredCommand == null || configuredCommand.isBlank()) {
            return commands;
        }
        Path path;
        try {
            path = Paths.get(configuredCommand.trim());
        } catch (InvalidPathException e) {
            return commands;
        }
        if (Files.isDirectory(path)) {
            // 目录可以填安装根目录（如 DSH_HOME），往下找两层内的 dsh 可执行文件
            collectFromDir(path, 2, commands);
            return commands;
        }
        if (Files.isRegularFile(path)) {
            commands.add(launchCommand(path.toString()));
        }
        return commands;
    }

    private static final String[] DSH_FILE_NAMES = {"dsh.exe", "dsh.cmd", "dsh.bat", "dsh"};

    /**
     * 在目录内按层查找 dsh 可执行文件，浅层优先；跳过 node_modules 等明显无关目录
     */
    private static void collectFromDir(Path dir, int depth, List<List<String>> commands) {
        if (commands.size() >= 5 || depth < 0) {
            return;
        }
        for (String name : DSH_FILE_NAMES) {
            Path candidate = dir.resolve(name);
            if (Files.isRegularFile(candidate)) {
                commands.add(launchCommand(candidate.toString()));
            }
        }
        if (depth == 0) {
            return;
        }
        try (Stream<Path> children = Files.list(dir)) {
            children.filter(Files::isDirectory)
                    .filter(child -> {
                        String name = child.getFileName().toString().toLowerCase(Locale.ROOT);
                        return !name.equals("node_modules") && !name.equals("locales")
                                && !name.startsWith(".") && name.length() <= 40;
                    })
                    .sorted()
                    .limit(20)
                    .forEach(child -> collectFromDir(child, depth - 1, commands));
        } catch (IOException e) {
            LOG.info("扫描 dsh 目录失败: " + dir, e);
        }
    }

    /**
     * 按文件类型决定启动方式：Windows 的 .cmd/.bat 需要 cmd.exe，node 脚本需要 node
     */
    private static List<String> launchCommand(String executable) {
        String lower = executable.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".cmd") || lower.endsWith(".bat")) {
            return List.of("cmd.exe", "/c", executable, "--profile", "acp");
        }
        if (lower.endsWith(".js")) {
            return List.of("node", executable, "--profile", "acp");
        }
        return List.of(executable, "--profile", "acp");
    }

    private static String notFoundMessage() {
        return WINDOWS
                ? "未找到 dsh 命令，请确认已全局安装，且 %APPDATA%\\npm\\dsh.cmd 存在或在 PATH 中"
                : "未找到 dsh 命令，请确认已安装且位于 PATH 中（如 ~/.nvm/versions/node/*/bin/dsh）";
    }

    /**
     * Windows：dsh 一般是 npm 生成的 dsh.cmd，需要用 cmd.exe /c 执行
     */
    private static List<List<String>> windowsCommands(String configuredCommand) {
        List<List<String>> commands = new ArrayList<>(configuredCommands(configuredCommand));
        for (String dir : windowsSearchDirs()) {
            for (String name : new String[]{"dsh.cmd", "dsh.exe", "dsh.bat"}) {
                Path candidate;
                try {
                    candidate = Paths.get(dir, name);
                } catch (InvalidPathException e) {
                    continue;
                }
                if (!Files.isRegularFile(candidate)) {
                    continue;
                }
                if (name.endsWith(".exe")) {
                    commands.add(List.of(candidate.toString(), "--profile", "acp"));
                } else {
                    commands.add(List.of("cmd.exe", "/c", candidate.toString(), "--profile", "acp"));
                }
            }
        }
        commands.add(List.of("cmd.exe", "/c", "dsh", "--profile", "acp"));
        return commands;
    }

    /**
     * Windows 上 dsh.cmd 的常见目录：PATH、npm 全局目录、nvm-windows
     */
    private static List<String> windowsSearchDirs() {
        List<String> dirs = new ArrayList<>();
        String path = System.getenv("PATH");
        if (path != null) {
            for (String dir : path.split(";")) {
                if (!dir.isBlank()) {
                    dirs.add(dir.trim());
                }
            }
        }
        String appData = System.getenv("APPDATA");
        String localAppData = System.getenv("LOCALAPPDATA");
        String programFiles = System.getenv("ProgramFiles");
        if (appData != null) {
            dirs.add(appData + "\\npm");
        }
        if (localAppData != null) {
            dirs.add(localAppData + "\\Programs\\nodejs");
        }
        if (programFiles != null) {
            dirs.add(programFiles + "\\nodejs");
        }
        String nvmHome = System.getenv("NVM_HOME");
        if (nvmHome != null) {
            dirs.add(nvmHome);
        }
        String nvmSymlink = System.getenv("NVM_SYMLINK");
        if (nvmSymlink != null) {
            dirs.add(nvmSymlink);
        }
        String dshHome = System.getenv("DSH_HOME");
        if (dshHome != null) {
            dirs.add(dshHome);
            dirs.add(dshHome + "\\bin");
        }
        if (appData != null) {
            Path nvmRoot = Paths.get(appData, "nvm");
            if (Files.isDirectory(nvmRoot)) {
                try (Stream<Path> versions = Files.list(nvmRoot)) {
                    versions.sorted(java.util.Comparator.reverseOrder())
                            .filter(Files::isDirectory)
                            .forEach(version -> dirs.add(version.toString()));
                } catch (IOException e) {
                    LOG.info("scan nvm windows dirs failed", e);
                }
            }
        }
        // 桌面版一般装在 Programs 下，目录名可能含 dsh，按名字粗略匹配
        for (String root : new String[]{localAppData == null ? null : localAppData + "\\Programs", programFiles}) {
            if (root == null) {
                continue;
            }
            Path rootPath = Paths.get(root);
            if (!Files.isDirectory(rootPath)) {
                continue;
            }
            try (Stream<Path> children = Files.list(rootPath)) {
                children.filter(Files::isDirectory)
                        .filter(child -> child.getFileName().toString().toLowerCase(Locale.ROOT).contains("dsh"))
                        .sorted(java.util.Comparator.reverseOrder())
                        .forEach(child -> dirs.add(child.toString()));
            } catch (IOException e) {
                LOG.info("scan desktop install dirs failed", e);
            }
        }
        return dirs;
    }

    /**
     * macOS/Linux：按优先级拼出可执行文件路径
     */
    private static List<List<String>> unixCommands(String configuredCommand, String path) {
        List<List<String>> commands = new ArrayList<>(configuredCommands(configuredCommand));
        List<String> candidates = new ArrayList<>();
        String fromPath = findExecutable("dsh", path);
        if (fromPath != null) {
            candidates.add(fromPath);
        }
        candidates.addAll(resolveCommands());
        if (candidates.isEmpty()) {
            candidates.add("dsh");
        }
        for (String command : candidates) {
            commands.add(List.of(command, "--profile", "acp"));
        }
        return commands;
    }

    /**
     * 从交互式登录 shell 取环境变量（~/.zshrc 里的 PATH、API Key 等）
     */
    static Map<String, String> loginShellEnv() {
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
    static String findExecutable(String name, String path) {
        if (path == null || path.isEmpty()) {
            return null;
        }
        for (String raw : path.split(File.pathSeparator)) {
            String dir = raw.trim();
            // 有些环境变量会带引号（如 PATH="..."），直接拼进路径会抛 InvalidPathException
            if (dir.length() >= 2 && dir.startsWith("\"") && dir.endsWith("\"")) {
                dir = dir.substring(1, dir.length() - 1);
            }
            if (dir.isEmpty()) {
                continue;
            }
            Path candidate;
            try {
                candidate = Paths.get(dir, name);
            } catch (InvalidPathException e) {
                LOG.info("跳过非法 PATH 段: " + dir);
                continue;
            }
            if (Files.isExecutable(candidate)) {
                return candidate.toString();
            }
        }
        return null;
    }

    /**
     * 子进程 PATH：优先 shell 的 PATH，再补上 node 的常见安装目录
     */
    static String buildChildPath(String shellPath) {
        List<String> segments = new ArrayList<>(candidateDirs());
        if (shellPath != null && !shellPath.isEmpty()) {
            segments.add(shellPath);
        }
        String existing = System.getenv("PATH");
        if (existing != null && !existing.isEmpty()) {
            segments.add(existing);
        }
        return String.join(File.pathSeparator, segments);
    }

    /**
     * node 及全局包的常见安装目录
     */
    private static List<String> candidateDirs() {
        List<String> dirs = new ArrayList<>();
        String home = System.getProperty("user.home", "");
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
        String dshHome = System.getenv("DSH_HOME");
        if (dshHome != null) {
            dirs.add(dshHome + "/bin");
            dirs.add(dshHome);
        }
        return dirs;
    }

    /**
     * 本机是否已经装了可用的 dsh：插件优先复用系统里的，避免重复下载运行时
     */
    public static boolean hasSystemDsh() {
        return findSystemDshExecutable() != null;
    }

    /**
     * 系统 dsh 能否直接复用：0.1.5 之前的版本不会自动初始化 acp profile，
     * 首次启动会直接退出，这类版本必须改用插件管理的运行时
     */
    public static boolean isSystemDshUsable() {
        String executable = findSystemDshExecutable();
        if (executable == null) {
            return false;
        }
        String version = readDshVersion(executable);
        if (version == null) {
            return false;
        }
        return compareVersion(version, MIN_SYSTEM_DSH_VERSION) >= 0;
    }

    /**
     * 找到系统 dsh 可执行文件，找不到返回 null
     */
    private static String findSystemDshExecutable() {
        if (WINDOWS) {
            for (String dir : windowsSearchDirs()) {
                for (String name : new String[]{"dsh.cmd", "dsh.exe", "dsh.bat"}) {
                    try {
                        Path candidate = Paths.get(dir, name);
                        if (Files.isRegularFile(candidate)) {
                            return candidate.toString();
                        }
                    } catch (InvalidPathException ignored) {
                        // 非法 PATH 段跳过
                    }
                }
            }
            return null;
        }
        String found = findExecutable("dsh", buildChildPath(loginShellEnv().get("PATH")));
        if (found != null) {
            return found;
        }
        for (String dir : candidateDirs()) {
            Path candidate = Paths.get(dir, "dsh");
            if (Files.isExecutable(candidate)) {
                return candidate.toString();
            }
        }
        return null;
    }

    /**
     * 读取 dsh 版本号，读不到返回 null（视为不支持复用）
     */
    private static String readDshVersion(String executable) {
        List<String> argv = WINDOWS
                ? List.of("cmd.exe", "/c", executable, "--version")
                : List.of(executable, "--version");
        try {
            ProcessBuilder builder = new ProcessBuilder(argv).redirectErrorStream(true);
            if (!WINDOWS) {
                // dsh 的 shebang 是 /usr/bin/env node，IDE 进程的 PATH 里通常没有 node，
                // 不注入登录 shell 的 PATH 会直接报 "env: node: No such file or directory"
                builder.environment().put("PATH", buildChildPath(loginShellEnv().get("PATH")));
            }
            Process process = builder.start();
            StringBuilder output = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (BufferedReader reader1 = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader1.readLine()) != null) {
                        if (output.length() < 200) {
                            output.append(line).append('\n');
                        }
                    }
                } catch (IOException ignored) {
                    // 进程退出时忽略
                }
            }, "dsh-version");
            reader.setDaemon(true);
            reader.start();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            reader.join(500);
            Matcher matcher = Pattern.compile("(\\d+)\\.(\\d+)\\.(\\d+)").matcher(output.toString());
            return matcher.find() ? matcher.group() : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException e) {
            LOG.info("读取系统 dsh 版本失败", e);
            return null;
        }
    }

    private static int compareVersion(String version, String minimum) {
        String[] left = version.split("\\.");
        String[] right = minimum.split("\\.");
        for (int i = 0; i < 3; i++) {
            int l = i < left.length ? Integer.parseInt(left[i]) : 0;
            int r = i < right.length ? Integer.parseInt(right[i]) : 0;
            if (l != r) {
                return Integer.compare(l, r);
            }
        }
        return 0;
    }

    /**
     * 解析 dsh 可执行文件位置：优先 PATH，其次常见的 node 安装目录（GUI 启动的 IDE 经常拿不到 shell 的 PATH）
     */
    private static List<String> resolveCommands() {
        List<String> commands = new ArrayList<>();
        commands.add("dsh");
        for (String dir : candidateDirs()) {
            Path path = Paths.get(dir, "dsh");
            if (Files.isExecutable(path)) {
                commands.add(path.toString());
            }
        }
        return commands;
    }

    private AcpClient(Process process, String preferredModel, Path patchFile, Listener listener,
                      PermissionHandler permissionHandler) {
        this.process = process;
        this.listener = listener;
        this.preferredModel = preferredModel;
        this.patchFile = patchFile;
        this.permissionHandler = permissionHandler;
        this.writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        startReader();
        startErrorDrain();
    }

    private void startReader() {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.isBlank()) {
                        handleLine(line);
                    }
                }
            } catch (IOException e) {
                LOG.info("dsh acp stdout closed", e);
            } finally {
                int code = -1;
                try {
                    if (process.waitFor(3, TimeUnit.SECONDS)) {
                        code = process.exitValue();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                failPending(new IOException("dsh acp 进程已退出（exit=" + code + "）" + errorHint()));
            }
        }, "dsh-acp-reader");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * 进程退出时附带 stderr 尾部信息，便于定位是 node 缺失还是 dsh 自身报错
     */
    private String errorHint() {
        String tail;
        synchronized (errorTail) {
            tail = errorTail.toString().trim();
        }
        if (tail.isEmpty()) {
            return "";
        }
        // 优先取带错误消息的行：Node 未捕获异常的首行会写明原因，只截栈尾会把原因丢掉
        for (String line : tail.split("\n")) {
            String text = line.trim();
            if (text.startsWith("Error") || text.startsWith("TypeError") || text.startsWith("RangeError")
                    || text.contains("dsh: ") || text.startsWith("Error:")) {
                return "：" + text;
            }
        }
        int from = Math.max(0, tail.length() - 500);
        return "：" + tail.substring(from).replace("\n", " ");
    }

    private void startErrorDrain() {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    LOG.info("[dsh] " + line);
                    synchronized (errorTail) {
                        errorTail.append(line).append("\n");
                        if (errorTail.length() > 4000) {
                            errorTail.delete(0, errorTail.length() - 4000);
                        }
                    }
                }
            } catch (IOException ignored) {
                // 进程结束时忽略
            }
        }, "dsh-acp-stderr");
        thread.setDaemon(true);
        thread.start();
    }

    private void handleLine(String line) {
        JsonObject message;
        try {
            message = JsonUtil.parseObject(line);
        } catch (Exception e) {
            LOG.info("[dsh] 无法解析的消息: " + line);
            return;
        }
        JsonElement id = message.get("id");
        boolean isResponse = id != null && id.isJsonPrimitive() && (message.has("result") || message.has("error"));
        if (isResponse) {
            CompletableFuture<JsonObject> future = pending.remove(id.getAsLong());
            if (future != null) {
                if (message.has("error")) {
                    future.completeExceptionally(new IllegalStateException(
                            JsonUtil.text(message.get("error"), "message", "dsh 返回错误")));
                } else {
                    future.complete(message.getAsJsonObject("result"));
                }
            }
            return;
        }
        String method = JsonUtil.text(message, "method");
        JsonObject params = message.has("params") && message.get("params").isJsonObject()
                ? message.getAsJsonObject("params") : new JsonObject();
        if ("session/update".equals(method)) {
            String sessionId = JsonUtil.text(params, "sessionId");
            JsonElement update = params.get("update");
            if (listener != null && update != null && update.isJsonObject()) {
                listener.onSessionUpdate(sessionId, update.getAsJsonObject());
            }
        } else if ("session/request_permission".equals(method)) {
            respondPermission(id, params);
        } else {
            LOG.info("[dsh] 未处理的请求: " + method);
        }
    }

    /**
     * 权限请求：有 UI 回调时交给用户选择，否则自动允许，避免 agent 卡住
     */
    private void respondPermission(JsonElement id, JsonObject params) {
        if (id == null || !id.isJsonPrimitive()) {
            return;
        }
        if (permissionHandler != null) {
            // 弹窗需要等用户点击，放到独立线程，避免阻塞读线程
            Thread thread = new Thread(() -> {
                String optionId;
                try {
                    optionId = permissionHandler.choose(params);
                } catch (Exception e) {
                    LOG.info("权限确认失败，按取消处理", e);
                    optionId = null;
                }
                sendPermissionResult(id, optionId);
            }, "dsh-acp-permission");
            thread.setDaemon(true);
            thread.start();
            return;
        }
        sendPermissionResult(id, firstAllowOption(params));
    }

    /**
     * 自动模式：取第一个允许类选项
     */
    private static String firstAllowOption(JsonObject params) {
        String optionId = null;
        JsonArray options = params.has("options") && params.get("options").isJsonArray()
                ? params.getAsJsonArray("options") : new JsonArray();
        for (JsonElement element : options) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject option = element.getAsJsonObject();
            String kind = JsonUtil.text(option, "kind");
            String candidate = JsonUtil.text(option, "optionId");
            if (candidate.isEmpty()) {
                continue;
            }
            if (optionId == null) {
                optionId = candidate;
            }
            if (kind.startsWith("allow")) {
                return candidate;
            }
        }
        return optionId;
    }

    private void sendPermissionResult(JsonElement id, String optionId) {
        JsonObject outcome = new JsonObject();
        if (optionId == null) {
            outcome.addProperty("outcome", "cancelled");
        } else {
            outcome.addProperty("outcome", "selected");
            outcome.addProperty("optionId", optionId);
        }
        JsonObject result = new JsonObject();
        result.add("outcome", outcome);
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.add("id", id);
        response.add("result", result);
        write(response);
    }

    /**
     * 发送请求并等待响应
     */
    public JsonObject call(String method, JsonObject params, long timeoutSeconds) throws Exception {
        long id = requestIds.incrementAndGet();
        JsonObject request = new JsonObject();
        request.addProperty("jsonrpc", "2.0");
        request.addProperty("id", id);
        request.addProperty("method", method);
        request.add("params", params);

        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        pending.put(id, future);
        write(request);
        return future.get(timeoutSeconds, TimeUnit.SECONDS);
    }

    /**
     * 发送通知（无需响应），如 session/cancel
     */
    public void notify(String method, JsonObject params) {
        JsonObject request = new JsonObject();
        request.addProperty("jsonrpc", "2.0");
        request.addProperty("method", method);
        request.add("params", params);
        write(request);
    }

    public JsonObject initialize() throws Exception {
        JsonObject capabilities = new JsonObject();
        JsonObject fs = new JsonObject();
        fs.addProperty("readTextFile", false);
        fs.addProperty("writeTextFile", false);
        capabilities.add("fs", fs);
        capabilities.addProperty("terminal", false);

        JsonObject params = new JsonObject();
        params.addProperty("protocolVersion", 1);
        params.add("clientCapabilities", capabilities);
        return call("initialize", params, 30);
    }

    public String newSession(Path cwd) throws Exception {
        JsonObject params = new JsonObject();
        params.addProperty("cwd", cwd.toString());
        params.add("mcpServers", new JsonArray());
        JsonObject result = call("session/new", params, 60);
        String sessionId = JsonUtil.text(result, "sessionId");
        selectModel(sessionId, result);
        return sessionId;
    }

    /**
     * 把插件里选择的模型同步给 dsh；模型必须在 agent 的候选列表里，否则保持默认
     */
    private void selectModel(String sessionId, JsonObject sessionResult) {
        if (preferredModel == null || preferredModel.isBlank()) {
            return;
        }
        JsonElement configOptions = sessionResult.get("configOptions");
        if (configOptions == null || !configOptions.isJsonArray()) {
            return;
        }
        for (JsonElement element : configOptions.getAsJsonArray()) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject option = element.getAsJsonObject();
            if (!"model".equals(JsonUtil.text(option, "id"))) {
                continue;
            }
            String current = JsonUtil.text(option, "currentValue");
            String matched = findModelValue(option, preferredModel);
            if (matched == null || matched.equals(current)) {
                LOG.info("dsh 模型保持不变: " + current);
                return;
            }
            try {
                JsonObject params = new JsonObject();
                params.addProperty("sessionId", sessionId);
                params.addProperty("configId", "model");
                params.addProperty("value", matched);
                call("session/set_config_option", params, 30);
                LOG.info("dsh 模型已切换: " + matched);
            } catch (Exception e) {
                LOG.info("dsh 模型切换失败，沿用默认: " + e.getMessage());
            }
            return;
        }
    }

    /**
     * 在 configOptions 的候选里找与插件模型同名的项，返回其 value（形如 ["group","model"]）
     */
    private static String findModelValue(JsonObject option, String model) {
        JsonElement groups = option.get("options");
        if (groups == null || !groups.isJsonArray()) {
            return null;
        }
        for (JsonElement groupElement : groups.getAsJsonArray()) {
            if (!groupElement.isJsonObject()) {
                continue;
            }
            JsonElement items = groupElement.getAsJsonObject().get("options");
            if (items == null || !items.isJsonArray()) {
                continue;
            }
            for (JsonElement itemElement : items.getAsJsonArray()) {
                if (!itemElement.isJsonObject()) {
                    continue;
                }
                JsonObject item = itemElement.getAsJsonObject();
                String value = JsonUtil.text(item, "value");
                String name = JsonUtil.text(item, "name");
                if (model.equalsIgnoreCase(modelPart(value)) || model.equalsIgnoreCase(name)) {
                    return value;
                }
            }
        }
        return null;
    }

    /**
     * value 形如 ["deepseek-official","deepseek-v4-flash"]，取最后一段模型名
     */
    private static String modelPart(String value) {
        try {
            JsonElement parsed = JsonParser.parseString(value);
            if (parsed.isJsonArray() && !parsed.getAsJsonArray().isEmpty()) {
                JsonArray array = parsed.getAsJsonArray();
                return array.get(array.size() - 1).getAsString();
            }
        } catch (Exception ignored) {
            // 不是 JSON 就原样返回
        }
        return value;
    }

    /**
     * 发送一轮对话，阻塞直到该轮结束；过程中的增量通过 Listener 的 session/update 推送
     */
    public String prompt(String sessionId, String text, long timeoutSeconds) throws Exception {
        return prompt(sessionId, text, null, timeoutSeconds);
    }

    /**
     * 带图片的提问：ACP 的 image 内容块要求 base64（不带 data: 前缀）与 mimeType
     */
    public String prompt(String sessionId, String text, JsonArray images, long timeoutSeconds) throws Exception {
        JsonObject chunk = new JsonObject();
        chunk.addProperty("type", "text");
        chunk.addProperty("text", text);
        JsonArray prompt = new JsonArray();
        prompt.add(chunk);
        if (images != null) {
            for (JsonElement element : images) {
                if (!element.isJsonObject()) {
                    continue;
                }
                String dataUrl = JsonUtil.text(element.getAsJsonObject(), "base64");
                int comma = dataUrl.indexOf(',');
                if (!dataUrl.startsWith("data:") || comma < 0) {
                    continue;
                }
                String header = dataUrl.substring(5, comma);
                String mimeType = header.split(";")[0];
                JsonObject image = new JsonObject();
                image.addProperty("type", "image");
                image.addProperty("data", dataUrl.substring(comma + 1));
                image.addProperty("mimeType", mimeType.isEmpty() ? "image/png" : mimeType);
                prompt.add(image);
            }
        }

        JsonObject params = new JsonObject();
        params.addProperty("sessionId", sessionId);
        params.add("prompt", prompt);
        JsonObject result = call("session/prompt", params, timeoutSeconds);
        return JsonUtil.text(result, "stopReason");
    }

    public void cancel(String sessionId) {
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", sessionId);
        notify("session/cancel", params);
    }

    private void write(JsonObject message) {
        synchronized (writer) {
            try {
                writer.write(message.toString());
                writer.write("\n");
                writer.flush();
            } catch (IOException e) {
                LOG.info("dsh acp 写入失败", e);
            }
        }
    }

    private void failPending(IOException error) {
        for (Long id : new ArrayList<>(pending.keySet())) {
            CompletableFuture<JsonObject> future = pending.remove(id);
            if (future != null) {
                future.completeExceptionally(error);
            }
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        failPending(new IOException("dsh acp 客户端已关闭"));
        process.destroy();
        deleteQuietly(patchFile);
    }
}
