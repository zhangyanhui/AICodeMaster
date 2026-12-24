package com.yohannzhang.aigit.util;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.yohannzhang.aigit.config.ApiKeySettings;
import com.yohannzhang.aigit.pojo.OpenAIRequestBO;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Pattern;

public class OpenAIUtil {

    private static volatile boolean isCancelled = false;

    public static boolean checkNecessaryModuleConfigIsRight(String client) {
        ApiKeySettings settings = ApiKeySettings.getInstance();
        ApiKeySettings.ModuleConfig moduleConfig = settings.getModuleConfigs().get(client);
        if (moduleConfig == null) {
            return false;
        }
        String selectedModule = settings.getSelectedModule();
        String url = moduleConfig.getUrl();
        String apiKey = moduleConfig.getApiKey();
        // vLLM 与 Ollama 都是自托管/本地服务，不需要 API Key
        if (com.yohannzhang.aigit.constant.Constants.VLLM.equals(client)
                || com.yohannzhang.aigit.constant.Constants.Ollama.equals(client)) {
            return StringUtils.isNotEmpty(selectedModule) && StringUtils.isNotEmpty(url);
        }
        return StringUtils.isNotEmpty(selectedModule) && StringUtils.isNotEmpty(url) && StringUtils.isNotEmpty(apiKey);
    }

    public static @NotNull HttpURLConnection getHttpURLConnection(String url, String module, String apiKey, String textContent) throws IOException {
        OpenAIRequestBO openAIRequestBO = new OpenAIRequestBO();
        openAIRequestBO.setModel(module);
        openAIRequestBO.setStream(true);
        openAIRequestBO.setMessages(List.of(new OpenAIRequestBO.OpenAIRequestMessage("user", textContent)));

        String jsonInputString = JsonUtil.GSON.toJson(openAIRequestBO);

        URI uri = URI.create(url);
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setRequestMethod("POST");
        connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        connection.setRequestProperty("Accept-Charset", "UTF-8");
        connection.setRequestProperty("Authorization", "Bearer " + apiKey);
        connection.setDoOutput(true);
        connection.setConnectTimeout(30000); // 连接超时：30秒
        connection.setReadTimeout(30000); // 读取超时：30秒

        try (OutputStream os = connection.getOutputStream()) {
            byte[] input = jsonInputString.getBytes(StandardCharsets.UTF_8);
            os.write(input, 0, input.length);
        }
        return connection;
    }

    public static @NotNull HttpURLConnection getVllmMessagesHttpURLConnection(String url, String module, String apiKey,
                                                                               String textContent, int maxTokens) throws IOException {
        return getVllmMessagesHttpURLConnection(url, module, apiKey, textContent, maxTokens, false);
    }

    /**
     * @param stream 是否要求服务端以 SSE 方式增量返回
     */
    public static @NotNull HttpURLConnection getVllmMessagesHttpURLConnection(String url, String module, String apiKey,
                                                                               String textContent, int maxTokens,
                                                                               boolean stream) throws IOException {
        Map<String, Object> request = new java.util.HashMap<>();
        request.put("model", module);
        request.put("max_tokens", maxTokens);
        request.put("messages", List.of(new OpenAIRequestBO.OpenAIRequestMessage("user", textContent)));
        if (stream) {
            request.put("stream", true);
        }

        String jsonInputString = JsonUtil.GSON.toJson(request);

        URI uri = URI.create(normalizeVllmMessagesUrl(url));
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setRequestMethod("POST");
        connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        connection.setRequestProperty("Accept-Charset", "UTF-8");
        if (StringUtils.isNotEmpty(apiKey)) {
            connection.setRequestProperty("Authorization", "Bearer " + apiKey);
        }
        connection.setDoOutput(true);
        connection.setConnectTimeout(30000);
        connection.setReadTimeout(120000);

        try (OutputStream os = connection.getOutputStream()) {
            byte[] input = jsonInputString.getBytes(StandardCharsets.UTF_8);
            os.write(input, 0, input.length);
        }
        return connection;
    }

    public static void cancelRequest() {
        isCancelled = true;
    }

