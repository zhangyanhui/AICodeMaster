package com.yohannzhang.aigit.dsh;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.diagnostic.Logger;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 以 `dsh --profile web` 启动 dsh 自带的 Web UI，交给 JCEF 直接加载。
 * 只负责起进程、解析出带 token 的访问地址、退出时收尸，不参与协议收发，
 * 也不覆盖 dsh 的模型配置（模型与地址由 dsh 自己管理）。
 */
public final class DshWebServer implements AutoCloseable {

    private static final Logger LOG = Logger.getInstance(DshWebServer.class);
    private static final long START_TIMEOUT_SECONDS = 90L;
    /** dsh web 启动完成后会在 stdout 打印这一行前缀 */
    private static final String URL_PREFIX = "dsh web:";

    private final Process process;
    private final String url;
    private volatile boolean closed;

    /**
     * @param workingDir    工程根目录，决定 dsh web 的默认工作目录
     * @param dshExecutable dsh 可执行文件（绝对路径或用 PATH 解析的命令名）
     */
    public static DshWebServer start(Path workingDir, String dshExecutable) throws IOException {
        // 让 IDE 当前打开的项目成为 dsh 的默认工作区，省掉手动选目录
        seedWorkspace(workingDir);
        try {
            return launch(workingDir, dshExecutable,
                    List.of("--port", "0", "--no-open", "--host", "127.0.0.1"));
        } catch (IOException e) {
            String message = e.getMessage();
            if (message != null && message.contains("--no-open") && message.contains("unknown option")) {
                // 早期 dsh（如 0.0.1）没有 --no-open 选项，也不支持自动打开浏览器
                LOG.info("当前 dsh 不支持 --no-open，去掉该参数重试");
                return launch(workingDir, dshExecutable,
                        List.of("--port", "0", "--host", "127.0.0.1"));
            }
            throw e;
        }
    }

