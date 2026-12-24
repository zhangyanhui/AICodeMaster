package com.yohannzhang.aigit.util;

import com.yohannzhang.aigit.config.ApiKeySettings;
import com.yohannzhang.aigit.constant.Constants;

/**
 * PromptUtil
 *
 * @author hmydk
 */
public class PromptUtil {

    public static final String DEFAULT_PROMPT_1 = getDefaultPrompt();
    public static final String DEFAULT_PROMPT_2 = getPrompt3();
    public static final String DEFAULT_PROMPT_3 = getPrompt4();

    /**
     * 上次输出不合规时的追加提示，用于让模型按分隔符格式重新输出
     */
    public static final String RETRY_HINT = "\n\n你上一次的输出不符合要求。请严格遵守：最终提交信息必须且只能放在 "
            + "<commit> 与 </commit> 之间，标签内只有一行且以类型前缀（feat:/fix:/docs:/style:/refactor:/perf:/test:/chore:）"
            + "开头，标签外不要重复输出提交信息。请重新输出：";

    public static String constructPrompt(String diff) {
        String promptContent = "";

        // get prompt content
        ApiKeySettings settings = ApiKeySettings.getInstance();
        if (Constants.PROJECT_PROMPT.equals(settings.getPromptType())) {
            promptContent = FileUtil.loadProjectPrompt();
        } else {
            promptContent = settings.getCustomPrompt().getPrompt();
        }

        // check prompt content
        if (!promptContent.contains("{diff}")) {
            throw new IllegalArgumentException("The prompt file must contain the placeholder {diff}.");
        }
        if (!promptContent.contains("{language}")) {
            throw new IllegalArgumentException("The prompt file must contain the placeholder {language}.");
        }

        // replace placeholder
        promptContent = promptContent.replace("{diff}", diff);
        String commitLanguage = settings.getCommitLanguage();
        promptContent = promptContent.replace("{language}", commitLanguage);
        // 追加硬约束：用户自定义提示词无法保证模型稳定遵守输出格式与语言
        promptContent = promptContent + buildOutputConstraint(commitLanguage);
        return promptContent;
    }

    /**
     * 追加输出约束，拼在用户提示词末尾，优先级高于用户自身的措辞
     */
    private static String buildOutputConstraint(String commitLanguage) {
        StringBuilder constraint = new StringBuilder();
        constraint.append("\n\nAdditional constraints (higher priority than all requirements above):\n");
        constraint.append("1. Wrap the final commit message in <commit> and </commit> tags. ");
        constraint.append("Only the content between the tags is used; keep everything else (reasoning, drafts, examples) outside or omit it.\n");
        constraint.append("2. Output exactly one single line inside the tags: the commit subject only (type + short description). ");
        constraint.append("Do not output a body, bullet points, blank lines, footers, or any extra labels.\n");
        constraint.append("3. Output only the final commit message. Do not output reasoning, analysis, drafts, ");
        constraint.append("self-evaluation, or any explanatory sentences.\n");
        constraint.append("4. Do not output labels such as \"Body:\", \"Description:\", \"Commit Message:\", ");
        constraint.append("and do not restate the requirements or the examples above.\n");
        constraint.append("5. The commit message must be written in ").append(commitLanguage)
                .append("; only the type keyword (feat/fix/docs/style/refactor/perf/test/chore) stays in English.\n");
        if (commitLanguage != null && (commitLanguage.toLowerCase().contains("chinese")
                || commitLanguage.contains("中文"))) {
            constraint.append("6. 该行必须使用简体中文，禁止输出英文句子。\n");
        }
        return constraint.toString();
    }

    private static String getPrompt4() {
        return """
                You are a Git commit message generation expert. Please analyze the following code changes and generate a clear, standardized commit message in {language}.
                
                Code changes:
                {diff}
                
                Requirements for the commit message:
                1. First line should start with one of these types:
                   feat: (new feature)
                   fix: (bug fix)
                   docs: (documentation)
                   style: (formatting)
                   refactor: (code refactoring)
                   perf: (performance)
                   test: (testing)
                   chore: (maintenance)
                
                2. First line should be no longer than 72 characters
                
                3. After the first line, leave one blank line and provide detailed explanation if needed:
                   - Why was this change necessary?
                   - How does it address the issue?
                   - Any breaking changes?
                
                4. Use present tense
                
                Please output only the commit message, without any additional explanations.
                """;
    }

    private static String getDefaultPrompt() {
        return """
                你是一个Git提交信息生成专家。请分析以下代码变更并生成清晰、标准化的提交信息（{language}）。
                
                代码变更：
                {diff}
                
                提交信息要求：
                1. 首行必须以以下类型开头：
                   feat:（新功能）
                   fix:（修复缺陷）
                   docs:（文档）
                   style:（格式调整）
                   refactor:（代码重构）
                   perf:（性能优化）
                   test:（测试）
                   chore:（维护）
                2. 首行长度不得超过72个字符。
                3. 如需详细说明，请说明：
                   - 此变更为何必要？
                   - 如何解决问题？
                   - 是否有破坏性变更？
                4. 使用现在时态。
                5. 请仅输出提交信息，不包含其他内容。
                6. commit message 中须在最后标注 【AI辅助】*。

                示例（Java）：
                fix: 修复用户登录时的空指针异常

                此变更解决了在用户未提供密码时抛出的NullPointerException。
                通过在验证逻辑中添加空值检查，确保系统在异常输入下仍能正常运行。

                【AI辅助】*
                """;
    }

    private static String getPrompt3() {
        return """
                 Generate a concise yet detailed git commit message using the following format and information:
                
                 <type>(<scope>): <subject>
                
                 <body>
                
                 <footer>
                
                 Use the following placeholders in your analysis:
                 - diff begin ：
                 {diff}
                 - diff end.
                
                 Guidelines:
                
                 1. <type>: Commit type (required)
                    - Use standard types: feat, fix, docs, style, refactor, perf, test, chore
                
                 2. <scope>: Area of impact (required)
                    - Briefly mention the specific component or module affected
                
                 3. <subject>: Short description (required)
                    - Summarize the main change in one sentence (max 50 characters)
                    - Use the imperative mood, e.g., "add" not "added" or "adds"
                    - Don't capitalize the first letter
                    - No period at the end
                
                 4. <body>: Detailed description (required)
                    - Explain the motivation for the change
                    - Describe the key modifications (max 3 bullet points)
                    - Mention any important technical details
                    - Use the imperative mood
                
                 5. <footer>: (optional)
                    - Note any breaking changes
                    - Reference related issues or PRs
                
                 Example:
                
                 feat(user-auth): implement two-factor authentication
                
                 • Add QR code generation for 2FA setup
                 • Integrate Google Authenticator API
                 • Update user settings for 2FA options
                
                 Notes:
                 - Keep the entire message under 300 characters
                 - Focus on what and why, not how
                 - Summarize diff to highlight key changes; don't include raw diff output
                
                Note: The whole result should be given in {language} and the final result must not contain ‘```’
                """;
    }
}
