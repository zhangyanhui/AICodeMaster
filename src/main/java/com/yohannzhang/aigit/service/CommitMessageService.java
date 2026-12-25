package com.yohannzhang.aigit.service;

import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.progress.ProgressIndicator;
import com.yohannzhang.aigit.dsh.DirectLlmClient;
import com.yohannzhang.aigit.dsh.DshModelConfig;
import com.yohannzhang.aigit.dsh.DshRuntime;
import com.yohannzhang.aigit.util.PromptUtil;

import java.io.IOException;
import java.nio.file.Path;

/**
 * 提交信息生成：优先按 dsh 自己的模型配置直连 API（省掉 dsh 冷启动），
 * 配置无法解析/不支持或直连失败时回退到 dsh headless。
 */
public class CommitMessageService {

    private static final Logger LOG = Logger.getInstance(CommitMessageService.class);
    // 变更越长，模型解析与推理越慢，超过上限后截断
    private static final int MAX_DIFF_CHARS = 20000;

    private final Path workingDir;

    public CommitMessageService(Path workingDir) {
        this.workingDir = workingDir;
    }

    /**
     * 本机是否能找到 dsh，找不到时提示用户安装
     */
    public boolean isDshAvailable() {
        return DshRuntime.executable() != null;
    }

    public String generateCommitMessage(String diff, String retryHint, ProgressIndicator indicator) throws Exception {
        String prompt = buildPrompt(diff, retryHint);
        DshModelConfig.Route route = DshModelConfig.resolve(workingDir);
        if (route != null) {
            try {
                return DirectLlmClient.complete(route, prompt, indicator);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (indicator != null && indicator.isCanceled()) {
                    return "";
                }
                throw new IOException("直连模型请求被中断");
            } catch (Exception e) {
                if (indicator != null && indicator.isCanceled()) {
                    return "";
                }
                LOG.info("直连模型失败，回退 dsh headless: " + e.getMessage());
            }
        }
        return DshRuntime.runHeadless(workingDir, prompt, indicator);
    }

    /**
     * 组装提示词：首次生成只带原始提示词，重试时追加格式纠正提示
     */
    private String buildPrompt(String diff, String retryHint) {
        String prompt = PromptUtil.constructPrompt(limitDiff(diff), workingDir);
        return retryHint == null ? prompt : prompt + retryHint;
    }

    private String limitDiff(String diff) {
        if (diff == null) {
            return "";
        }
        if (diff.length() <= MAX_DIFF_CHARS) {
            return diff;
        }
        // 尽量在换行处截断，避免把一行差异切成半截影响模型理解
        int cut = MAX_DIFF_CHARS;
        int lastNewline = diff.lastIndexOf('\n', cut);
        if (lastNewline > MAX_DIFF_CHARS * 3 / 4) {
            cut = lastNewline;
        }
        return diff.substring(0, cut) + "\n...（变更过长，后续内容已截断）";
    }
}
