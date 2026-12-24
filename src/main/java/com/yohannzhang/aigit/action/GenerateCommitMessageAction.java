package com.yohannzhang.aigit.action;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.Presentation;
import com.intellij.openapi.actionSystem.impl.ActionButton;
import com.intellij.openapi.application.ApplicationManager;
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
import com.yohannzhang.aigit.config.ApiKeySettings;
import com.yohannzhang.aigit.constant.Constants;
import com.yohannzhang.aigit.service.CommitMessageService;
import com.yohannzhang.aigit.util.GItCommitUtil;
import com.yohannzhang.aigit.util.IdeaDialogUtil;
import com.yohannzhang.aigit.util.PromptUtil;
import git4idea.GitLocalBranch;
import git4idea.repo.GitRepository;
import git4idea.repo.GitRepositoryChangeListener;
import git4idea.repo.GitRepositoryManager;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Action 类，用于生成 Git commit 消息
 * 继承自 AnAction 以集成到 IDEA 的操作系统中
 */
public class GenerateCommitMessageAction extends AnAction {
    private static final String DEFAULT_TEXT = "Generate AI Commit Message";
    private static final String PROCESSING_TEXT = "Stop Generation";
    // 格式不合格时的最大重试次数（总请求次数 = MAX_RETRY + 1）
    private static final int MAX_RETRY = 2;
    private static final String CANCELLED_MESSAGE = "Generation cancelled by user";
    private static final String COMMIT_OPEN_TAG = "<commit>";
    // 模型被要求把最终提交信息放在 <commit>...</commit> 之间
    private static final Pattern COMMIT_BLOCK_PATTERN = Pattern.compile("<commit>([\\s\\S]*?)</commit>");
    // 合法提交信息首行：类型(可选 scope): 非空标题
    private static final Pattern VALID_COMMIT_PATTERN = Pattern.compile(
            "^\\s*(?:feat|fix|docs|style|refactor|perf|test|chore)(?:\\([^)]*\\))?!?:\\s*\\S");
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
            CommitMessageService commitMessageService = new CommitMessageService();

            if (!commitMessageService.checkNecessaryModuleConfigIsRight()) {
                IdeaDialogUtil.handleModuleNecessaryConfigIsWrong(project);
                restoreButtonState(e, false);
                return;
            }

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

            // 清空commit message
            commitMessage.setCommitMessage("");

            List<Change> includedChanges = commitWorkflowHandler.getUi().getIncludedChanges();
            List<FilePath> includedUnversionedFiles = commitWorkflowHandler.getUi().getIncludedUnversionedFiles();

            if (includedChanges.isEmpty() && includedUnversionedFiles.isEmpty()) {
                commitMessage.setCommitMessage(Constants.NO_FILE_SELECTED);
                restoreButtonState(e, false);
                return;
            }

            String branchName = branch.getName();
            if (branchName == null) {
                branchName = "unknown";
            }
            commitMessage.setCommitMessage("");
            currentCommitMessage.set(commitMessage);
            commitMessage.setCommitMessage(branchName + ":" + Constants.GENERATING_COMMIT_MESSAGE);

            String diff = GItCommitUtil.computeDiff(includedChanges, includedUnversionedFiles, project);

