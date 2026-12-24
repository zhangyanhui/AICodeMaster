package com.yohannzhang.aigit.service.impl;

import com.yohannzhang.aigit.constant.Constants;
import com.yohannzhang.aigit.service.AIService;
import com.yohannzhang.aigit.util.OpenAIUtil;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.util.Map;
import java.util.function.Consumer;

/**
 * VllmService
 * <p>
 * 使用 vLLM 的 /v1/messages 接口，具体请求细节见 {@link OpenAIUtil}
 */
public class VllmService implements AIService {

    @Override
    public boolean generateByStream() {
        return true;
    }

    @Override
    public String generateCommitMessage(String content) throws Exception {
        return OpenAIUtil.getVllmResponse(content);
    }

    @Override
    public void generateCommitMessageStream(String prompt, Consumer<String> onNext, Consumer<Throwable> onError,
                                            Runnable onComplete) throws Exception {
        OpenAIUtil.getAIResponseStream(Constants.VLLM, prompt, onNext, onError, onComplete);
    }

    @Override
    public boolean checkNecessaryModuleConfigIsRight() {
        return OpenAIUtil.checkNecessaryModuleConfigIsRight(Constants.VLLM);
    }

    @Override
    public boolean validateConfig(Map<String, String> config) {
        HttpURLConnection connection = null;
        try {
            connection = OpenAIUtil.getVllmMessagesHttpURLConnection(
                    config.get("url"), config.get("module"), config.get("apiKey"), "hi", 32);
            return connection.getResponseCode() == 200;
        } catch (IOException e) {
            return false;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }
}
