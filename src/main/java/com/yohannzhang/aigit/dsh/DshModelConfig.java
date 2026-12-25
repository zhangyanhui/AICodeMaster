package com.yohannzhang.aigit.dsh;

import com.intellij.openapi.diagnostic.Logger;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.AbstractConstruct;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.representer.Representer;
import org.yaml.snakeyaml.resolver.Resolver;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 从 dsh 自己的配置里读出提交信息要用到的模型路由与凭据：
 * web profile 补丁 → home 补丁（与 dsh 的层级顺序一致，补丁中的 config 整体覆盖），
 * 凭据按 进程环境 → 登录 shell 环境 → .credentials.yaml → .env 的顺序解析。
 * 纯 Java 读取，不启动 dsh；任何解析不了或不支持的路由返回 null，由调用方回退 headless。
 */
public final class DshModelConfig {

    private static final Logger LOG = Logger.getInstance(DshModelConfig.class);

    private static final Set<String> WATCHED_IDS = Set.of("agent-default-model", "llm-deepseek", "llm-pi-ai");
    private static final String DEEPSEEK_PROVIDER = "deepseek-official";
    private static final Set<String> REASONING_EFFORTS = Set.of("off", "low", "high", "max");

    private DshModelConfig() {
    }

    /**
     * 一条可直接调用的模型路由
     */
    public static final class Route {
        public enum Protocol {
            DEEPSEEK_MESSAGES,
            OPENAI_COMPLETIONS,
            ANTHROPIC_MESSAGES
        }

        public final Protocol protocol;
        public final String provider;
        public final String model;
        public final String baseUrl;
        /** API Key；pi-ai 路由未声明 apiKeyEnv 时为空 */
        public final String apiKey;
        /** pi-ai 配置里的自定义请求头 */
        public final Map<String, String> headers;
        /** 仅 DeepSeek Messages 使用：off/low/high/max */
        public final String reasoningEffort;
        /** 仅需要显式 max_tokens 的协议使用，<=0 表示不发送 */
        public final int maxTokens;

        private Route(Protocol protocol, String provider, String model, String baseUrl, String apiKey,
                      Map<String, String> headers, String reasoningEffort, int maxTokens) {
            this.protocol = protocol;
            this.provider = provider;
            this.model = model;
            this.baseUrl = baseUrl;
            this.apiKey = apiKey;
            this.headers = headers;
            this.reasoningEffort = reasoningEffort;
            this.maxTokens = maxTokens;
        }
    }

    /**
     * 解析当前 dsh（web profile）选用的模型路由；不支持直连时返回 null
     */
    public static Route resolve(Path workingDir) {
        try {
            Path home = dshHome();
            Map<String, Map<String, Object>> configs = new LinkedHashMap<>();
            configs.put("agent-default-model", mapOf("provider", DEEPSEEK_PROVIDER, "model", "deepseek-flash"));
            configs.put("llm-deepseek", new LinkedHashMap<>());
            configs.put("llm-pi-ai", new LinkedHashMap<>());
            Map<String, Boolean> disabled = new LinkedHashMap<>();

            // 层级顺序与 dsh 一致：bundle 默认（上面硬编码）→ profile 补丁 → home 补丁
            applyPatch(home.resolve("profiles/web/cordis.patch.yml"), configs, disabled);
            applyPatch(home.resolve("cordis.patch.yml"), configs, disabled);

            if (Boolean.TRUE.equals(disabled.get("agent-default-model"))) {
                return null;
            }
            Map<String, Object> selection = configs.get("agent-default-model");
            String provider = text(selection.get("provider"));
            String model = text(selection.get("model"));
            if (provider == null || model == null) {
                LOG.info("dsh 未配置默认模型，回退 headless");
                return null;
            }
            String selectedEffort = text(selection.get("reasoningEffort"));

            Route route = resolveDeepSeek(provider, model, selectedEffort, configs, disabled, workingDir, home);
            if (route == null) {
                route = resolvePiAi(provider, model, configs, disabled, workingDir, home);
            }
            if (route == null) {
                LOG.info("dsh 模型路由 " + provider + "/" + model + " 不支持直连，回退 headless");
                return null;
            }
            LOG.info("提交信息直连模型: " + route.protocol + " " + route.provider + "/" + route.model
                    + " @ " + route.baseUrl);
            return route;
        } catch (Exception e) {
            LOG.info("解析 dsh 模型配置失败，回退 headless");
            return null;
        }
    }

