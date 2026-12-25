package com.yohannzhang.aigit.action;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.Presentation;
import com.intellij.openapi.actionSystem.impl.ActionButton;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.IconLoader;
import com.intellij.openapi.vcs.FilePath;
import com.intellij.openapi.vcs.VcsDataKeys;
import com.intellij.openapi.vcs.changes.Change;
import com.intellij.openapi.vcs.ui.CommitMessage;
import com.intellij.vcs.commit.AbstractCommitWorkflowHandler;
import com.yohannzhang.aigit.config.PromptSettings;
import com.yohannzhang.aigit.constant.Constants;
import com.yohannzhang.aigit.service.CommitMessageService;
import com.yohannzhang.aigit.util.GItCommitUtil;
import com.yohannzhang.aigit.util.IdeaDialogUtil;
import com.yohannzhang.aigit.util.PromptUtil;
import git4idea.GitLocalBranch;
import git4idea.repo.GitRepository;
import git4idea.repo.GitRepositoryManager;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Action 类，用于生成 Git commit 消息
 * 继承自 AnAction 以集成到 IDEA 的操作系统中
 */
public class GenerateCommitMessageAction extends AnAction {
    private static final Logger LOG = Logger.getInstance(GenerateCommitMessageAction.class);
    private static final String DEFAULT_TEXT = "Generate AI Commit Message";
    private static final String PROCESSING_TEXT = "Stop Generation";
    private static final String AI_ASSIST_SUFFIX = "【AI辅助】";
    // 格式不合格时的最大重试次数（总请求次数 = MAX_RETRY + 1），控制重试次数
    private static final int MAX_RETRY = 1;
    private static final String COMMIT_OPEN_TAG = "<commit>";
    // 模型被要求把最终提交信息放在 <commit>...</commit> 之间
    private static final Pattern COMMIT_BLOCK_PATTERN = Pattern.compile("<commit>([\\s\\S]*?)</commit>");
    // 合法提交信息首行：可选单号前缀 + 类型(可选 scope): 非空标题
    private static final Pattern VALID_COMMIT_PATTERN = Pattern.compile(
            "(?i)^\\s*(?:[A-Za-z][A-Za-z0-9]*[-_]\\d+[:：]?\\s*)?"
                    + "(?:feat|fix|docs|style|refactor|perf|test|chore)(?:\\([^)]*\\))?!?:\\s*\\S");
    private static final Pattern COMMIT_TYPE_PREFIX_PATTERN = Pattern.compile(
            "(?i)^(\\s*(?:[A-Za-z][A-Za-z0-9]*[-_]\\d+[:：]?\\s*)?)(feat|fix|docs|style|refactor|perf|test|chore)");
    // AI 标记只按行尾/独立行识别，避免误伤 "支持AI辅助" 这类正常描述
    private static final Pattern AI_FOOTER_ONLY_LINE_PATTERN = Pattern.compile(
            "(?i)^[\\s\\-*•·>#]*(?:[【\\[]?\\s*AI\\s*辅助\\s*[】\\]]?|generated\\s+by\\s+ai|ai-generated)[\\s*＊]*$");
    private static final Pattern AI_FOOTER_SUFFIX_PATTERN = Pattern.compile(
            "(?i)(?:\\s*[【\\[]\\s*AI\\s*辅助\\s*[】\\]]|\\s+AI\\s*辅助\\s*[*＊])[\\s*＊]*$");
    private volatile boolean isProcessing = false;
    private final AtomicReference<ProgressIndicator> currentIndicator = new AtomicReference<>();
    private final AtomicReference<CommitMessage> currentCommitMessage = new AtomicReference<>();
    
    // 定义默认图标和处理中图标
    private static final Icon DEFAULT_ICON = IconLoader.getIcon("/icons/git-commit-logo.svg", GenerateCommitMessageAction.class);
    private static final Icon PROCESSING_ICON = AllIcons.Actions.StopRefresh;