    public static void getAIResponseStream(String client, String textContent, Consumer<String> onNext, Consumer<Throwable> onError, Runnable onComplete) throws Exception {
        if (com.yohannzhang.aigit.constant.Constants.VLLM.equals(client)) {
            getVllmResponseStream(textContent, onNext, onError, onComplete);
            return;
        }

        isCancelled = false;

        ApiKeySettings settings = ApiKeySettings.getInstance();
        String selectedModule = settings.getSelectedModule();
        ApiKeySettings.ModuleConfig moduleConfig = settings.getModuleConfigs().get(client);

        HttpURLConnection connection = OpenAIUtil.getHttpURLConnection(moduleConfig.getUrl(), selectedModule,
                moduleConfig.getApiKey(), textContent);

        String charset = getCharsetFromContentType(connection.getContentType());

        new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(connection.getInputStream(), charset))) {
                String line;
                while ((line = reader.readLine()) != null && !isCancelled) {
                    if (line.startsWith("data: ")) {
                        String jsonData = line.substring(6);
                        if (!"[DONE]".equals(jsonData)) {
                            JsonObject root = JsonUtil.parseObject(jsonData);
                            JsonArray choices = JsonUtil.array(root, "choices");
                            if (choices != null && choices.size() > 0) {
                                String text = JsonUtil.text(JsonUtil.get(choices.get(0), "delta"), "content");
                                onNext.accept(text);
                            }
                        }
                    }
                }
            } catch (Exception e) {
                if (!isCancelled) {
                    onError.accept(e);
                }
            } finally {
                // 流结束时触发 onComplete
                onComplete.run();
                connection.disconnect(); // 确保连接被释放
            }
        }).start();
    }

    public static void getVllmResponseStream(String textContent, Consumer<String> onNext, Consumer<Throwable> onError, Runnable onComplete) throws Exception {
        ApiKeySettings settings = ApiKeySettings.getInstance();
        String selectedModule = settings.getSelectedModule();
        ApiKeySettings.ModuleConfig moduleConfig = settings.getModuleConfigs().get(com.yohannzhang.aigit.constant.Constants.VLLM);
        streamVllmMessages(moduleConfig.getUrl(), selectedModule, moduleConfig.getApiKey(), textContent, 8192,
                onNext, onError, onComplete);
    }

    /**
     * 真正的增量读取：请求里带 stream=true，按 SSE 逐条回调 delta 文本。
     * 服务端不支持 SSE（返回普通 JSON）时退化为整段解析。
     */
    public static void streamVllmMessages(String url, String module, String apiKey, String textContent, int maxTokens,
                                          Consumer<String> onNext, Consumer<Throwable> onError, Runnable onComplete) throws Exception {
        isCancelled = false;
        HttpURLConnection connection = getVllmMessagesHttpURLConnection(url, module, apiKey, textContent, maxTokens, true);

        new Thread(() -> {
            try {
                int responseCode = connection.getResponseCode();
                String contentType = connection.getContentType();
                boolean sse = contentType != null && contentType.contains("event-stream");
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                        responseCode >= 400 ? connection.getErrorStream() : connection.getInputStream(),
                        getCharsetFromContentType(contentType)))) {
                    if (!sse) {
                        StringBuilder body = new StringBuilder();
                        String line;
                        while ((line = reader.readLine()) != null) {
                            body.append(line);
                        }
                        if (responseCode >= 400) {
                            onError.accept(new IOException("vLLM API request failed, status=" + responseCode + ", body=" + body));
                            return;
                        }
                        onNext.accept(parseVllmMessagesResponse(body.toString()));
                        return;
                    }
                    String line;
                    while ((line = reader.readLine()) != null && !isCancelled) {
                        if (!line.startsWith("data:")) {
                            continue;
                        }
                        String payload = line.substring(5).trim();
                        if (payload.isEmpty() || "[DONE]".equals(payload)) {
                            continue;
                        }
                        JsonObject root = JsonUtil.parseObject(payload);
                        String type = JsonUtil.text(root, "type");
                        if ("error".equals(type)) {
                            onError.accept(new IOException("vLLM stream error: " + payload));
                            return;
                        }
                        String delta = extractStreamDelta(root);
                        if (!delta.isEmpty()) {
                            onNext.accept(delta);
                        }
                    }
                }
            } catch (Exception e) {
                if (!isCancelled) {
                    onError.accept(e);
                }
            } finally {
                onComplete.run();
                connection.disconnect();
            }
        }).start();
    }

    /**
     * 兼容 Anthropic 风格（content_block_delta.delta.text）与 OpenAI 风格（choices[0].delta.content）
     */
    private static String extractStreamDelta(JsonObject root) {
        JsonElement deltaElement = JsonUtil.get(root, "delta");
        if (deltaElement != null && deltaElement.isJsonObject()) {
            String text = JsonUtil.text(deltaElement, "text", "");
            if (StringUtils.isNotEmpty(text)) {
                return text;
            }
        }
        JsonArray choices = JsonUtil.array(root, "choices");
        if (choices != null && !choices.isEmpty()) {
            return JsonUtil.text(JsonUtil.get(choices.get(0), "delta"), "content", "");
        }
        return "";
    }

    public static String getVllmResponse(String textContent) throws Exception {
        ApiKeySettings settings = ApiKeySettings.getInstance();
        String selectedModule = settings.getSelectedModule();
        ApiKeySettings.ModuleConfig moduleConfig = settings.getModuleConfigs().get(com.yohannzhang.aigit.constant.Constants.VLLM);
        HttpURLConnection connection = getVllmMessagesHttpURLConnection(
                moduleConfig.getUrl(),
                selectedModule,
                moduleConfig.getApiKey(),
                textContent,
                8192
        );
        try {
            int responseCode = connection.getResponseCode();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    responseCode >= 400 ? connection.getErrorStream() : connection.getInputStream(),
                    getCharsetFromContentType(connection.getContentType())))) {
                StringBuilder response = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    response.append(line);
                }
                if (responseCode >= 400) {
                    throw new IOException("vLLM API request failed, status=" + responseCode + ", body=" + response);
                }
                return parseVllmMessagesResponse(response.toString());
            }
        } finally {
            connection.disconnect();
        }
    }

    public static String parseVllmMessagesResponse(String responseBody) throws IOException {
        JsonObject root = JsonUtil.parseObject(responseBody);
        JsonElement content = JsonUtil.get(root, "content");
        StringBuilder text = new StringBuilder();
        if (content.isJsonArray()) {
            for (JsonElement block : content.getAsJsonArray()) {
                String value = JsonUtil.text(block, "text", "");
                if (StringUtils.isNotEmpty(value)) {
                    text.append(value);
                }
            }
        } else if (JsonUtil.has(content, "text")) {
            text.append(JsonUtil.text(content, "text", ""));
        } else {
            JsonArray choices = JsonUtil.array(root, "choices");
            if (choices != null && choices.size() > 0) {
                text.append(JsonUtil.text(JsonUtil.get(choices.get(0), "message"), "content", ""));
            }
        }
        return cleanThinkingContent(text.toString());
    }

    private static String cleanThinkingContent(String text) {
        String cleanText = Pattern.compile("<thinking>.*?</thinking>", Pattern.DOTALL).matcher(text).replaceAll("");
        cleanText = cleanText.replaceAll("</think>\\s*|</thinking>\\s*", "");
        cleanText = cleanText.replaceAll("(?m)^</think>|^</thinking>", "");
        return cleanText.trim();
    }

    private static String normalizeVllmMessagesUrl(String url) {
        String normalizedUrl = StringUtils.removeEnd(url, "/");
        if (normalizedUrl.endsWith("/v1/messages") || normalizedUrl.endsWith("/v1/chat/completions")) {
            return normalizedUrl;
        }
        return normalizedUrl + "/v1/messages";
    }


    private static String getCharsetFromContentType(String contentType) {
        if (contentType != null) {
            String[] values = contentType.split(";");
            for (String value : values) {
                value = value.trim();
                if (value.toLowerCase().startsWith("charset=")) {
                    return value.substring("charset=".length());
                }
            }
        }
        return StandardCharsets.UTF_8.name(); // 默认使用UTF-8
    }


}