    private static Route resolveDeepSeek(String provider, String model, String selectedEffort,
                                         Map<String, Map<String, Object>> configs,
                                         Map<String, Boolean> disabled,
                                         Path workingDir, Path home) {
        if (!DEEPSEEK_PROVIDER.equals(provider)) {
            return null;
        }
        if (Boolean.TRUE.equals(disabled.get("llm-deepseek"))) {
            return null;
        }
        Map<String, Object> cfg = configs.get("llm-deepseek");
        String baseUrl = text(cfg.get("baseURL"));
        if (baseUrl == null) {
            baseUrl = envValue("DEEPSEEK_BASE_URL");
        }
        if (baseUrl == null) {
            baseUrl = "https://api.deepseek.com/anthropic";
        }
        if (!isHttpUrl(baseUrl)) {
            LOG.info("dsh llm-deepseek baseURL 非法，回退 headless");
            return null;
        }
        String apiKeyEnv = text(cfg.get("apiKeyEnv"));
        if (apiKeyEnv == null) {
            apiKeyEnv = "DEEPSEEK_API_KEY";
        }
        String apiKey = resolveCredential(apiKeyEnv, workingDir, home);
        if (apiKey == null) {
            LOG.info("未找到 dsh 凭据 " + apiKeyEnv + "，回退 headless");
            return null;
        }

        String thinking = text(cfg.get("thinking"));
        if (thinking != null && !"enabled".equals(thinking) && !"disabled".equals(thinking)) {
            return null;
        }
        boolean thinkingDisabled = "disabled".equals(thinking);
        String effort = selectedEffort != null ? selectedEffort : text(cfg.get("reasoningEffort"));
        if (effort == null) {
            effort = thinkingDisabled ? "off" : "high";
        }
        if (!REASONING_EFFORTS.contains(effort) || (thinkingDisabled && !"off".equals(effort))) {
            LOG.info("dsh llm-deepseek 推理强度配置无效，回退 headless");
            return null;
        }
        int maxTokens = positiveInt(cfg.get("maxTokens"), 256000);
        return new Route(Route.Protocol.DEEPSEEK_MESSAGES, provider, model, baseUrl, apiKey,
                Map.of(), effort, maxTokens);
    }

    private static Route resolvePiAi(String provider, String model,
                                     Map<String, Map<String, Object>> configs,
                                     Map<String, Boolean> disabled,
                                     Path workingDir, Path home) {
        if (Boolean.TRUE.equals(disabled.get("llm-pi-ai"))) {
            LOG.info("dsh llm-pi-ai 已禁用，回退 headless");
            return null;
        }
        Map<String, Object> providers = asMap(configs.get("llm-pi-ai").get("providers"));
        if (providers == null) {
            LOG.info("dsh 未配置 pi-ai 提供方，回退 headless");
            return null;
        }
        Map<String, Object> profile = asMap(providers.get(provider));
        if (profile == null) {
            // deepseek-account（OAuth）或插件自定义路由，无法直连
            LOG.info("dsh pi-ai 未找到提供方 " + provider + "，回退 headless");
            return null;
        }
        String api = text(profile.get("api"));
        String baseUrl = text(profile.get("baseURL"));
        if (api == null || baseUrl == null) {
            // 仅靠 pi-ai 内置目录提供地址/协议的路由，不在直连范围内
            LOG.info("dsh pi-ai 路由 " + provider + " 未显式配置 api/baseURL，回退 headless");
            return null;
        }
        Route.Protocol protocol;
        switch (api) {
            case "openai-completions":
                protocol = Route.Protocol.OPENAI_COMPLETIONS;
                break;
            case "anthropic-messages":
                protocol = Route.Protocol.ANTHROPIC_MESSAGES;
                break;
            default:
                LOG.info("dsh pi-ai 协议 " + api + " 不支持直连，回退 headless");
                return null;
        }
        if (!isHttpUrl(baseUrl)) {
            LOG.info("dsh pi-ai baseURL 非法，回退 headless");
            return null;
        }
        String apiKey = null;
        String apiKeyEnv = text(profile.get("apiKeyEnv"));
        if (apiKeyEnv != null) {
            apiKey = resolveCredential(apiKeyEnv, workingDir, home);
            if (apiKey == null) {
                LOG.info("未找到 dsh 凭据 " + apiKeyEnv + "，回退 headless");
                return null;
            }
        }
        Map<String, String> headers = stringMap(profile.get("headers"));
        int maxTokens = 0;
        if (protocol == Route.Protocol.ANTHROPIC_MESSAGES) {
            maxTokens = positiveInt(profile.get("defaultMaxTokens"), 4096);
        }
        return new Route(protocol, provider, model, baseUrl, apiKey, headers, null, maxTokens);
    }

    /**
     * 应用一层补丁：只取关心的条目；config 整体覆盖（与 dsh 的补丁语义一致），disabled 单独记录
     */
    private static void applyPatch(Path file, Map<String, Map<String, Object>> configs,
                                   Map<String, Boolean> disabled) throws IOException {
        if (!Files.isRegularFile(file)) {
            return;
        }
        String content = Files.readString(file, StandardCharsets.UTF_8);
        if (content.isBlank()) {
            return;
        }
        Object loaded;
        try {
            loaded = newYaml().load(content);
        } catch (Exception e) {
            throw new IOException("dsh 补丁解析失败: " + file.getFileName());
        }
        if (!(loaded instanceof List<?>)) {
            return;
        }
        for (Object rawEntry : (List<?>) loaded) {
            Map<String, Object> entry = asMap(rawEntry);
            if (entry == null || entry.containsKey("insert")) {
                continue;
            }
            String id = text(entry.get("id"));
            if (id == null || !WATCHED_IDS.contains(id)) {
                continue;
            }
            if (entry.containsKey("disabled")) {
                disabled.put(id, Boolean.TRUE.equals(entry.get("disabled")));
            }
            if (entry.containsKey("config")) {
                Map<String, Object> config = asMap(entry.get("config"));
                configs.put(id, config == null ? new LinkedHashMap<>() : config);
            }
        }
    }