    public GenerateCommitMessageAction() {
        super(DEFAULT_TEXT, "Generate commit message using AI", DEFAULT_ICON);
    }

    /**
     * 获取CommitMessage对象
     */
    private CommitMessage getCommitMessage(AnActionEvent e) {
        CommitMessage commitMessage = (CommitMessage) e.getData(VcsDataKeys.COMMIT_MESSAGE_CONTROL);

        return commitMessage;
    }

    private void updateButtonUI(AnActionEvent e) {
        if (e.getInputEvent() != null && e.getInputEvent().getSource() instanceof ActionButton) {
            SwingUtilities.invokeLater(() -> {
                ActionButton button = (ActionButton) e.getInputEvent().getSource();
                button.repaint();
                button.updateUI();
            });
        }

    }

    private void setProcessingState(AnActionEvent e, boolean processing) {
        isProcessing = processing;
        ApplicationManager.getApplication().invokeLater(() -> {
            // 更新事件的presentation
            Presentation presentation = e.getPresentation();
            presentation.setDescription(processing ? PROCESSING_TEXT : DEFAULT_TEXT);
            presentation.setText(processing ? PROCESSING_TEXT : DEFAULT_TEXT);
            presentation.setIcon(processing ? PROCESSING_ICON : DEFAULT_ICON);
            presentation.setEnabled(true);

            // 更新模板presentation
            Presentation templatePresentation = getTemplatePresentation();
            templatePresentation.setDescription(processing ? PROCESSING_TEXT : DEFAULT_TEXT);
            templatePresentation.setText(processing ? PROCESSING_TEXT : DEFAULT_TEXT);
            templatePresentation.setIcon(processing ? PROCESSING_ICON : DEFAULT_ICON);
            templatePresentation.setEnabled(true);

            updateButtonUI(e);
        });
    }

    private void restoreButtonState(AnActionEvent e, boolean clearOutput) {
        ApplicationManager.getApplication().invokeLater(() -> {
            isProcessing = false;
            currentIndicator.set(null);

            // 如果需要清空输出
            if (clearOutput && currentCommitMessage.get() != null) {
                currentCommitMessage.get().setCommitMessage("");
            }
            currentCommitMessage.set(null);

            // 更新事件的presentation
            Presentation presentation = e.getPresentation();
            presentation.setDescription(DEFAULT_TEXT);
            presentation.setText(DEFAULT_TEXT);
            presentation.setIcon(DEFAULT_ICON);
            presentation.setEnabled(true);

            // 更新模板presentation
            Presentation templatePresentation = getTemplatePresentation();
            templatePresentation.setDescription(DEFAULT_TEXT);
            templatePresentation.setText(DEFAULT_TEXT);
            templatePresentation.setIcon(DEFAULT_ICON);
            templatePresentation.setEnabled(true);

            // 触发 update 方法刷新整体状态
            GenerateCommitMessageAction.this.update(e);

            // 额外的UI更新以确保图标恢复
            SwingUtilities.invokeLater(() -> {
                if (e.getPresentation().getIcon() != DEFAULT_ICON) {
                    GenerateCommitMessageAction.this.update(e); // 再次触发更新
                    updateButtonUI(e);
                }
            });
        });
    }

    @Override
    public void update(@NotNull AnActionEvent e) {
        // 在action执行前更新状态
        Project project = e.getProject();
        Presentation presentation = e.getPresentation();
        presentation.setEnabled(project != null);
        presentation.setText(isProcessing ? PROCESSING_TEXT : DEFAULT_TEXT);
        presentation.setIcon(isProcessing ? PROCESSING_ICON : DEFAULT_ICON);
    }

