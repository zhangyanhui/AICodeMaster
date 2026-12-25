package com.yohannzhang.aigit.dsh;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.progress.ProgressIndicator;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 直连模型 API：支持 dsh 的 DeepSeek Messages 协议，以及 pi-ai 的 openai-completions / anthropic-messages。
 * 非流式请求，一次性返回完整文本；取消时取消请求并返回空串（与 headless 行为一致）。
 */
public final class DirectLlmClient {

    private static final Logger LOG = Logger.getInstance(DirectLlmClient.class);
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(120);
    private static final long POLL_INTERVAL_MS = 100;

    private DirectLlmClient() {
    }

    public static String complete(DshModelConfig.Route route, String prompt, ProgressIndicator indicator)
            throws IOException, InterruptedException {
        long startedAt = System.currentTimeMillis();
        HttpRequest request = buildRequest(route, prompt);
        CompletableFuture<HttpResponse<String>> future =
                CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        long deadline = System.currentTimeMillis() + REQUEST_TIMEOUT.toMillis();
        while (true) {
            if (indicator != null && indicator.isCanceled()) {
                future.cancel(true);
                return "";
            }
            try {
                HttpResponse<String> response = future.get(POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
                return handleResponse(route, response, startedAt);
            } catch (TimeoutException e) {
                if (System.currentTimeMillis() > deadline) {
                    future.cancel(true);
                    throw new IOException("直连模型请求超时（" + REQUEST_TIMEOUT.toSeconds() + "s）");
                }
            } catch (InterruptedException e) {
                future.cancel(true);
                throw e;
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof IOException) {
                    throw (IOException) cause;
                }
                throw new IOException("直连模型请求失败: " + (cause == null ? e.getMessage() : cause.getMessage()));
            }
        }
    }

