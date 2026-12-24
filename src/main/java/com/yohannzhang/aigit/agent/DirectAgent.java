package com.yohannzhang.aigit.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.yohannzhang.aigit.util.JsonUtil;
import org.apache.commons.lang3.StringUtils;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 直连模型的轻量 agent：真流式输出 + 文件/命令工具（OpenAI function calling 协议）。
 * 与 dsh agent 的区别是不依赖外部进程，token 级增量由本类直接读取。
 */
public class DirectAgent {

    private static final int MAX_STEPS = 8;
    private static final int MAX_TOOL_OUTPUT = 4000;
    private static final int COMMAND_TIMEOUT_SECONDS = 30;

    public interface Callback {
        void onText(String delta);

        /**
         * 思考过程增量（DeepSeek 的 reasoning_content），页面折叠展示
         */
        default void onThinking(String delta) {
        }

        void onToolStart(String toolCallId, String toolName, String detail);

        void onToolEnd(String toolCallId, String output);

        void onError(Throwable error);
    }

    /**
     * 工具执行前的确认回调，返回 false 表示用户拒绝
     */
    public interface Approver {
        boolean approve(String toolName, String detail);
    }

    private final String endpoint;
    private final String apiKey;
    private final String model;
    private final Path workingDir;
    private final Callback callback;
    private final Approver approver;
    private volatile boolean cancelled;
    // 服务端拒绝 tools 后本实例不再携带工具定义
    private volatile boolean toolsDisabled;

    public DirectAgent(String url, String apiKey, String model, Path workingDir, Callback callback, Approver approver) {
        this.endpoint = buildEndpoint(url);
        this.apiKey = apiKey;
        this.model = model;
        this.workingDir = workingDir;
        this.callback = callback;
        this.approver = approver;
    }

    public void cancel() {
        cancelled = true;
    }