    public void actionPerformed(@NotNull AnActionEvent e) {
        Project project = e.getProject();
        if (project == null) {
            return;
        }

        // 如果正在处理中，则取消当前操作
        if (isProcessing) {
            ProgressIndicator indicator = currentIndicator.get();
            if (indicator != null) {
                indicator.cancel();
                // 立即恢复按钮状态，并清空输出
                restoreButtonState(e, true);
            }
            return;
        }

        // 设置按钮为处理中状态
        setProcessingState(e, true);

        try {
            String basePath = project.getBasePath();
            Path workingDir = basePath == null ? Paths.get(".") : Paths.get(basePath);
            CommitMessageService commitMessageService = new CommitMessageService(workingDir);

            AbstractCommitWorkflowHandler<?, ?> commitWorkflowHandler = (AbstractCommitWorkflowHandler<?, ?>) e.getData(
                    VcsDataKeys.COMMIT_WORKFLOW_HANDLER);
            if (commitWorkflowHandler == null) {
                IdeaDialogUtil.handleNoChangesSelected(project);
                restoreButtonState(e, false);
                return;
            }

            GitRepositoryManager gitRepositoryManager = GitRepositoryManager.getInstance(project);
            List<GitRepository> repositories = gitRepositoryManager.getRepositories();
            if (repositories.isEmpty()) {
                IdeaDialogUtil.showWarning(project, "No Git repository found.", "Git Repository Missing");
                restoreButtonState(e, false);
                return;
            }
            GitLocalBranch branch = repositories.get(0).getCurrentBranch();
            if (branch == null) {
                IdeaDialogUtil.showWarning(project, "Current branch is null.", "Git Branch Error");
                restoreButtonState(e, false);
                return;
            }

            CommitMessage commitMessage = getCommitMessage(e);

            List<Change> includedChanges = new ArrayList<>(commitWorkflowHandler.getUi().getIncludedChanges());
            List<FilePath> includedUnversionedFiles = new ArrayList<>(commitWorkflowHandler.getUi().getIncludedUnversionedFiles());

            if (includedChanges.isEmpty() && includedUnversionedFiles.isEmpty()) {
                commitMessage.setCommitMessage(Constants.NO_FILE_SELECTED);
                restoreButtonState(e, false);
                return;
            }

            commitMessage.setCommitMessage("");
            currentCommitMessage.set(commitMessage);
            String branchName = branch.getName();
            if (branchName == null) {
                branchName = "unknown";
            }
            final String finalBranchName = branchName;
            commitMessage.setCommitMessage(branchName + ":" + Constants.GENERATING_COMMIT_MESSAGE);

            boolean singleLineOutput = PromptSettings.getInstance().isDefaultTemplate(workingDir);
            ProgressManager.getInstance().run(new Task.Backgroundable(project, Constants.TASK_TITLE, true) {
                @Override
                public void run(@NotNull ProgressIndicator indicator) {
                    currentIndicator.set(indicator);

                    try {
                        if (!commitMessageService.isDshAvailable()) {
                            ApplicationManager.getApplication().invokeLater(() -> {
                                IdeaDialogUtil.handleDshNotFound(project);
                                restoreButtonState(e, false);
                            });
                            return;
                        }

                        if (indicator.isCanceled()) {
                            ApplicationManager.getApplication().invokeLater(() -> restoreButtonState(e, true));
                            return;
                        }

                        // 新版 IDEA 禁止在 EDT 上读取 VCS 旧版本内容，diff 必须在后台线程计算
                        String diff = GItCommitUtil.computeDiff(includedChanges, includedUnversionedFiles, project);
                        LOG.info("提交信息生成: 模板=" + (singleLineOutput ? "默认" : "自定义")
                                + ", 变更=" + includedChanges.size()
                                + ", 未跟踪=" + includedUnversionedFiles.size()
                                + ", diff 长度=" + diff.length());

                        if (indicator.isCanceled()) {
                            ApplicationManager.getApplication().invokeLater(() -> restoreButtonState(e, true));
                            return;
                        }

                        // 模型一次性返回完整结果，统一截取；格式不合规则追加提示重试
                        String generated = generateBlocking(commitMessageService, diff, indicator, singleLineOutput);
                        LOG.info("提交信息生成结果: " + preview(generated));

                        if (indicator.isCanceled()) {
                            ApplicationManager.getApplication().invokeLater(() -> restoreButtonState(e, true));
                            return;
                        }

                        ApplicationManager.getApplication().invokeLater(() -> {
                            commitMessage.setCommitMessage(finalBranchName + ":" + buildFinalMessage(generated, singleLineOutput));
                            restoreButtonState(e, false);
                            // 强制更新UI
                            SwingUtilities.invokeLater(() -> {
                                if (e.getPresentation().getIcon() != DEFAULT_ICON) {
                                    e.getPresentation().setIcon(DEFAULT_ICON);
                                    updateButtonUI(e);
                                }
                            });
                        });
                    } catch (IllegalArgumentException ex) {
                        ApplicationManager.getApplication().invokeLater(() -> {
                            IdeaDialogUtil.showWarning(project, ex.getMessage() + "\n ----Please check your module config.",
                                    "AI Commit Message Warning");
                            restoreButtonState(e, true);
                        });
                    } catch (Exception ex) {
                        boolean cancelled = indicator.isCanceled();
                        ApplicationManager.getApplication().invokeLater(() -> {
                            if (!cancelled) {
                                IdeaDialogUtil.showError(project,
                                        "Error generating commit message: " + ex.getMessage(), "Error");
                            }
                            restoreButtonState(e, true);
                            // 强制更新UI
                            SwingUtilities.invokeLater(() -> {
                                if (e.getPresentation().getIcon() != DEFAULT_ICON) {
                                    e.getPresentation().setIcon(DEFAULT_ICON);
                                    updateButtonUI(e);
                                }
                            });
                        });
                    }
                }
            });
        } catch (Exception ex) {
            restoreButtonState(e, false);
            IdeaDialogUtil.showError(project, "Error: " + ex.getMessage(), "Error");
        }
    }

