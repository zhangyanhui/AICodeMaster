package com.yohannzhang.aigit.util;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.yohannzhang.aigit.constant.Constants;
import org.apache.commons.lang3.StringUtils;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 根据当前客户端配置的 URL 与 API Key 获取服务端可用的模型列表
 */
public class ModelListFetcher {

    public static List<String> fetchModels(String client, String url, String apiKey) throws IOException {
        if (StringUtils.isEmpty(url)) {
            throw new IOException("URL is empty, please configure it first.");
        }

        String modelsUrl = buildModelsUrl(client, url);
        HttpURLConnection connection = (HttpURLConnection) URI.create(modelsUrl).toURL().openConnection();
        connection.setRequestMethod("GET");
        connection.setRequestProperty("Accept", "application/json");
        if (StringUtils.isNotEmpty(apiKey)) {
            if (Constants.Gemini.equals(client)) {
                connection.setRequestProperty("x-goog-api-key", apiKey);
            } else {
                connection.setRequestProperty("Authorization", "Bearer " + apiKey);
            }
        }
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(30000);

        try {
            int statusCode = connection.getResponseCode();
            InputStream stream = statusCode >= 400 ? connection.getErrorStream() : connection.getInputStream();
            String body = readBody(stream);
            if (statusCode >= 400) {
                throw new IOException("HTTP " + statusCode + ": " + body);
            }
            List<String> models = parseModels(body);
            if (models.isEmpty()) {
                throw new IOException("No model found in response: " + body);
            }
            return models;
        } finally {
            connection.disconnect();
        }
    }

    /**
     * 由对话接口地址推导出模型列表接口地址
     */
    private static String buildModelsUrl(String client, String url) {
        String normalizedUrl = StringUtils.removeEnd(url.trim(), "/");
        if (Constants.Ollama.equals(client)) {
            String baseUrl = StringUtils.removeEnd(normalizedUrl, "/api/generate");
            baseUrl = StringUtils.removeEnd(baseUrl, "/api/chat");
            baseUrl = StringUtils.removeEnd(baseUrl, "/api");
            return baseUrl + "/api/tags";
        }
        if (normalizedUrl.endsWith("/chat/completions")) {
            return StringUtils.removeEnd(normalizedUrl, "/chat/completions") + "/models";
        }
        if (normalizedUrl.endsWith("/v1/messages")) {
            return StringUtils.removeEnd(normalizedUrl, "/messages") + "/models";
        }
        if (normalizedUrl.endsWith("/models")) {
            return normalizedUrl;
        }
        return normalizedUrl + "/models";
    }

    private static List<String> parseModels(String body) throws IOException {
        JsonElement root = JsonUtil.parse(body);
        Set<String> models = new LinkedHashSet<>();

        // OpenAI 兼容格式：{"data":[{"id":"xxx"}]}
        JsonArray data = JsonUtil.array(root, "data");
        if (data != null) {
            for (JsonElement node : data) {
                models.add(JsonUtil.text(node, "id", ""));
            }
        }

        // Gemini / Ollama 格式：{"models":[{"name":"xxx"}]}
        JsonArray list = JsonUtil.array(root, "models");
        if (list != null) {
            for (JsonElement node : list) {
                if (!supportsGeneration(node)) {
                    continue;
                }
                String name = JsonUtil.hasNonNull(node, "name")
                        ? JsonUtil.text(node, "name")
                        : JsonUtil.text(node, "id", "");
                if (name.startsWith("models/")) {
                    name = name.substring("models/".length());
                }
                models.add(name);
            }
        }

        // 兜底：直接返回数组的情况
        if (models.isEmpty() && root.isJsonArray()) {
            for (JsonElement node : root.getAsJsonArray()) {
                models.add(JsonUtil.hasNonNull(node, "id") ? JsonUtil.text(node, "id") : JsonUtil.text(node));
            }
        }

        models.remove("");
        return new ArrayList<>(models);
    }

    /**
     * Gemini 返回的模型中包含 embedding 等不能用于对话的模型，按 supportedGenerationMethods 过滤
     */
    private static boolean supportsGeneration(JsonElement node) {
        JsonArray methods = JsonUtil.array(node, "supportedGenerationMethods");
        if (methods == null) {
            return true;
        }
        for (JsonElement method : methods) {
            if ("generateContent".equals(JsonUtil.text(method))) {
                return true;
            }
        }
        return false;
    }

    private static String readBody(InputStream stream) throws IOException {
        if (stream == null) {
            return "";
        }
        StringBuilder body = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                body.append(line);
            }
        }
        return body.toString();
    }
}
