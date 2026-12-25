package com.yohannzhang.aigit.util;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.yohannzhang.aigit.dsh.DshRuntime;

/**
 * IdeaDialogUtil
 *
 * @author hmydk
 */
public class IdeaDialogUtil {

    public static void showWarning(Project project, String message, String title) {
        ApplicationManager.getApplication().invokeLater(() -> Messages.showWarningDialog(project, message, title));
    }

    public static void showError(Project project, String message, String title) {
        ApplicationManager.getApplication().invokeLater(() -> Messages.showErrorDialog(project, message, title));
    }

    /**
     * 生成提交信息依赖本机 dsh，找不到时提示安装
     */
    public static void handleDshNotFound(Project project) {
        showWarning(project, DshRuntime.notFoundMessage(), "dsh Not Found");
    }

    public static void handleNoChangesSelected(Project project) {
        Messages.showWarningDialog(project, "No changes selected. Please select files to commit.",
                "No Changes Selected");
    }

}
