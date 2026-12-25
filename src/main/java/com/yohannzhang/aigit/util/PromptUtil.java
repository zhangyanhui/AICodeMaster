package com.yohannzhang.aigit.util;

import com.yohannzhang.aigit.config.PromptSettings;

import java.nio.file.Path;

/**
 * 提交信息提示词：模板与输出语言来自设置页，格式约束固定追加在提示词末尾。
 */
public class PromptUtil {

    /**
     * 上次输出不合规时的追加提示，用于让模型按分隔符格式重新输出
     */
    public static final String RETRY_HINT = "\n\n你上一次的输出不符合要求。不要输出问候语、解释或与提交无关的内容，"
            + "也不要提及工作区。请只输出 <commit>type: 描述【AI辅助】</commit>，其中 type 为 "
            + "feat/fix/docs/style/refactor/perf/test/chore 之一，且整条提交信息以【AI辅助】结尾，"
            + "标签外不要输出任何内容。请重新输出：";

    public static String constructPrompt(String diff, Path projectRoot) {
        PromptSettings settings = PromptSettings.getInstance();
        String language = settings.getLanguage();
        String template = settings.resolveTemplate(projectRoot);

        // 用户模板可能漏掉占位符，缺失时自动补上，避免直接生成失败；不再追加覆盖模板的硬约束
        if (!template.contains("{diff}")) {
            template = template + "\n\n代码变更：\n{diff}";
        }
        if (!template.contains("{language}")) {
            template = template + "\n\n提交信息语言：" + language;
        }
        return template.replace("{diff}", diff).replace("{language}", language);
    }

    /**
     * 输出语言：默认跟随系统语言，可在设置页修改
     */
    public static String currentLanguage() {
        return PromptSettings.getInstance().getLanguage();
    }

    public static boolean isChinese(String language) {
        return language != null && (language.toLowerCase().contains("chinese") || language.contains("中文"));
    }
}