            String finalBranchName = branchName;
            ProgressManager.getInstance().run(new Task.Backgroundable(project, Constants.TASK_TITLE, true) {
                @Override
                public void run(@NotNull ProgressIndicator indicator) {
                    currentIndicator.set(indicator);
                    
                    try {
                        // 流式与非流式都先拿到全部输出，再统一截取；格式不合规则追加提示重试
                        String generated = commitMessageService.generateByStream()
                                ? generateStreaming(commitMessageService, diff, indicator)
                                : generateBlocking(commitMessageService, diff, indicator);

                        if (indicator.isCanceled()) {
                            ApplicationManager.getApplication().invokeLater(() -> restoreButtonState(e, true));
                            return;
                        }

                        ApplicationManager.getApplication().invokeLater(() -> {
                            commitMessage.setCommitMessage(buildFinalMessage(finalBranchName, generated));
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
                            restoreButtonState(e, false);
                        });
                    } catch (Exception ex) {
                        if (!(ex instanceof RuntimeException && CANCELLED_MESSAGE.equals(ex.getMessage()))) {
                            ApplicationManager.getApplication().invokeLater(() -> {
                                IdeaDialogUtil.showError(project, "Error generating commit message: " + ex.getMessage(), "Error");
                                restoreButtonState(e, false);
                                // 强制更新UI
                                SwingUtilities.invokeLater(() -> {
                                    if (e.getPresentation().getIcon() != DEFAULT_ICON) {
                                        e.getPresentation().setIcon(DEFAULT_ICON);
                                        updateButtonUI(e);
                                    }
                                });
                            });
                        } else {
                            ApplicationManager.getApplication().invokeLater(() -> {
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
                }
            });
        } catch (Exception ex) {
            restoreButtonState(e, false);
            IdeaDialogUtil.showError(project, "Error: " + ex.getMessage(), "Error");
        }
    }

    /**
     * 流式生成：流式过程中只在内存拼接，不刷新面板，等清洗校验完成后再一次性写入
     */
    private String generateStreaming(CommitMessageService service, String diff, ProgressIndicator indicator) throws Exception {
        String extracted = "";
        for (int attempt = 0; attempt <= MAX_RETRY && !indicator.isCanceled(); attempt++) {
            StringBuilder rawOutput = new StringBuilder();
            AtomicBoolean completed = new AtomicBoolean(false);
            AtomicReference<Throwable> failure = new AtomicReference<>();

            service.generateCommitMessageStream(diff, attempt == 0 ? null : PromptUtil.RETRY_HINT,
                    token -> {
                        if (indicator.isCanceled()) {
                            throw new RuntimeException(CANCELLED_MESSAGE);
                        }
                        // 在回调线程内拼接，保证流结束时拿到的始终是完整输出
                        synchronized (rawOutput) {
                            rawOutput.append(token);
                        }
                    },
                    error -> {
                        failure.set(error);
                        completed.set(true);
                    },
                    () -> completed.set(true));

            while (!completed.get() && !indicator.isCanceled()) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }

            if (indicator.isCanceled()) {
                return "";
            }
            Throwable error = failure.get();
            if (error != null) {
                throw new RuntimeException(error.getMessage() == null ? error.toString() : error.getMessage());
            }

            String rawText;
            synchronized (rawOutput) {
                rawText = rawOutput.toString();
            }
            extracted = extractCommitMessage(rawText);
            if (isValidCommitMessage(extracted)) {
                break;
            }
        }
        return extracted;
    }

    /**
     * 非流式生成：同样做格式校验与重试
     */
    private String generateBlocking(CommitMessageService service, String diff, ProgressIndicator indicator) throws Exception {
        String extracted = "";
        for (int attempt = 0; attempt <= MAX_RETRY && !indicator.isCanceled(); attempt++) {
            String response = service.generateCommitMessage(diff, attempt == 0 ? null : PromptUtil.RETRY_HINT);
            extracted = extractCommitMessage(response);
            if (isValidCommitMessage(extracted)) {
                break;
            }
        }
        return extracted;
    }

    private String buildFinalMessage(String branchName, String content) {
        return branchName + ":" + (content == null ? "" : content.trim());
    }

    /**
     * 从模型返回中提取提交信息：
     * 1. 优先取 <commit>...</commit> 之间的内容（提示词要求模型把最终答案放在这对标签内）；
     * 2. 只有开标签时，取最后一个开标签之后的内容；
     * 3. 完全没有标签时退回全文，交给清洗链兜底。
     * 多个标签块时优先返回格式校验通过的块。
     */
    private String extractCommitMessage(String content) {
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

        String firstCleaned = null;
        for (String candidate : candidates) {
            String cleaned = cleanCommitText(candidate);
            if (firstCleaned == null) {
                firstCleaned = cleaned;
            }
            if (isValidCommitMessage(cleaned)) {
                return cleaned;
            }
        }
        return firstCleaned == null ? "" : firstCleaned;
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
     * 关键字清洗链：去掉思考过程、标记行、代码围栏、重复行、正文标签等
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
        normalized = normalizeAiFooter(normalized);
        // 兜底：去掉提交信息之前残留的说明性文字，从第一行提交类型开始
        normalized = stripLeadingReasoning(normalized);
        // 去掉模型复述 prompt 模板造成的重复行
        normalized = removeDuplicatedLines(normalized);
        // 去掉模型自加的正文标签，如 "Body: xxx"
        normalized = stripBodyLabels(normalized);
        // 压缩多余空行
        normalized = normalized.replaceAll("\n{3,}", "\n\n");
        return normalized.trim();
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
     * 去掉重复出现的行：模型复述 prompt 模板时会把同一条提交信息写出多遍
     */
    private String removeDuplicatedLines(String content) {
        if (content.isEmpty()) {
            return content;
        }
        String[] lines = content.split("\n");
        List<String> kept = new ArrayList<>();
        Set<String> seenKeys = new LinkedHashSet<>();
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) {
                if (!kept.isEmpty() && !kept.get(kept.size() - 1).isEmpty()) {
                    kept.add("");
                }
                continue;
            }
            String key = normalizeForDuplicateCheck(line);
            boolean duplicated = seenKeys.contains(key);
            if (!duplicated) {
                for (String prev : seenKeys) {
                    // 该行以已出现过的内容结尾，说明前面只是残留了说明文字
                    if (prev.length() >= 8 && key.endsWith(prev)) {
                        duplicated = true;
                        break;
                    }
                }
            }
            if (duplicated) {
                continue;
            }
            seenKeys.add(key);
            kept.add(line);
        }
        return String.join("\n", kept).trim();
    }