    private static Yaml newYaml() {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(true);
        options.setTagInspector(tag -> true);
        SafeConstructor constructor = new SafeConstructor(options) {
            {
                // dsh 补丁允许 !!js 表达式；直连用不到这些配置项，读成原文本即可
                yamlConstructors.put(new Tag("tag:yaml.org,2002:js"), new AbstractConstruct() {
                    @Override
                    public Object construct(Node node) {
                        return node instanceof ScalarNode ? ((ScalarNode) node).getValue() : "";
                    }
                });
            }
        };
        DumperOptions dumper = new DumperOptions();
        return new Yaml(constructor, new Representer(dumper), dumper, options, new Resolver());
    }

    private static Path dshHome() {
        String home = envValue("DSH_HOME");
        if (home != null) {
            return Paths.get(home);
        }
        return Paths.get(System.getProperty("user.home", "."), ".dsh");
    }

    private static String envValue(String name) {
        String value = System.getenv(name);
        if (value != null && !value.isBlank()) {
            return value.trim();
        }
        value = DshRuntime.loginShellEnv().get(name);
        if (value != null && !value.isBlank()) {
            return value.trim();
        }
        return null;
    }

    /**
     * 凭据优先级与 dsh 一致：进程/登录 shell 环境 → .credentials.yaml → 项目 .env → DSH_HOME/.env
     */
    private static String resolveCredential(String ref, Path workingDir, Path home) {
        String value = envValue(ref);
        if (value != null) {
            return value;
        }
        value = credentialFileRef(ref, home);
        if (value != null) {
            return value;
        }
        if (workingDir != null) {
            value = dotenvValue(workingDir.resolve(".env"), ref);
            if (value != null) {
                return value;
            }
        }
        return dotenvValue(home.resolve(".env"), ref);
    }

    private static String credentialFileRef(String ref, Path home) {
        Path file = home.resolve(".credentials.yaml");
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            Map<String, Object> root = asMap(newYaml().load(Files.readString(file, StandardCharsets.UTF_8)));
            Object versionValue = root == null ? null : root.get("version");
            if (!(versionValue instanceof Number) || ((Number) versionValue).intValue() != 1) {
                return null;
            }
            Map<String, Object> refs = asMap(root.get("refs"));
            if (refs == null) {
                return null;
            }
            Object value = refs.get(ref);
            if (value instanceof String) {
                String text = (String) value;
                if (!text.isBlank()) {
                    return text.trim();
                }
            }
        } catch (Exception e) {
            // 不输出异常细节，避免凭据内容进入日志
            LOG.info("读取 dsh 凭据文件失败");
        }
        return null;
    }

    private static String dotenvValue(Path file, String ref) {
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        try {
            for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                if (line.startsWith("export ")) {
                    line = line.substring(7).trim();
                }
                int eq = line.indexOf('=');
                if (eq <= 0 || !line.substring(0, eq).trim().equals(ref)) {
                    continue;
                }
                String value = line.substring(eq + 1).trim();
                if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'")))) {
                    value = value.substring(1, value.length() - 1);
                }
                if (!value.isEmpty()) {
                    return value;
                }
            }
        } catch (Exception e) {
            LOG.info("读取 .env 失败");
        }
        return null;
    }

    private static boolean isHttpUrl(String value) {
        try {
            URI uri = URI.create(value.trim());
            String scheme = uri.getScheme();
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) && uri.getHost() != null;
        } catch (Exception e) {
            return false;
        }
    }

    private static Map<String, Object> mapOf(String... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            map.put(pairs[i], pairs[i + 1]);
        }
        return map;
    }

    private static Map<String, Object> asMap(Object value) {
        if (!(value instanceof Map<?, ?>)) {
            return null;
        }
        Map<?, ?> map = (Map<?, ?>) value;
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return result;
    }

    private static Map<String, String> stringMap(Object value) {
        Map<String, Object> raw = asMap(value);
        if (raw == null) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            String text = text(entry.getValue());
            if (text != null) {
                result.put(entry.getKey(), text);
            }
        }
        return result;
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text;
        if (value instanceof String) {
            text = ((String) value).trim();
        } else if (value instanceof Number || value instanceof Boolean) {
            text = String.valueOf(value).trim();
        } else {
            return null;
        }
        return text.isEmpty() ? null : text;
    }

    private static int positiveInt(Object value, int fallback) {
        if (value instanceof Number) {
            long v = ((Number) value).longValue();
            if (v > 0 && v <= Integer.MAX_VALUE) {
                return (int) v;
            }
        }
        return fallback;
    }
}