    private static DshWebServer launch(Path workingDir, String dshExecutable, List<String> webArgs)
            throws IOException {
        List<String> argv = DshRuntime.command(dshExecutable, "web", webArgs);

        ProcessBuilder builder = new ProcessBuilder(argv);
        builder.directory(workingDir.toFile());
        DshRuntime.prepareEnvironment(builder);

        Process process = builder.start();
        AtomicReference<String> url = new AtomicReference<>();
        CountDownLatch ready = new CountDownLatch(1);
        StringBuilder errors = new StringBuilder();

        Thread stdout = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (url.get() == null && trimmed.startsWith(URL_PREFIX)) {
                        String candidate = trimmed.substring(URL_PREFIX.length()).trim();
                        if (candidate.startsWith("http")) {
                            url.set(candidate);
                            ready.countDown();
                        }
                    }
                }
            } catch (IOException ignored) {
                // 进程退出时忽略
            } finally {
                ready.countDown();
            }
        }, "dsh-web-stdout");
        stdout.setDaemon(true);
        stdout.start();

        Thread stderr = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    LOG.info("[dsh web] " + line);
                    synchronized (errors) {
                        errors.append(line).append('\n');
                        if (errors.length() > 4000) {
                            errors.delete(0, errors.length() - 4000);
                        }
                    }
                }
            } catch (IOException ignored) {
                // 进程退出时忽略
            }
        }, "dsh-web-stderr");
        stderr.setDaemon(true);
        stderr.start();

        boolean finished;
        try {
            finished = ready.await(START_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finished = false;
        }

        String resolved = url.get();
        if (!finished || resolved == null) {
            // 异常退出时先等进程结束并读完 stderr，确保错误信息可用于识别与重试
            try {
                process.waitFor(1, TimeUnit.SECONDS);
                stderr.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            destroy(process);
            throw new IOException("dsh web 启动失败" + hint(errors));
        }
        return new DshWebServer(process, resolved);
    }

    /**
     * dsh 的配置目录：优先 DSH_HOME，其次 ~/.dsh（与用户命令行里的 dsh 共用同一份配置）
     */
    private static Path dshHome() {
        String fromShell = DshRuntime.loginShellEnv().get("DSH_HOME");
        if (fromShell != null && !fromShell.isBlank()) {
            return Paths.get(fromShell.trim());
        }
        String fromEnv = System.getenv("DSH_HOME");
        if (fromEnv != null && !fromEnv.isBlank()) {
            return Paths.get(fromEnv.trim());
        }
        return Paths.get(System.getProperty("user.home", "."), ".dsh");
    }

    /**
     * 在 dsh 启动前把工程目录写进工作区注册表，让 Web UI 直接以当前项目为工作区。
     * 存储格式是 dsh 内部结构（domain version 2），版本不匹配时直接跳过，不碰原文件。
     */
    private static void seedWorkspace(Path projectRoot) {
        if (projectRoot == null || projectRoot.toString().isBlank()) {
            return;
        }
        Path file = dshHome().resolve("storages").resolve("workspace.json");
        try {
            String target = projectRoot.toAbsolutePath().normalize().toString();
            JsonObject root = null;
            if (Files.isRegularFile(file)) {
                String text = Files.readString(file, StandardCharsets.UTF_8).trim();
                if (!text.isEmpty()) {
                    JsonElement parsed = JsonParser.parseString(text);
                    if (parsed.isJsonObject()) {
                        root = parsed.getAsJsonObject();
                    }
                }
            }
            if (root == null) {
                root = emptyWorkspaceStore();
            }
            JsonObject unit = object(root, "unit");
            JsonElement version = unit == null ? null : unit.get("version");
            if (version == null || !version.isJsonPrimitive() || version.getAsInt() != 2) {
                LOG.info("workspace 存储格式版本不匹配，跳过工作区预置");
                return;
            }
            JsonObject global = object(root, "global");
            if (global == null) {
                return;
            }
            JsonObject tables = object(root, "tables");
            if (tables == null) {
                return;
            }
            JsonObject workspaces = object(tables, "workspaces");
            if (workspaces == null) {
                workspaces = new JsonObject();
                tables.add("workspaces", workspaces);
            }
            // 已经登记过同一目录就不再重复写入
            for (Map.Entry<String, JsonElement> entry : workspaces.entrySet()) {
                JsonObject record = entry.getValue().isJsonObject() ? entry.getValue().getAsJsonObject() : null;
                if (record != null && target.equals(text(record, "path"))) {
                    return;
                }
            }
            String id = UUID.randomUUID().toString();
            String now = Instant.now().toString();
            JsonObject record = new JsonObject();
            record.addProperty("path", target);
            record.addProperty("title", title(projectRoot, target));
            record.add("sessionIds", new JsonArray());
            record.addProperty("createdAt", now);
            record.addProperty("updatedAt", now);
            workspaces.add(id, record);

            JsonArray ids = global.has("workspaceIds") && global.get("workspaceIds").isJsonArray()
                    ? global.getAsJsonArray("workspaceIds") : new JsonArray();
            ids.add(id);
            global.add("workspaceIds", ids);
            global.addProperty("initialized", true);

            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling("workspace.json.aigc-tmp");
            Files.writeString(temp, root.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            LOG.info("已预置 dsh web 工作区: " + target);
        } catch (Exception e) {
            // 预置失败不影响启动，用户仍可手动选择工作区
            LOG.info("预置 dsh web 工作区失败，跳过", e);
        }
    }

    /**
     * 空的工作区存储骨架，字段对齐 dsh 的 domain version 2
     */
    private static JsonObject emptyWorkspaceStore() {
        JsonObject unit = new JsonObject();
        unit.addProperty("name", "workspace");
        unit.addProperty("version", 2);

        JsonObject global = new JsonObject();
        global.addProperty("initialized", true);
        global.add("workspaceIds", new JsonArray());
        global.add("archivedSessionIds", new JsonArray());

        JsonObject tables = new JsonObject();
        tables.add("workspaces", new JsonObject());

        JsonObject root = new JsonObject();
        root.add("unit", unit);
        root.add("global", global);
        root.add("tables", tables);
        return root;
    }

    private static String title(Path projectRoot, String fallback) {
        Path name = projectRoot.getFileName();
        return name == null ? fallback : name.toString();
    }

    private static JsonObject object(JsonObject parent, String key) {
        JsonElement element = parent.get(key);
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    private static String text(JsonObject object, String key) {
        JsonElement element = object.get(key);
        return element != null && element.isJsonPrimitive() ? element.getAsString() : "";
    }

    /**
     * 从 stderr 里优先取带错误关键字的行，便于定位是 node 缺失还是参数不支持
     */
    private static String hint(StringBuilder errors) {
        String tail;
        synchronized (errors) {
            tail = errors.toString().trim();
        }
        if (tail.isEmpty()) {
            return "";
        }
        for (String line : tail.split("\n")) {
            String text = line.trim();
            if (text.startsWith("Error") || text.contains("EACCES") || text.contains("ENOENT")
                    || text.startsWith("TypeError")) {
                return "：" + text;
            }
        }
        int from = Math.max(0, tail.length() - 400);
        return "：" + tail.substring(from).replace('\n', ' ');
    }

    private DshWebServer(Process process, String url) {
        this.process = process;
        this.url = url;
    }

    public String getUrl() {
        return url;
    }

    public boolean isAlive() {
        return process.isAlive();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        destroy(process);
    }

    /**
     * 连子进程一起收掉，避免 node 的 worker 残留
     */
    private static void destroy(Process process) {
        try {
            process.toHandle().descendants().forEach(ProcessHandle::destroy);
        } catch (Exception ignored) {
            // 拿不到子进程时只结束主进程
        }
        process.destroy();
        try {
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }
}