    /**
     * 执行一轮对话（内部可能多次调用工具）
     *
     * @param history 消息数组，元素形如 {role, content, codeRefs?}
     */
    public void run(JsonArray history) {
        JsonArray messages = new JsonArray();
        messages.add(message("system", systemPrompt()));
        for (JsonElement element : history) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject item = element.getAsJsonObject();
            String role = JsonUtil.text(item, "role");
            String content = JsonUtil.text(item, "content");
            if (content.isEmpty()) {
                continue;
            }
            if ("user".equals(role)) {
                messages.add(userMessage(content, item));
            } else {
                messages.add(message(role, content));
            }
        }
        try {
            for (int step = 0; step < MAX_STEPS && !cancelled; step++) {
                JsonObject assistant = streamCompletion(messages);
                if (assistant == null) {
                    return;
                }
                messages.add(assistant);
                JsonArray toolCalls = JsonUtil.array(assistant, "tool_calls");
                if (toolCalls == null || toolCalls.isEmpty()) {
                    return;
                }
                for (JsonElement element : toolCalls) {
                    if (cancelled) {
                        return;
                    }
                    JsonObject toolCall = element.getAsJsonObject();
                    String id = JsonUtil.text(toolCall, "id");
                    JsonObject function = toolCall.getAsJsonObject("function");
                    String name = JsonUtil.text(function, "name");
                    String arguments = JsonUtil.text(function, "arguments");
                    String detail = summarize(name, arguments);
                    boolean approved = approver == null || approver.approve(name, detail);
                    String output;
                    if (approved) {
                        callback.onToolStart(id, name, detail);
                        output = execute(name, arguments);
                        callback.onToolEnd(id, output);
                    } else {
                        callback.onToolStart(id, name, detail);
                        output = "用户拒绝执行该工具";
                        callback.onToolEnd(id, output);
                    }
                    JsonObject toolMessage = new JsonObject();
                    toolMessage.addProperty("role", "tool");
                    toolMessage.addProperty("tool_call_id", id);
                    toolMessage.addProperty("content", output);
                    messages.add(toolMessage);
                }
            }
        } catch (Exception e) {
            if (!cancelled) {
                callback.onError(e);
            }
        }
    }

    /**
     * 构造用户消息：带图片时使用多模态 content 数组
     */
    private JsonObject userMessage(String text, JsonObject source) {
        JsonArray images = JsonUtil.array(source, "codeRefs");
        if (images == null || images.isEmpty()) {
            return message("user", text);
        }
        JsonArray parts = new JsonArray();
        JsonObject textPart = new JsonObject();
        textPart.addProperty("type", "text");
        textPart.addProperty("text", text);
        parts.add(textPart);
        for (JsonElement element : images) {
            if (!element.isJsonObject()) {
                continue;
            }
            String base64 = JsonUtil.text(element.getAsJsonObject(), "base64");
            if (base64.isEmpty()) {
                continue;
            }
            JsonObject imageUrl = new JsonObject();
            imageUrl.addProperty("url", base64);
            JsonObject imagePart = new JsonObject();
            imagePart.addProperty("type", "image_url");
            imagePart.add("image_url", imageUrl);
            parts.add(imagePart);
        }
        if (parts.size() == 1) {
            return message("user", text);
        }
        JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        user.add("content", parts);
        return user;
    }

    /**
     * 发起一次流式请求，返回聚合后的 assistant 消息（含 tool_calls）
     */
    /**
     * 发起一次流式请求，返回聚合后的 assistant 消息（含 tool_calls）。
     * 不支持 function calling 的模型（如官方 deepseek-reasoner）不带 tools，直接退回纯对话。
     */
    private JsonObject streamCompletion(JsonArray messages) throws IOException {
        if (!toolsSupported()) {
            return streamOnce(messages, false);
        }
        try {
            return streamOnce(messages, true);
        } catch (IOException e) {
            if (!isToolUnsupported(e)) {
                throw e;
            }
            toolsDisabled = true;
            return streamOnce(messages, false);
        }
    }

    private boolean toolsSupported() {
        return !toolsDisabled && !model.toLowerCase(Locale.ROOT).contains("reasoner");
    }

    /**
     * 服务端明确拒绝 tools 时识别出来，用于回退
     */
    private static boolean isToolUnsupported(IOException error) {
        String message = error.getMessage() == null ? "" : error.getMessage().toLowerCase(Locale.ROOT);
        if (message.contains("function calling")) {
            return true;
        }
        return message.contains("tool")
                && (message.contains("not support") || message.contains("unsupported") || message.contains("does not support"));
    }

    private JsonObject streamOnce(JsonArray messages, boolean withTools) throws IOException {
        JsonObject request = new JsonObject();
        request.addProperty("model", model);
        request.addProperty("stream", true);
        request.add("messages", messages);
        if (withTools) {
            request.add("tools", tools());
        }

        HttpURLConnection connection = (HttpURLConnection) URI.create(endpoint).toURL().openConnection();
        connection.setRequestMethod("POST");
        connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        if (StringUtils.isNotEmpty(apiKey)) {
            connection.setRequestProperty("Authorization", "Bearer " + apiKey);
        }
        connection.setDoOutput(true);
        connection.setConnectTimeout(30000);
        connection.setReadTimeout(300000);
        try {
            byte[] body = request.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = connection.getOutputStream()) {
                os.write(body);
            }
            int code = connection.getResponseCode();
            if (code >= 400) {
                String error = readAll(connection.getErrorStream());
                throw new IOException("模型请求失败, status=" + code + ", body=" + error);
            }
            StringBuilder content = new StringBuilder();
            Map<Integer, JsonObject> toolCalls = new LinkedHashMap<>();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null && !cancelled) {
                    if (!line.startsWith("data:")) {
                        continue;
                    }
                    String payload = line.substring(5).trim();
                    if (payload.isEmpty() || "[DONE]".equals(payload)) {
                        continue;
                    }
                    JsonArray choices = JsonUtil.array(JsonUtil.parseObject(payload), "choices");
                    if (choices == null || choices.isEmpty()) {
                        continue;
                    }
                    JsonObject delta = JsonUtil.get(choices.get(0), "delta") instanceof JsonObject
                            ? (JsonObject) JsonUtil.get(choices.get(0), "delta") : null;
                    if (delta == null) {
                        continue;
                    }
                    String reasoning = JsonUtil.text(delta, "reasoning_content");
                    if (reasoning.isEmpty()) {
                        reasoning = JsonUtil.text(delta, "reasoning");
                    }
                    if (!reasoning.isEmpty()) {
                        callback.onThinking(reasoning);
                    }
                    String text = JsonUtil.text(delta, "content");
                    if (!text.isEmpty()) {
                        content.append(text);
                        callback.onText(text);
                    }
                    JsonArray deltas = JsonUtil.array(delta, "tool_calls");
                    if (deltas != null) {
                        for (JsonElement element : deltas) {
                            accumulateToolCall(toolCalls, element.getAsJsonObject());
                        }
                    }
                }
            }
            JsonObject assistant = new JsonObject();
            assistant.addProperty("role", "assistant");
            assistant.addProperty("content", content.toString());
            if (!toolCalls.isEmpty()) {
                JsonArray array = new JsonArray();
                for (JsonObject item : toolCalls.values()) {
                    array.add(item);
                }
                assistant.add("tool_calls", array);
            }
            return assistant;
        } finally {
            connection.disconnect();
        }
    }

    private void accumulateToolCall(Map<Integer, JsonObject> toolCalls, JsonObject delta) {
        int index = JsonUtil.get(delta, "index") != null && JsonUtil.get(delta, "index").isJsonPrimitive()
                ? JsonUtil.get(delta, "index").getAsInt() : toolCalls.size();
        JsonObject entry = toolCalls.computeIfAbsent(index, key -> {
            JsonObject created = new JsonObject();
            created.addProperty("id", "");
            JsonObject function = new JsonObject();
            function.addProperty("name", "");
            function.addProperty("arguments", "");
            created.add("function", function);
            return created;
        });
        String id = JsonUtil.text(delta, "id");
        if (!id.isEmpty()) {
            entry.addProperty("id", id);
        }
        JsonObject function = JsonUtil.get(delta, "function") instanceof JsonObject
                ? (JsonObject) JsonUtil.get(delta, "function") : null;
        if (function == null) {
            return;
        }
        JsonObject target = entry.getAsJsonObject("function");
        String name = JsonUtil.text(function, "name");
        if (!name.isEmpty()) {
            target.addProperty("name", name);
        }
        String arguments = JsonUtil.text(function, "arguments");
        if (!arguments.isEmpty()) {
            target.addProperty("arguments", target.get("arguments").getAsString() + arguments);
        }
    }

    private JsonArray tools() {
        JsonArray tools = new JsonArray();
        tools.add(tool("read_file", "读取工程内的文件内容",
                Map.of("path", stringParam("相对工程根目录的文件路径"),
                        "start_line", numberParam("起始行号，可省略"),
                        "max_lines", numberParam("最多读取行数，默认 200"))));
        tools.add(tool("write_file", "写入或覆盖工程内文件",
                Map.of("path", stringParam("相对工程根目录的文件路径"),
                        "content", stringParam("完整文件内容"))));
        tools.add(tool("list_dir", "列出目录下的文件与子目录",
                Map.of("path", stringParam("相对路径，根目录用 ."))));
        tools.add(tool("run_command", "在工程根目录执行 shell 命令，返回输出",
                Map.of("command", stringParam("要执行的命令"))));
        return tools;
    }

    private JsonObject tool(String name, String description, Map<String, JsonObject> params) {
        JsonObject properties = new JsonObject();
        JsonArray required = new JsonArray();
        for (Map.Entry<String, JsonObject> entry : params.entrySet()) {
            properties.add(entry.getKey(), entry.getValue());
            if (!entry.getKey().equals("start_line") && !entry.getKey().equals("max_lines")) {
                required.add(entry.getKey());
            }
        }
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", properties);
        schema.add("required", required);

        JsonObject function = new JsonObject();
        function.addProperty("name", name);
        function.addProperty("description", description);
        function.add("parameters", schema);

        JsonObject tool = new JsonObject();
        tool.addProperty("type", "function");
        tool.add("function", function);
        return tool;
    }

    private static JsonObject stringParam(String description) {
        JsonObject param = new JsonObject();
        param.addProperty("type", "string");
        param.addProperty("description", description);
        return param;
    }

    private static JsonObject numberParam(String description) {
        JsonObject param = new JsonObject();
        param.addProperty("type", "number");
        param.addProperty("description", description);
        return param;
    }

    private String summarize(String name, String arguments) {
        JsonObject args = parseArguments(arguments);
        if (args == null) {
            return arguments;
        }
        switch (name) {
            case "run_command":
                return JsonUtil.text(args, "command");
            case "read_file":
            case "write_file":
            case "list_dir":
                return JsonUtil.text(args, "path");
            default:
                return arguments;
        }
    }

    private String execute(String name, String arguments) {
        JsonObject args = parseArguments(arguments);
        if (args == null) {
            return "参数解析失败：" + arguments;
        }
        try {
            switch (name) {
                case "read_file":
                    return readFile(args);
                case "write_file":
                    return writeFile(args);
                case "list_dir":
                    return listDir(args);
                case "run_command":
                    return runCommand(JsonUtil.text(args, "command"));
                default:
                    return "未知工具：" + name;
            }
        } catch (Exception e) {
            return "工具执行失败：" + e.getMessage();
        }
    }

    private String readFile(JsonObject args) throws IOException {
        Path file = resolve(JsonUtil.text(args, "path"));
        if (file == null || !Files.isRegularFile(file)) {
            return "文件不存在";
        }
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        int start = (int) Math.max(1, number(args, "start_line", 1));
        int max = (int) Math.max(1, number(args, "max_lines", 200));
        StringBuilder result = new StringBuilder();
        for (int i = start - 1; i < lines.size() && i < start - 1 + max; i++) {
            result.append(i + 1).append("| ").append(lines.get(i)).append('\n');
            if (result.length() > MAX_TOOL_OUTPUT) {
                result.append("...(已截断)");
                break;
            }
        }
        return result.length() == 0 ? "文件为空" : result.toString();
    }

    private String writeFile(JsonObject args) throws IOException {
        Path file = resolve(JsonUtil.text(args, "path"));
        if (file == null) {
            return "路径非法";
        }
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(file, JsonUtil.text(args, "content"), StandardCharsets.UTF_8);
        return "已写入 " + workingDir.relativize(file);
    }

    private String listDir(JsonObject args) throws IOException {
        Path dir = resolve(JsonUtil.text(args, "path"));
        if (dir == null || !Files.isDirectory(dir)) {
            dir = workingDir;
        }
        StringBuilder result = new StringBuilder();
        try (var stream = Files.list(dir)) {
            stream.sorted().limit(200).forEach(path -> {
                String suffix = Files.isDirectory(path) ? "/" : "";
                result.append(workingDir.relativize(path)).append(suffix).append('\n');
            });
        }
        return result.length() == 0 ? "目录为空" : result.toString();
    }

    private String runCommand(String command) throws IOException, InterruptedException {
        if (StringUtils.isBlank(command)) {
            return "命令为空";
        }
        List<String> argv = System.getProperty("os.name", "").toLowerCase().contains("win")
                ? List.of("cmd.exe", "/c", command)
                : List.of("/bin/zsh", "-lc", command);
        ProcessBuilder builder = new ProcessBuilder(argv);
        builder.directory(workingDir.toFile());
        builder.redirectErrorStream(true);
        Process process = builder.start();
        StringBuilder output = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    synchronized (output) {
                        if (output.length() < MAX_TOOL_OUTPUT) {
                            output.append(line).append('\n');
                        }
                    }
                }
            } catch (IOException ignored) {
                // 进程结束时流会关闭，忽略
            }
        });
        reader.setDaemon(true);
        reader.start();
        boolean finished = process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            return "命令超时（" + COMMAND_TIMEOUT_SECONDS + "s），已终止";
        }
        reader.join(1000);
        synchronized (output) {
            return output.length() == 0 ? "命令执行完成，无输出" : output.toString();
        }
    }

    private Path resolve(String relative) {
        if (StringUtils.isBlank(relative)) {
            return null;
        }
        Path path = workingDir.resolve(relative).normalize();
        return path.startsWith(workingDir) ? path : null;
    }

    private static double number(JsonObject args, String key, double fallback) {
        JsonElement element = JsonUtil.get(args, key);
        return element != null && element.isJsonPrimitive() ? element.getAsDouble() : fallback;
    }

    private static JsonObject parseArguments(String arguments) {
        if (StringUtils.isBlank(arguments)) {
            return new JsonObject();
        }
        try {
            return JsonUtil.parseObject(arguments);
        } catch (Exception e) {
            return null;
        }
    }

    private static JsonObject message(String role, String content) {
        JsonObject message = new JsonObject();
        message.addProperty("role", role);
        message.addProperty("content", content);
        return message;
    }

    private static String readAll(java.io.InputStream stream) {
        if (stream == null) {
            return "";
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            StringBuilder body = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                body.append(line);
            }
            return body.toString();
        } catch (IOException e) {
            return "";
        }
    }

    /**
     * 拼接 chat/completions 端点，兼容用户填 /v1 或完整地址
     */
    static String buildEndpoint(String url) {
        String trimmed = url == null ? "" : url.trim();
        if (trimmed.endsWith("/chat/completions")) {
            return trimmed;
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (!trimmed.endsWith("/v1")) {
            trimmed = trimmed + "/v1";
        }
        return trimmed + "/chat/completions";
    }

    private String systemPrompt() {
        return "你是一个 IDE 内的 AI 编程助手，工作目录是当前工程根目录。\n"
                + "规则：\n"
                + "1. 需要了解代码时，先用 read_file / list_dir / run_command 等工具获取真实内容，不要凭空猜测。\n"
                + "2. 回答使用简体中文，代码使用 Markdown 代码块并标注语言。\n"
                + "3. 修改文件前先读取确认内容；不确定是否需要修改时先说明方案。\n"
                + "4. 回答保持简洁，不要复述工具输出。";
    }
}