    /**
     * 调用模型生成提交信息（优先直连，失败回退 dsh headless），格式不合格时追加提示重试
     */
    private String generateBlocking(CommitMessageService service, String diff, ProgressIndicator indicator,
                                    boolean singleLineOutput) throws Exception {
        String lastResponse = "";
        for (int attempt = 0; attempt <= MAX_RETRY && !indicator.isCanceled(); attempt++) {
            String response = service.generateCommitMessage(diff,
                    attempt == 0 ? null : PromptUtil.RETRY_HINT, indicator);
            lastResponse = response == null ? "" : response;
            String extracted = extractCommitMessage(response, singleLineOutput);
            if (isValidCommitMessage(extracted)) {
                return extracted;
            }
            LOG.info("提交信息格式校验未通过: attempt=" + (attempt + 1)
                    + ", 原始返回=" + preview(lastResponse));
        }
        if (indicator.isCanceled()) {
            return "";
        }
        LOG.warn("模型未返回合法提交信息: " + preview(lastResponse));
        throw new IOException("模型未返回合法的提交信息（首行需为 feat:/fix:/docs: 等类型前缀）。"
                + "请检查 dsh 模型配置或日志，原始返回：" + preview(lastResponse));
    }

    private String buildFinalMessage(String content, boolean singleLineOutput) {
        if (content == null) {
            return "";
        }
        String cleaned = cleanCommitText(content);
        String message = singleLineOutput ? extractCommitSubject(cleaned) : trimToCommitStart(cleaned);
        if (message.isEmpty()) {
            message = cleaned.trim();
        }
        return appendAiAssistSuffix(message, singleLineOutput);
    }

    /**
     * 统一追加 AI 标识：先清掉模型自带的各种 AI 标记，再只追加一次，避免缺失或重复
     */
    private String appendAiAssistSuffix(String message, boolean singleLineOutput) {
        if (message == null || message.isBlank()) {
            return "";
        }
        String normalized = message;
        String previous;
        do {
            previous = normalized;
            normalized = stripAiFooter(normalized).trim();
        } while (!normalized.equals(previous));
        if (normalized.isEmpty()) {
            return "";
        }
        if (!singleLineOutput && normalized.contains("\n")) {
            return normalized + "\n\n" + AI_ASSIST_SUFFIX;
        }
        return normalized + AI_ASSIST_SUFFIX;
    }

