package com.yohannzhang.aigit.constant;

/**
 * Constants
 *
 * @author hmydk
 */
public class Constants {

    public static final String NO_FILE_SELECTED = "No file selected";
    public static final String GENERATING_COMMIT_MESSAGE = "Generating ...";
    public static final String TASK_TITLE = "Generating";

    /** 提交信息输出语言，可在设置页选择 */
    public static final String[] languages = {"English", "Chinese", "Japanese", "Korean", "French", "Spanish",
            "German", "Russian", "Arabic", "Portuguese"};

    /** 工程根目录下的提示词文件名，勾选后优先使用 */
    public static final String PROJECT_PROMPT_FILE_NAME = "commit-prompt.txt";
}