    /**
     * 去重比较用的归一化：去掉空白、结尾标点，以及 REQ-123: 这类单号前缀
     */
    private String normalizeForDuplicateCheck(String line) {
        String key = line.replaceAll("\\s+", "");
        key = key.replaceFirst("^[A-Za-z][A-Za-z0-9]*[-_]\\d+[:：]?", "");
        return key.replaceAll("[:：。.,，;；]+$", "");
    }

    /**
     * 去掉 think 标签及其内容，以及最后一个闭合标签之前的全部推理文本
     */
    private String stripThinking(String content) {
        String result = content.replaceAll("(?is)<think(?:ing)?>.*?</think(?:ing)?>", "");
        result = result.replaceAll("(?is)^.*</think(?:ing)?>\\s*", "");
        return result;
    }

    /**
     * 从第一行符合提交类型规范的行开始截取，去掉前面的 "Let me ..." 之类说明。
     * 配置为中文输出时优先选含中文的类型行，避免模型先写英文草稿、再改写中文时取到英文草稿。
     */
    private String stripLeadingReasoning(String content) {
        if (content.isEmpty()) {
            return content;
        }
        String[] lines = content.split("\n");
        Pattern commitTypePattern = Pattern.compile(
                "^\\s*(?:[A-Za-z][A-Za-z0-9]*[-_]\\d+[:：]?\\s*)?(feat|fix|docs|style|refactor|perf|test|chore)(\\([^)]*\\))?!?:\\s*\\S.*");
        boolean preferChinese = preferChineseOutput();
        int firstMatch = -1;
        for (int i = 0; i < lines.length; i++) {
            if (!commitTypePattern.matcher(lines[i]).matches()) {
                continue;
            }
            if (firstMatch < 0) {
                firstMatch = i;
            }
            if (preferChinese && containsChinese(lines[i])) {
                return String.join("\n", java.util.Arrays.copyOfRange(lines, i, lines.length));
            }
        }
        if (firstMatch >= 0) {
            return String.join("\n", java.util.Arrays.copyOfRange(lines, firstMatch, lines.length));
        }
        return content;
    }

    private boolean preferChineseOutput() {
        String language = ApiKeySettings.getInstance().getCommitLanguage();
        return language != null && (language.toLowerCase().contains("chinese") || language.contains("中文"));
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

    private String normalizeAiFooter(String content) {
        String[] footerMarkers = {
                "【AI 辅助】",
                "【AI辅助】",
                "AI 辅助",
                "AI辅助"
        };

        int footerIndex = -1;
        for (String marker : footerMarkers) {
            int index = content.indexOf(marker);
            if (index >= 0 && (footerIndex < 0 || index < footerIndex)) {
                footerIndex = index;
            }
        }
        if (footerIndex < 0) {
            return content;
        }

        return content.substring(0, footerIndex).trim() + "\n\n【AI辅助】*";
    }

    @Override
    public @NotNull ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
    }
}