    private String preview(String text) {
        if (text == null) {
            return "";
        }
        String single = text.replaceAll("\\s+", " ").trim();
        return single.length() <= 200 ? single : single.substring(0, 200) + "...";
    }

    /**
     * 从模型返回中提取提交信息：
     * 1. 优先取 <commit>...</commit> 之间的内容（提示词要求模型把最终答案放在这对标签内）；
     * 2. 只有开标签时，取最后一个开标签之后的内容；
     * 3. 完全没有标签时退回全文，交给清洗链兜底。
     * 多个标签块时优先返回格式校验通过的块；默认模板只保留单行标题，自定义模板保留正文等格式。
     */
    private String extractCommitMessage(String content, boolean singleLineOutput) {
        if (content == null) {
            return "";
        }

        String normalized = content.replace("\r\n", "\n").replace('\r', '\n');

        List<String> candidates = new ArrayList<>();
        Matcher blockMatcher = COMMIT_BLOCK_PATTERN.matcher(normalized);
        while (blockMatcher.find()) {
            candidates.add(blockMatcher.group(1));
        }
        if (candidates.isEmpty()) {
            int openIndex = normalized.lastIndexOf(COMMIT_OPEN_TAG);
            candidates.add(openIndex >= 0
                    ? normalized.substring(openIndex + COMMIT_OPEN_TAG.length())
                    : normalized);
        }

        String fallback = "";
        for (String candidate : candidates) {
            String cleaned = cleanCommitText(candidate);
            String message = singleLineOutput ? extractCommitSubject(cleaned) : trimToCommitStart(cleaned);
            if (message.isEmpty()) {
                continue;
            }
            if (fallback.isEmpty()) {
                fallback = message;
            }
            if (isValidCommitMessage(message)) {
                return message;
            }
        }
        return fallback;
    }

    /**
     * 校验是否为合法提交信息：首行必须是「类型: + 非空标题」
     */
    private boolean isValidCommitMessage(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        String firstLine = message.strip().split("\n")[0];
        return VALID_COMMIT_PATTERN.matcher(firstLine).find();
    }

    /**
     * 关键字清洗链：去掉思考过程、标记行、代码围栏、AI 页脚、正文标签等
     */
    private String cleanCommitText(String content) {
        String normalized = content.replace("\r\n", "\n").replace('\r', '\n');
        // 去掉模型的思考过程（含未闭合的 </think> 之前的推理文本）
        normalized = stripThinking(normalized).trim();

        int markerIndex = findLastMarkerIndex(normalized);
        if (markerIndex >= 0) {
            int lineEnd = normalized.indexOf('\n', markerIndex);
            normalized = lineEnd >= 0 ? normalized.substring(lineEnd + 1).trim() : "";
        }

        normalized = stripCodeFence(normalized);
        normalized = stripAiFooter(normalized);
        // 去掉模型自加的正文标签，如 "Body: xxx"
        normalized = stripBodyLabels(normalized);
        // 压缩多余空行
        normalized = normalized.replaceAll("\n{3,}", "\n\n");
        return normalized.trim();
    }

    /**
     * 从清洗后的文本中只挑一行提交标题，丢弃正文、解释和多余空行。
     * 中文输出时优先选含中文的类型行，避免模型先写英文草稿再改写时取到英文草稿。
     */
    private String extractCommitSubject(String content) {
        if (content == null || content.isBlank()) {
            return "";
        }
        String[] lines = content.split("\n");
        boolean preferChinese = preferChineseOutput();
        String firstValid = null;
        for (String raw : lines) {
            String line = sanitizeSubjectLine(raw);
            if (line.isEmpty()) {
                continue;
            }
            if (!VALID_COMMIT_PATTERN.matcher(line).find()) {
                continue;
            }
            if (firstValid == null) {
                firstValid = line;
            }
            if (!preferChinese || containsChinese(line)) {
                return line;
            }
        }
        return firstValid != null ? firstValid : "";
    }

