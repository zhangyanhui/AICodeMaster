package com.yohannzhang.aigit.service;


import com.yohannzhang.aigit.config.ApiKeySettings;
import com.yohannzhang.aigit.constant.Constants;
import com.yohannzhang.aigit.service.impl.*;
import com.yohannzhang.aigit.util.PromptUtil;

import java.util.function.Consumer;

public class CommitMessageService {
    private final AIService aiService;

    ApiKeySettings settings = ApiKeySettings.getInstance();

    public CommitMessageService() {
        String selectedClient = settings.getSelectedClient();
        this.aiService = getAIService(selectedClient);
    }

    public boolean checkNecessaryModuleConfigIsRight() {
        return aiService.checkNecessaryModuleConfigIsRight();
    }

    public String generateCommitMessage(String diff, String retryHint) throws Exception {
        return aiService.generateCommitMessage(buildPrompt(diff, retryHint));
    }

    public void generateCommitMessageStream(String diff, String retryHint, Consumer<String> onNext,
                                            Consumer<Throwable> onError, Runnable onComplete) throws Exception {
        aiService.generateCommitMessageStream(buildPrompt(diff, retryHint), onNext, onError, onComplete);
    }

    /**
     * 组装提示词：首次生成只带原始提示词，重试时追加格式纠正提示
     */
    private String buildPrompt(String diff, String retryHint) {
        String prompt = PromptUtil.constructPrompt(diff);
        return retryHint == null ? prompt : prompt + retryHint;
    }

    public boolean generateByStream() {
        return aiService.generateByStream();
    }


    public static AIService getAIService(String selectedClient) {
        return switch (selectedClient) {
            case Constants.Ollama -> new OllamaService();
            case Constants.Gemini -> new GeminiService();
            case Constants.DeepSeek -> new DeepSeekAPIService();
            case Constants.OpenAI_API -> new OpenAIAPIService();
            case Constants.CloudflareWorkersAI -> new CloudflareWorkersAIService();
            case Constants.阿里云百炼 -> new AliYunBaiLianService();
            case Constants.SiliconFlow -> new SiliconFlowService();
            case Constants.VLLM -> new VllmService();
            default -> throw new IllegalArgumentException("Invalid LLM client: " + selectedClient);
        };
    }

}
