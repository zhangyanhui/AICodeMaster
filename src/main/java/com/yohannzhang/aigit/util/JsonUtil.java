package com.yohannzhang.aigit.util;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Gson 简单封装，用于替代原先 Jackson 的 JsonNode / ObjectMapper 用法
 */
public final class JsonUtil {

    /**
     * 序列化使用，JsonUtil.GSON.toJson(obj) 等价于原先的 objectMapper.writeValueAsString(obj)
     */
    public static final Gson GSON = new Gson();

    private JsonUtil() {
    }

    /**
     * 解析 JSON 字符串，等价于 Jackson 的 readTree
     */
    public static JsonElement parse(String json) {
        return JsonParser.parseString(json);
    }

    /**
     * 解析 JSON 字符串并当作对象使用，等价于 Jackson 的 readTree 后按对象处理
     */
    public static JsonObject parseObject(String json) {
        JsonElement element = parse(json);
        return element.isJsonObject() ? element.getAsJsonObject() : new JsonObject();
    }

    /**
     * 取子节点，等价于 Jackson 的 element.path(key)，取不到时返回 JsonNull.INSTANCE
     */
    public static JsonElement get(JsonElement element, String key) {
        if (element == null || !element.isJsonObject()) {
            return JsonNull.INSTANCE;
        }
        JsonElement child = element.getAsJsonObject().get(key);
        return child == null ? JsonNull.INSTANCE : child;
    }

    /**
     * 取子节点的文本，等价于 Jackson 的 element.path(key).asText(defaultValue)
     */
    public static String text(JsonElement element, String key, String defaultValue) {
        return asText(get(element, key), defaultValue);
    }

    /**
     * 取子节点的文本，等价于 Jackson 的 element.path(key).asText()
     */
    public static String text(JsonElement element, String key) {
        return text(element, key, "");
    }

    /**
     * 取文本，等价于 Jackson 的 element.asText()
     */
    public static String text(JsonElement element) {
        return asText(element, "");
    }

    /**
     * 取数组，等价于 Jackson 的 element.path(key) 后判断 isArray()，取不到或不是数组时返回 null
     */
    public static JsonArray array(JsonElement element, String key) {
        JsonElement child = get(element, key);
        return child.isJsonArray() ? child.getAsJsonArray() : null;
    }

    /**
     * 是否包含指定字段，等价于 Jackson 的 element.has(key)
     */
    public static boolean has(JsonElement element, String key) {
        return element != null && element.isJsonObject() && element.getAsJsonObject().has(key);
    }

    /**
     * 是否包含非 null 的指定字段，等价于 Jackson 的 element.hasNonNull(key)
     */
    public static boolean hasNonNull(JsonElement element, String key) {
        if (!has(element, key)) {
            return false;
        }
        return !element.getAsJsonObject().get(key).isJsonNull();
    }

    private static String asText(JsonElement element, String defaultValue) {
        if (element == null || element.isJsonNull() || !element.isJsonPrimitive()) {
            return defaultValue;
        }
        return element.getAsString();
    }
}