    /**
     * 自定义模板时保留正文：从第一条合法提交标题开始截取，清理标题前的说明文字，后续正文原样保留
     */
    private String trimToCommitStart(String content) {
        if (content == null || content.isBlank()) {
            return "";
        }
        String[] lines = content.split("\n", -1);
        boolean preferChinese = preferChineseOutput();
        int firstValid = -1;
        int chineseValid = -1;
        String firstValidLine = null;
        String chineseValidLine = null;
        for (int i = 0; i < lines.length; i++) {
            String line = sanitizeSubjectLine(lines[i]);
            if (!VALID_COMMIT_PATTERN.matcher(line).find()) {
                continue;
            }
            if (firstValid < 0) {
                firstValid = i;
                firstValidLine = line;
            }
            if (preferChinese && containsChinese(line)) {
                chineseValid = i;
                chineseValidLine = line;
                break;
            }
        }
        int start = chineseValid >= 0 ? chineseValid : firstValid;
        if (start < 0) {
            return "";
        }
        StringBuilder result = new StringBuilder(chineseValid >= 0 ? chineseValidLine : firstValidLine);
        for (int i = start + 1; i < lines.length; i++) {
            result.append('\n').append(lines[i].replaceAll("\\s+$", ""));
        }
        return result.toString().trim();
    }

    /**
     * 去掉单行两端的 Markdown 标记、引号、列表符号、标签前缀等，再统一类型大小写
     */
    private String sanitizeSubjectLine(String raw) {
        String line = raw == null ? "" : raw.trim();
        if (line.isEmpty()) {
            return "";
        }
        line = line.replaceFirst("^[>•·]+\\s*", "");
        line = line.replaceFirst("^[-*+]\\s+", "");
        line = line.replaceFirst("^\\d+[.)、]\\s*", "");
        line = stripSurroundingFormatting(line);
        line = line.replaceFirst("(?i)^(?:最终提交信息|最终\\s*commit\\s*message|commit\\s*message|提交信息|提交说明)\\s*[:：]\\s*", "");
        line = stripFooterPrefixAndSuffix(line);
        line = line.replaceFirst("^\\*\\*([^*]+?)\\*\\*\\s*", "$1 ");
        line = line.replaceFirst("^`([^`]+?)`\\s*", "$1 ");
        line = line.replaceAll("\\s+", " ").trim();
        return normalizeCommitType(line);
    }

    private String stripSurroundingFormatting(String line) {
        String result = line.trim();
        boolean changed = true;
        while (changed && result.length() >= 2) {
            changed = false;
            String next = result;
            if (result.startsWith("**") && result.endsWith("**") && result.length() > 4) {
                next = result.substring(2, result.length() - 2);
            } else if (result.startsWith("__") && result.endsWith("__") && result.length() > 4) {
                next = result.substring(2, result.length() - 2);
            } else if (result.startsWith("`") && result.endsWith("`") && result.length() > 2) {
                next = result.substring(1, result.length() - 1);
            } else if (result.startsWith("\"") && result.endsWith("\"") && result.length() > 2) {
                next = result.substring(1, result.length() - 1);
            } else if (result.startsWith("“") && result.endsWith("”") && result.length() > 2) {
                next = result.substring(1, result.length() - 1);
            } else if (result.startsWith("'") && result.endsWith("'") && result.length() > 2) {
                next = result.substring(1, result.length() - 1);
            }
            next = next.trim();
            if (!next.equals(result)) {
                result = next;
                changed = true;
            }
        }
        return result;
    }