    private static HttpRequest buildRequest(DshModelConfig.Route route, String prompt) throws IOException {
        JsonObject payload = new JsonObject();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("content-type", "application/json");
        headers.put("accept", "application/json");
        String url;
        switch (route.protocol) {
            case DEEPSEEK_MESSAGES: {
                url = messagesUrl(route.baseUrl);
                payload.addProperty("model", route.model);
                payload.addProperty("max_tokens", route.maxTokens);
                payload.add("messages", blockUserMessages(prompt));
                boolean thinkingOff = "off".equals(route.reasoningEffort);
                JsonObject thinking = new JsonObject();
                thinking.addProperty("type", thinkingOff ? "disabled" : "enabled");
                payload.add("thinking", thinking);
                if (!thinkingOff && route.reasoningEffort != null) {
                    JsonObject outputConfig = new JsonObject();
                    outputConfig.addProperty("effort", route.reasoningEffort);
                    payload.add("output_config", outputConfig);
                }
                if (route.apiKey != null) {
                    headers.put("x-api-key", route.apiKey);
                }
                headers.put("anthropic-version", "2023-06-01");
                break;
            }
            case OPENAI_COMPLETIONS: {
                url = openAiUrl(route.baseUrl);
                payload.addProperty("model", route.model);
                payload.add("messages", plainUserMessages(prompt));
                payload.addProperty("stream", false);
                if (route.apiKey != null && !hasHeader(route.headers, "authorization")
                        && !hasHeader(route.headers, "api-key")) {
                    headers.put("authorization", "Bearer " + route.apiKey);
                }
                break;
            }
            case ANTHROPIC_MESSAGES: {
                url = messagesUrl(route.baseUrl);
                payload.addProperty("model", route.model);
                payload.addProperty("max_tokens", route.maxTokens > 0 ? route.maxTokens : 4096);
                payload.add("messages", plainUserMessages(prompt));
                if (route.apiKey != null) {
                    if (route.apiKey.startsWith("sk-ant-oat")) {
                        // OAuth token 走 Bearer，并带上 Claude Code 身份头
                        headers.put("authorization", "Bearer " + route.apiKey);
                        headers.put("anthropic-dangerous-direct-browser-access", "true");
                        headers.put("user-agent", "claude-cli/2.1.251");
                        headers.put("x-app", "cli");
                    } else {
                        headers.put("x-api-key", route.apiKey);
                    }
                }
                headers.put("anthropic-version", "2023-06-01");
                break;
            }
            default:
                throw new IOException("不支持的直连协议: " + route.protocol);
        }
        // 自定义请求头最后合并，覆盖同名默认头
        for (Map.Entry<String, String> entry : route.headers.entrySet()) {
            putHeader(headers, entry.getKey(), entry.getValue());
        }

        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8));
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            builder.header(entry.getKey(), entry.getValue());
        }
        return builder.build();
    }

    private static String handleResponse(DshModelConfig.Route route, HttpResponse<String> response, long startedAt)
            throws IOException {
        int status = response.statusCode();
        String body = response.body();
        if (status < 200 || status >= 300) {
            throw new IOException("直连模型请求失败（HTTP " + status + "）" + errorDetail(body));
        }
        JsonElement root;
        try {
            root = JsonParser.parseString(body == null ? "" : body);
        } catch (Exception e) {
            throw new IOException("直连模型返回无法解析: " + truncate(body));
        }
        String text;
        if (route.protocol == DshModelConfig.Route.Protocol.OPENAI_COMPLETIONS) {
            text = extractOpenAiContent(root);
        } else {
            text = extractContentBlocks(root);
        }
        if (text == null || text.isBlank()) {
            throw new IOException("直连模型未返回正文内容");
        }
        LOG.info("提交信息直连完成: protocol=" + route.protocol + ", 耗时 "
                + (System.currentTimeMillis() - startedAt) + "ms");
        return text.trim();
    }

    private static JsonArray blockUserMessages(String prompt) {
        JsonObject textBlock = new JsonObject();
        textBlock.addProperty("type", "text");
        textBlock.addProperty("text", prompt);
        JsonArray content = new JsonArray();
        content.add(textBlock);
        JsonObject message = new JsonObject();
        message.addProperty("role", "user");
        message.add("content", content);
        JsonArray messages = new JsonArray();
        messages.add(message);
        return messages;
    }

    private static JsonArray plainUserMessages(String prompt) {
        JsonObject message = new JsonObject();
        message.addProperty("role", "user");
        message.addProperty("content", prompt);
        JsonArray messages = new JsonArray();
        messages.add(message);
        return messages;
    }

    private static String extractContentBlocks(JsonElement root) {
        if (!root.isJsonObject()) {
            return "";
        }
        JsonElement content = root.getAsJsonObject().get("content");
        if (content == null || !content.isJsonArray()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (JsonElement block : content.getAsJsonArray()) {
            if (!block.isJsonObject()) {
                continue;
            }
            JsonObject obj = block.getAsJsonObject();
            String type = getString(obj, "type");
            if (type != null && !"text".equals(type)) {
                continue;
            }
            String text = getString(obj, "text");
            if (text != null) {
                sb.append(text);
            }
        }
        return sb.toString();
    }

    private static String extractOpenAiContent(JsonElement root) {
        if (!root.isJsonObject()) {
            return "";
        }
        JsonElement choices = root.getAsJsonObject().get("choices");
        if (choices == null || !choices.isJsonArray() || choices.getAsJsonArray().isEmpty()) {
            return "";
        }
        JsonElement first = choices.getAsJsonArray().get(0);
        if (!first.isJsonObject()) {
            return "";
        }
        JsonElement message = first.getAsJsonObject().get("message");
        if (message != null && message.isJsonObject()) {
            JsonElement content = message.getAsJsonObject().get("content");
            if (content != null) {
                if (content.isJsonPrimitive()) {
                    return content.getAsString();
                }
                if (content.isJsonArray()) {
                    StringBuilder sb = new StringBuilder();
                    for (JsonElement part : content.getAsJsonArray()) {
                        if (part.isJsonObject()) {
                            String text = getString(part.getAsJsonObject(), "text");
                            if (text != null) {
                                sb.append(text);
                            }
                        } else if (part.isJsonPrimitive()) {
                            sb.append(part.getAsString());
                        }
                    }
                    return sb.toString();
                }
            }
        }
        String text = getString(first.getAsJsonObject(), "text");
        return text == null ? "" : text;
    }

    private static String errorDetail(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        try {
            JsonElement root = JsonParser.parseString(body);
            if (root.isJsonObject()) {
                JsonObject obj = root.getAsJsonObject();
                JsonElement error = obj.get("error");
                if (error != null && error.isJsonObject()) {
                    String message = getString(error.getAsJsonObject(), "message");
                    if (message != null && !message.isBlank()) {
                        return "：" + truncate(message);
                    }
                }
                String message = getString(obj, "message");
                if (message != null && !message.isBlank()) {
                    return "：" + truncate(message);
                }
            }
        } catch (Exception ignored) {
            // 非 JSON 错误页走原文截断
        }
        return "：" + truncate(body.replaceAll("\\s+", " "));
    }

    private static String getString(JsonObject obj, String name) {
        JsonElement element = obj.get(name);
        if (element == null || !element.isJsonPrimitive()) {
            return null;
        }
        return element.getAsString();
    }

    private static String truncate(String text) {
        if (text == null) {
            return "";
        }
        String single = text.replaceAll("\\s+", " ").trim();
        return single.length() <= 300 ? single : single.substring(0, 300) + "...";
    }

    private static String messagesUrl(String baseUrl) {
        String base = trimTrailingSlash(baseUrl);
        String path;
        try {
            path = URI.create(base).getPath();
        } catch (Exception e) {
            path = "";
        }
        if (path != null && path.endsWith("/v1")) {
            return base + "/messages";
        }
        return base + "/v1/messages";
    }

    private static String openAiUrl(String baseUrl) {
        String base = trimTrailingSlash(baseUrl);
        if (base.endsWith("/chat/completions")) {
            return base;
        }
        return base + "/chat/completions";
    }

    private static String trimTrailingSlash(String value) {
        String trimmed = value.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static boolean hasHeader(Map<String, String> headers, String name) {
        for (String key : headers.keySet()) {
            if (key.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    private static void putHeader(Map<String, String> headers, String name, String value) {
        if (name == null || name.isBlank() || value == null) {
            return;
        }
        String key = name.trim().toLowerCase(Locale.ROOT);
        String existing = null;
        for (String candidate : headers.keySet()) {
            if (candidate.toLowerCase(Locale.ROOT).equals(key)) {
                existing = candidate;
                break;
            }
        }
        if (existing != null) {
            headers.remove(existing);
        }
        headers.put(name.trim(), value);
    }
}
