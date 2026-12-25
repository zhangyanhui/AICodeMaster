package com.yohannzhang.aigit.config;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.util.xmlb.XmlSerializerUtil;
import com.yohannzhang.aigit.constant.Constants;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * 插件设置：提交信息提示词、输出语言与可选的 dsh 路径。
 * 模型和接口地址仍然由 dsh 自己的配置决定。
 */
@State(name = "com.yohannzhang.aigit.config.PromptSettings", storages = {@Storage("DSHPilotPrompt.xml")})
public class PromptSettings implements PersistentStateComponent<PromptSettings> {

    private static final Logger LOG = Logger.getInstance(PromptSettings.class);

    /**
     * 默认提示词：单行提交信息，只允许输出 <commit> 标签内的内容，避免模型输出正文和思考过程
     */
    public static final String DEFAULT_TEMPLATE = String.join("\n",
            "你是一个 Git 提交信息生成专家。请阅读下面的代码变更，生成一条规范、简洁的提交信息。",
            "",
            "代码变更：",
            "{diff}",
            "",
            "输出要求：",
            "1. 只生成一行提交信息，格式为 <type>: <描述>【AI辅助】，type 从 feat、fix、docs、style、refactor、perf、test、chore 中选择最贴切的一个。",
            "2. 描述使用{language}，说明这次变更做了什么；描述不超过 50 个字符，结尾不加句号。",
            "3. 必须在整条提交信息末尾加上【AI辅助】，不要重复添加。",
            "4. 必须把这一行放在 <commit> 与 </commit> 之间，标签外不要输出任何内容。",
            "5. 不要输出解释、思考过程、示例或其他标签。",
            "",
            "示例：",
            "<commit>fix: 修复用户登录时的空指针异常【AI辅助】</commit>",
            "");

    private String promptTemplate = DEFAULT_TEMPLATE;
    private String language = defaultLanguage();
    private boolean useProjectFile = false;
    private String dshPath = "";

    public static PromptSettings getInstance() {
        return ApplicationManager.getApplication().getService(PromptSettings.class);
    }

    /**
     * 默认输出语言：中文环境用中文，其余用英文
     */
    public static String defaultLanguage() {
        return Locale.getDefault().getLanguage().startsWith("zh") ? "Chinese" : "English";
    }

    public String getPromptTemplate() {
        return promptTemplate == null || promptTemplate.isBlank() ? DEFAULT_TEMPLATE : promptTemplate;
    }

    public void setPromptTemplate(String promptTemplate) {
        this.promptTemplate = promptTemplate;
    }

    public String getLanguage() {
        return language == null || language.isBlank() ? defaultLanguage() : language;
    }

    public void setLanguage(String language) {
        this.language = language;
    }

    public boolean isUseProjectFile() {
        return useProjectFile;
    }

    public void setUseProjectFile(boolean useProjectFile) {
        this.useProjectFile = useProjectFile;
    }

    public String getDshPath() {
        return dshPath == null ? "" : dshPath.trim();
    }

    public void setDshPath(String dshPath) {
        this.dshPath = dshPath == null ? "" : dshPath.trim();
    }

    /**
     * 实际使用的模板：勾选项目提示词且工程根目录存在配置文件时优先用它，否则用自定义模板
     */
    public String resolveTemplate(@Nullable Path projectRoot) {
        if (useProjectFile && projectRoot != null) {
            Path file = projectRoot.resolve(Constants.PROJECT_PROMPT_FILE_NAME);
            if (Files.isRegularFile(file)) {
                try {
                    String text = Files.readString(file, StandardCharsets.UTF_8).trim();
                    if (!text.isEmpty()) {
                        return text;
                    }
                } catch (IOException e) {
                    LOG.info("读取项目提示词文件失败: " + file, e);
                }
            }
        }
        return getPromptTemplate();
    }

    /**
     * 当前是否使用内置默认模板：默认模板要求单行提交信息，自定义模板则保留模板要求的正文等格式
     */
    public boolean isDefaultTemplate(@Nullable Path projectRoot) {
        String template = resolveTemplate(projectRoot);
        return template != null && template.strip().equals(DEFAULT_TEMPLATE.strip());
    }

    @Nullable
    @Override
    public PromptSettings getState() {
        return this;
    }

    @Override
    public void loadState(@NotNull PromptSettings state) {
        XmlSerializerUtil.copyBean(state, this);
    }
}