    private String stripAiFooter(String content) {
        StringBuilder kept = new StringBuilder();
        for (String line : content.split("\n", -1)) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && AI_FOOTER_ONLY_LINE_PATTERN.matcher(trimmed).matches()) {
                continue;
            }
            kept.append(stripFooterPrefixAndSuffix(line)).append('\n');
        }
        return kept.toString().trim();
    }

    private String stripFooterPrefixAndSuffix(String line) {
        String result = line.trim();
        boolean changed = true;
        while (changed && !result.isEmpty()) {
            changed = false;
            String next = result.replaceFirst(
                    "(?i)^(?:[【\\[]\\s*AI\\s*辅助\\s*[】\\]]|AI\\s*辅助\\s*[*＊:：])\\s*[:：]?\\s*", "").trim();
            if (!next.equals(result)) {
                result = next;
                changed = true;
            }
            Matcher suffix = AI_FOOTER_SUFFIX_PATTERN.matcher(result);
            if (suffix.find()) {
                result = result.substring(0, suffix.start()).trim();
                changed = true;
            }
        }
        return result.trim();
    }

    private String normalizeCommitType(String line) {
        Matcher matcher = COMMIT_TYPE_PREFIX_PATTERN.matcher(line);
        if (!matcher.find()) {
            return line;
        }
        return line.substring(0, matcher.start(2))
                + matcher.group(2).toLowerCase(Locale.ROOT)
                + line.substring(matcher.end(2));
    }

    /**
     * 去掉行首的正文标签，如 "Body: xxx"、"说明：xxx"，只保留内容
     */
    private String stripBodyLabels(String content) {
        if (content.isEmpty()) {
            return content;
        }
        Pattern labelPattern = Pattern.compile(
                "(?i)^\\s*(body|description|details|summary|说明|正文|描述|提交说明)\\s*[:：]\\s*");
        String[] lines = content.split("\n");
        List<String> result = new ArrayList<>();
        for (String raw : lines) {
            String line = labelPattern.matcher(raw).replaceFirst("");
            if (line.trim().isEmpty() && result.isEmpty()) {
                continue;
            }
            result.add(line.replaceAll("\\s+$", ""));
        }
        return String.join("\n", result);
    }

    /**
     * 去掉 think 标签及其内容，以及最后一个闭合标签之前的全部推理文本
     */
    private String stripThinking(String content) {
        String result = content.replaceAll("(?is)<think(?:ing)?>.*?</think(?:ing)?>", "");
        result = result.replaceAll("(?is)^.*</think(?:ing)?>\\s*", "");
        return result;
    }

    private boolean preferChineseOutput() {
        return PromptUtil.isChinese(PromptUtil.currentLanguage());
    }

    private boolean containsChinese(String text) {
        return text.codePoints().anyMatch(cp -> cp >= 0x4E00 && cp <= 0x9FFF);
    }

    /**
     * 只把「行首」出现的标记当作标记行。
     * 原实现用全文 lastIndexOf，正文里出现 "This commit message is ..." 这类英文句子时
     * 会被误判成标记，从而把真正的提交信息切掉，只剩半句英文。
     */
    private int findLastMarkerIndex(String content) {
        String[] markers = {
                "最终提交信息",
                "最终 commit message",
                "最终commit message",
                "final commit message",
                "commit message"
        };

        String[] lines = content.split("\n", -1);
        int lastIndex = -1;
        int offset = 0;
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim().replaceFirst("^[#>*\\-\\s]+", "");
            String lowerLine = trimmed.toLowerCase();
            for (String marker : markers) {
                if (lowerLine.startsWith(marker) && hasContentAfter(lines, i)) {
                    lastIndex = offset;
                    break;
                }
            }
            offset += lines[i].length() + 1;
        }
        return lastIndex;
    }

    private boolean hasContentAfter(String[] lines, int index) {
        for (int i = index + 1; i < lines.length; i++) {
            if (!lines[i].trim().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private String stripCodeFence(String content) {
        String result = content.trim();
        if (!result.startsWith("```")) {
            return result;
        }

        int firstLineEnd = result.indexOf('\n');
        if (firstLineEnd < 0) {
            return "";
        }

        result = result.substring(firstLineEnd + 1);
        int lastFenceIndex = result.lastIndexOf("```");
        if (lastFenceIndex >= 0) {
            result = result.substring(0, lastFenceIndex);
        }
        return result.trim();
    }
}
