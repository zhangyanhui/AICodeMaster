package com.yohannzhang.aigit.ui;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.editor.colors.EditorColorsListener;
import com.intellij.openapi.editor.colors.EditorColorsManager;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.util.ProgressIndicatorBase;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.content.Content;
import com.intellij.ui.jcef.JBCefApp;
import com.intellij.ui.jcef.JBCefBrowser;
import com.intellij.ui.jcef.JBCefBrowserBase;
import com.intellij.ui.jcef.JBCefClient;
import com.intellij.ui.jcef.JBCefJSQuery;
import com.intellij.util.messages.MessageBusConnection;
import com.yohannzhang.aigit.acp.AcpClient;
import com.yohannzhang.aigit.acp.DshRuntime;
import com.yohannzhang.aigit.agent.DirectAgent;
import com.yohannzhang.aigit.config.ApiKeySettings;
import com.yohannzhang.aigit.service.AIService;
import com.yohannzhang.aigit.service.CommitMessageService;
import com.yohannzhang.aigit.util.JsonUtil;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import java.awt.*;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 工具窗口：加载 index.html（React 外壳），通过 window.sendToIntelliJ / receiveFromIntelliJ 与页面通信。
 * 当前只实现对话链路：发送消息、流式回答、停止、删除与重新生成。
 */
public class WebChatWindowFactory implements ToolWindowFactory {

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        // 工具窗口 id 保持不变以保留用户布局，显示名单独设置
        toolWindow.setStripeTitle("DSH Pilot");
        WebChatPanel panel = new WebChatPanel(project);
        Content content = toolWindow.getContentManager().getFactory().createContent(panel, "", false);
        content.setDisposer(panel);
        toolWindow.getContentManager().addContent(content);
    }

    /**
     * 页面容器：持有 JBCefBrowser、桥接查询以及会话消息
     */
    private static final class WebChatPanel extends JPanel implements Disposable {

        private static final String CMD_CHAT_INITIALIZED = "ChatInitialized";
        private static final String CMD_APPEND_TO_CONVERSATION = "AppendToConversation";
        private static final String CMD_INTERRUPT_CHAT_STREAM = "InterruptChatStream";
        private static final String CMD_DELETE_MESSAGE = "DeleteMessage";
        private static final String CMD_REGENERATE_MESSAGE = "RegenerateMessage";
        private static final String CMD_RENDER_CHAT_CONVERSATION = "RenderChatConversation";
        private static final String CMD_THEME_CHANGED = "ThemeChanged";
        private static final String CMD_SHOW_HISTORY = "ShowHistory";
        private static final String CMD_SWITCH_SESSION = "SwitchSession";
        private static final String CMD_DELETE_SESSION = "DeleteSession";
        private static final String CMD_CLEAR_CHAT_HISTORY = "ClearChatHistory";
        private static final String CMD_INSERT_CODE_AT_CARET = "InsertCodeAtCaret";
        private static final String CMD_REPLACE_SELECTED_CODE = "ReplaceSelectedCode";
        private static final String CMD_CREATE_NEW_FILE = "CreateNewFile";
        private static final String CMD_IMAGE_PASTED = "ImagePasted";
        private static final String CMD_LIKE_MESSAGE = "LikeMessage";
        private static final String CMD_DISLIKE_MESSAGE = "DislikeMessage";
        private static final String CMD_FIX_CODE = "FixCode";
        private static final String CMD_EXPLAIN_CODE = "ExplainCode";
        private static final String CMD_COMMENT_CODE = "CommentCode";
        private static final String CMD_TEST_CODE = "TestCode";
        private static final String CMD_RESOLVE_PERMISSION = "ResolvePermission";
        private static final String CMD_PERMISSION_READY = "PermissionReady";
        private static final String CMD_SWITCH_MODEL = "SwitchModel";
        private static final String CMD_REQUEST_MODELS = "RequestModels";
        private static final String CMD_MODEL_COMMAND = "ModelCommand";
        private static final String CMD_COMPACT_COMMAND = "CompactCommand";
        private static final String CMD_GOAL_COMMAND = "GoalCommand";
        private static final String CMD_PLAN_COMMAND = "PlanCommand";
        private static final String CMD_PERMISSION_COMMAND = "PermissionCommand";
        private static final String CMD_FEEDBACK_COMMAND = "FeedbackCommand";
        private static final String CMD_EXPORT_SESSION = "ExportSession";
        private static final String CMD_HELP_COMMAND = "HelpCommand";
        private static final String HELP_TIP = "可用命令：/fix /explain /comment /test 需要先选中代码；"
                + "/model 切换模型；/clear 清空会话；/export 导出会话记录；/help 查看帮助。"
                + "dsh 原生命令 /compact /goal /plan /permission /feedback 在 IDE 集成模式（ACP）下不可用";

        private static final long PUSH_INTERVAL_MS = 80L;
        // 流式推送的最小间隔（页面每次重渲染整条消息，太频繁会卡）
        private static final long STREAM_PUSH_INTERVAL_MS = 60L;
        private static final long PROMPT_TIMEOUT_SECONDS = 600L;
        // 等待用户在页面上点授权按钮的最长时间
        private static final long PERMISSION_TIMEOUT_SECONDS = 300L;
        // 流式输出的光标标记，渲染时替换成闪烁光标
        private static final String STREAMING_CURSOR = "\u2063";
        private static final Logger LOGGER = Logger.getInstance(WebChatWindowFactory.class);


        private final Project project;
        private final JBCefBrowser browser;
        private final JBCefJSQuery query;
        private final List<JsonObject> conversation = new ArrayList<>();
        private final AtomicReference<ProgressIndicator> currentIndicator = new AtomicReference<>();
        private final MessageBusConnection busConnection;
        private volatile long lastPushTime;

        // dsh ACP 会话状态：进程按需启动，会话在首次提问时创建
        private AcpClient acpClient;
        private String acpSessionId;
        // 启动 dsh 时的配置指纹，配置变化后需要重启进程
        private String acpConfigKey;
        // 流式过程中的思考内容与工具调用
        private StringBuilder streamingThinking;
        private Map<String, JsonObject> streamingTools;
        // 流式推送节流的时间戳
        private final AtomicLong lastPushAt = new AtomicLong();
        // 逐字回放：已展示的字符数与回放线程
        private final AtomicInteger revealLimit = new AtomicInteger();
        private volatile Thread revealThread;
        // 用户选择「始终允许」的工具名
        private final Set<String> alwaysAllowedTools = new HashSet<>();
        // 等待页面按钮回执的授权请求：id -> 决策队列（allow / always / deny）
        private final Map<String, BlockingQueue<String>> pendingPermissions = new ConcurrentHashMap<>();
        private volatile boolean permissionUiReady;
        // 设置页面保存后同步模型下拉
        private final Runnable settingsListener = this::onSettingsChanged;
        // 头像 data URL 缓存：resource 路径 -> data URL
        private static final Map<String, String> AVATAR_CACHE = new ConcurrentHashMap<>();
        // 直连模式当前的 agent，用于停止生成
        private final AtomicReference<DirectAgent> currentAgent = new AtomicReference<>();
        // 本地会话历史（页面只负责展示，数据存在插件侧）
        private final List<JsonObject> sessions = new ArrayList<>();
        // 粘贴进来、尚未随消息发送的图片
        private final List<JsonObject> pendingImages = new ArrayList<>();
        private String currentSessionId;
        private volatile String streamingAssistantId;
        private volatile StringBuilder streamingAnswer;

        private WebChatPanel(Project project) {
            super(new BorderLayout());
            this.project = project;
            // JBCefJSQuery 依赖客户端预留的 JS 查询池，必须在创建浏览器前设置
            JBCefClient jbCefClient = JBCefApp.getInstance().createClient();
            jbCefClient.setProperty(JBCefClient.Properties.JS_QUERY_POOL_SIZE, 10);
            this.browser = JBCefBrowser.createBuilder().setClient(jbCefClient).build();
            this.query = JBCefJSQuery.create((JBCefBrowserBase) browser);
            this.query.addHandler(this::handlePageMessage);

            add(browser.getComponent(), BorderLayout.CENTER);

            this.busConnection = project.getMessageBus().connect(this);
            this.busConnection.subscribe(EditorColorsManager.TOPIC,
                    (EditorColorsListener) scheme -> sendTheme());

            // 设置页面改了模型后，已打开的工具窗要跟着变
            ApiKeySettings.getInstance().addChangeListener(settingsListener);
            loadPage();
        }

        /**
         * 加载 index.html，并在 head 里注入宿主桥接（必须先于页面 bundle 执行）
         */
        private void loadPage() {
            String html;
            try (InputStream is = WebChatWindowFactory.class.getResourceAsStream("/index.html")) {
                if (is == null) {
                    return;
                }
                html = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                return;
            }

            String config = "{\"theme\":\"" + currentTheme() + "\""
                    + ",\"locale\":\"" + ("zh".equals(Locale.getDefault().getLanguage()) ? "cn" : "en") + "\""
                    + ",\"username\":\"" + System.getProperty("user.name", "User").replace("\"", "") + "\""
                    + ",\"loggedIn\":true}";
            String bridge = DshUiPatch.bridge(config, query.inject("message"));
            browser.loadHTML(DshUiPatch.applyHtml(html).replace("<head>", "<head>\n" + bridge));
        }


        /**
         * 页面 → 宿主：解析 {command, payload} 并切到 UI 线程处理
         */
        private JBCefJSQuery.Response handlePageMessage(String request) {
            JsonObject message = JsonUtil.parseObject(request);
            if (message == null) {
                return new JBCefJSQuery.Response("ok");
            }
            String command = JsonUtil.text(message, "command");
            JsonElement payload = message.get("payload");
            ApplicationManager.getApplication().invokeLater(() -> dispatch(command, payload));
            return new JBCefJSQuery.Response("ok");
        }

        private void dispatch(String command, JsonElement payload) {
            switch (command) {
                case CMD_CHAT_INITIALIZED -> pushConversation();
                case CMD_APPEND_TO_CONVERSATION -> onUserMessage(payload);
                case CMD_INTERRUPT_CHAT_STREAM -> stopGeneration();
                case CMD_DELETE_MESSAGE -> deleteMessage(payload);
                case CMD_REGENERATE_MESSAGE -> regenerate();
                case CMD_SHOW_HISTORY -> pushHistory();
                case CMD_SWITCH_SESSION -> switchSession(payload);
                case CMD_DELETE_SESSION -> deleteSession(payload);
                case CMD_CLEAR_CHAT_HISTORY -> clearChatHistory();
                case CMD_INSERT_CODE_AT_CARET -> editSelectedCode(payload, false);
                case CMD_REPLACE_SELECTED_CODE -> editSelectedCode(payload, true);
                case CMD_CREATE_NEW_FILE -> createFileWithCode(payload);
                case CMD_IMAGE_PASTED -> onImagePasted(payload);
                case CMD_RESOLVE_PERMISSION -> resolvePermission(payload);
                case CMD_PERMISSION_READY -> permissionUiReady = true;
                case CMD_SWITCH_MODEL -> switchModel(payload);
                case CMD_REQUEST_MODELS -> pushModels();
                case CMD_LIKE_MESSAGE, CMD_DISLIKE_MESSAGE -> LOGGER.info(command + " " + payload);
                case CMD_FIX_CODE, CMD_EXPLAIN_CODE, CMD_COMMENT_CODE, CMD_TEST_CODE ->
                        runSlashCommand(command, payload);
                case CMD_MODEL_COMMAND -> openModelMenu();
                case CMD_EXPORT_SESSION -> exportSession();
                case CMD_HELP_COMMAND -> showToast(HELP_TIP);
                case CMD_COMPACT_COMMAND -> notifyUnsupported("/compact");
                case CMD_GOAL_COMMAND -> notifyUnsupported("/goal");
                case CMD_PLAN_COMMAND -> notifyUnsupported("/plan");
                case CMD_PERMISSION_COMMAND -> notifyUnsupported("/permission");
                case CMD_FEEDBACK_COMMAND -> notifyUnsupported("/feedback");
                default -> {
                    // 其余命令（登录、D2C 等）当前版本不响应
                }
            }
        }


        /**
         * 把当前会话快照存到本地历史里
         */
        private void persistSession() {
            String content = "";
            JsonArray history = new JsonArray();
            synchronized (conversation) {
                for (JsonObject message : conversation) {
                    history.add(message.deepCopy());
                    if (content.isEmpty() && "user".equals(JsonUtil.text(message, "role"))) {
                        content = JsonUtil.text(message, "content");
                    }
                }
            }
            if (history.isEmpty()) {
                return;
            }
            if (currentSessionId == null) {
                currentSessionId = newId();
            }
            JsonObject session = null;
            for (JsonObject item : sessions) {
                if (currentSessionId.equals(JsonUtil.text(item, "id"))) {
                    session = item;
                    break;
                }
            }
            if (session == null) {
                session = new JsonObject();
                session.addProperty("id", currentSessionId);
                session.addProperty("title", content.length() > 40 ? content.substring(0, 40) : content);
                sessions.add(0, session);
            }
            session.addProperty("updateTime", System.currentTimeMillis());
            session.add("historyMessageList", history);
        }

        /**
         * 历史列表：页面用 ShowHistory 接收会话数组
         */
        private void pushHistory() {
            persistSession();
            JsonArray payload = new JsonArray();
            for (JsonObject session : sessions) {
                payload.add(session.deepCopy());
            }
            sendToPage(CMD_SHOW_HISTORY, payload);
        }

        private void switchSession(JsonElement payload) {
            String sessionId = payload != null && payload.isJsonObject()
                    ? JsonUtil.text(payload.getAsJsonObject(), "sessionId") : "";
            if (sessionId.isEmpty()) {
                return;
            }
            for (JsonObject session : sessions) {
                if (!sessionId.equals(JsonUtil.text(session, "id"))) {
                    continue;
                }
                currentSessionId = sessionId;
                JsonArray history = JsonUtil.array(session, "historyMessageList");
                synchronized (conversation) {
                    conversation.clear();
                    if (history != null) {
                        for (JsonElement element : history) {
                            conversation.add(element.getAsJsonObject().deepCopy());
                        }
                    }
                }
                pushConversation();
                return;
            }
        }

        private void deleteSession(JsonElement payload) {
            String sessionId = payload != null && payload.isJsonObject()
                    ? JsonUtil.text(payload.getAsJsonObject(), "sessionId") : "";
            sessions.removeIf(session -> sessionId.equals(JsonUtil.text(session, "id")));
            if (sessionId.equals(currentSessionId)) {
                currentSessionId = null;
            }
            pushHistory();
        }

        private void clearChatHistory() {
            persistSession();
            currentSessionId = null;
            synchronized (conversation) {
                conversation.clear();
            }
            pushConversation();
        }

        /**
         * 代码块操作：插入到光标处或替换选中内容
         */
        private void editSelectedCode(JsonElement payload, boolean replace) {
            String code = payload != null && payload.isJsonObject()
                    ? JsonUtil.text(payload.getAsJsonObject(), "content") : "";
            if (code.isEmpty()) {
                return;
            }
            com.intellij.openapi.editor.Editor editor =
                    com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).getSelectedTextEditor();
            if (editor == null) {
                Messages.showInfoMessage(project, "请先在编辑器中打开一个文件", "AI 代码助手");
                return;
            }
            ApplicationManager.getApplication().invokeLater(() -> com.intellij.openapi.command.WriteCommandAction
                    .runWriteCommandAction(project, () -> {
                        com.intellij.openapi.editor.Document document = editor.getDocument();
                        com.intellij.openapi.editor.SelectionModel selection = editor.getSelectionModel();
                        if (replace && selection.hasSelection()) {
                            document.replaceString(selection.getSelectionStart(), selection.getSelectionEnd(), code);
                        } else {
                            document.insertString(editor.getCaretModel().getOffset(), code);
                        }
                    }));
        }

        /**
         * 用代码块内容新建文件
         */
        private void createFileWithCode(JsonElement payload) {
            String code = payload != null && payload.isJsonObject()
                    ? JsonUtil.text(payload.getAsJsonObject(), "content") : "";
            if (code.isEmpty()) {
                return;
            }
            String guess = "NewFile.txt";
            if (payload != null && payload.isJsonObject()) {
                String lang = JsonUtil.text(payload.getAsJsonObject(), "lang");
                if ("java".equalsIgnoreCase(lang)) {
                    guess = "NewFile.java";
                } else if ("python".equalsIgnoreCase(lang)) {
                    guess = "NewFile.py";
                } else if ("javascript".equalsIgnoreCase(lang) || "typescript".equalsIgnoreCase(lang)) {
                    guess = "NewFile.js";
                }
            }
            String path = Messages.showInputDialog(project, "输入文件路径（相对工程根目录）", "新建文件", null, guess, null);
            if (path == null || path.isBlank()) {
                return;
            }
            String basePath = project.getBasePath();
            if (basePath == null) {
                return;
            }
            try {
                Path file = Paths.get(basePath).resolve(path.trim()).normalize();
                if (!file.startsWith(Paths.get(basePath))) {
                    Messages.showWarningDialog(project, "路径必须位于工程内", "新建文件");
                    return;
                }
                if (file.getParent() != null) {
                    java.nio.file.Files.createDirectories(file.getParent());
                }
                java.nio.file.Files.writeString(file, code, java.nio.charset.StandardCharsets.UTF_8);
                com.intellij.openapi.vfs.VirtualFile virtualFile =
                        com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath(file.toString());
                if (virtualFile != null) {
                    com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project)
                            .openFile(virtualFile, true);
                }
            } catch (Exception e) {
                LOGGER.warn("create file failed", e);
                Messages.showErrorDialog(project, "创建文件失败：" + e.getMessage(), "新建文件");
            }
        }

        /**
         * /model：直接打开输入区右侧的模型下拉，由用户选择
         */
        private void openModelMenu() {
            executeJs("window.__dshOpenModelMenu && window.__dshOpenModelMenu();");
        }

        /**
         * /export：把当前会话按 Markdown 写到项目根目录
         */
        private void exportSession() {
            StringBuilder markdown = new StringBuilder("# DSH Pilot 对话记录\n\n");
            synchronized (conversation) {
                for (JsonObject message : conversation) {
                    String role = JsonUtil.text(message, "role");
                    if (!"user".equals(role) && !"assistant".equals(role)) {
                        continue;
                    }
                    String content = JsonUtil.text(message, "content");
                    if (content == null || content.isBlank()) {
                        continue;
                    }
                    markdown.append("user".equals(role) ? "## 我\n\n" : "## AI\n\n")
                            .append(content.trim()).append("\n\n");
                }
            }
            String basePath = project.getBasePath();
            if (basePath == null || basePath.isBlank()) {
                showToast("当前项目没有本地目录，无法导出会话");
                return;
            }
            String name = "dsh-session-"
                    + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date()) + ".md";
            Path file = Paths.get(basePath, name);
            try {
                Files.writeString(file, markdown.toString(), StandardCharsets.UTF_8);
                showToast("会话已导出：" + file);
            } catch (IOException e) {
                LOGGER.warn("export session failed", e);
                showToast("导出失败：" + e.getMessage());
            }
        }

        private void notifyUnsupported(String slashCommand) {
            showToast("「" + slashCommand + "」由 dsh 原生界面提供，IDE 集成模式（ACP）暂不支持");
        }

        /**
         * 页面右下角的轻量提示，不写入会话历史
         */
        private void showToast(String content) {
            showToast(content, 3200);
        }

        private void showToast(String content, long durationMs) {
            executeJs("window.__dshToast && window.__dshToast(" + new JsonPrimitive(content) + ","
                    + durationMs + ");");
        }

        /**
         * 斜杠命令：/fix /explain /comment /test，自动带上当前选中代码
         */
        private void runSlashCommand(String command, JsonElement payload) {
            String instruction;
            switch (command) {
                case CMD_FIX_CODE -> instruction = "请修复下面这段代码中的问题，给出修改后的完整代码";
                case CMD_EXPLAIN_CODE -> instruction = "请解释下面这段代码的作用和关键逻辑";
                case CMD_COMMENT_CODE -> instruction = "请为下面这段代码补充注释，返回完整代码";
                default -> instruction = "请为下面这段代码编写单元测试";
            }
            String code = selectedCode();
            if (code.isEmpty() && payload != null && payload.isJsonObject()) {
                String content = JsonUtil.text(payload.getAsJsonObject(), "content");
                if (content.startsWith("/")) {
                    int space = content.indexOf(' ');
                    content = space > 0 ? content.substring(space + 1).trim() : "";
                }
                code = content;
            }
            StringBuilder prompt = new StringBuilder(instruction);
            if (!code.isEmpty()) {
                prompt.append("\n\n```\n").append(code).append("\n```");
            }
            JsonObject message = new JsonObject();
            message.addProperty("id", newId());
            message.addProperty("role", "user");
            message.addProperty("content", prompt.toString());
            message.addProperty("status", "ok");
            message.addProperty("time", System.currentTimeMillis());
            onUserMessage(message);
        }

        private String selectedCode() {
            com.intellij.openapi.editor.Editor editor =
                    com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).getSelectedTextEditor();
            if (editor == null || !editor.getSelectionModel().hasSelection()) {
                return "";
            }
            return editor.getSelectionModel().getSelectedText();
        }

        private void sendToPage(String command, JsonElement payload) {
            JsonObject envelope = new JsonObject();
            envelope.addProperty("command", command);
            envelope.add("payload", payload == null ? new JsonObject() : payload);
            executeJs("window.receiveFromIntelliJ(" + envelope + ")");
        }

        /**
         * 收到页面粘贴的图片：暂存，等发送消息时并入 codeRefs
         */
        private void onImagePasted(JsonElement payload) {
            if (payload == null || !payload.isJsonObject()) {
                return;
            }
            JsonObject image = payload.getAsJsonObject().deepCopy();
            if (JsonUtil.text(image, "base64").isEmpty()) {
                return;
            }
            synchronized (pendingImages) {
                pendingImages.add(image);
            }
            JsonObject tip = new JsonObject();
            tip.addProperty("id", newId());
            tip.addProperty("role", "divider");
            tip.addProperty("status", "ok");
            tip.addProperty("content", "已附加图片：" + JsonUtil.text(image, "fileName") + "，发送消息时会一起提交");
            tip.addProperty("time", System.currentTimeMillis());
            synchronized (conversation) {
                conversation.add(tip);
            }
            pushConversation();
        }

        private void onUserMessage(JsonElement payload) {
            if (payload == null || !payload.isJsonObject()) {
                return;
            }
            JsonObject userMessage = payload.getAsJsonObject();
            if (!JsonUtil.has(userMessage, "id")) {
                userMessage.addProperty("id", newId());
            }
            // 页面发上来的消息没有头像，这里补上用户头像
            if (JsonUtil.text(userMessage, "avatar").isEmpty()) {
                userMessage.addProperty("avatar", avatarDataUrl("user"));
            }
            String question = JsonUtil.text(userMessage, "content");
            // 粘贴的图片在这一步并入消息，页面随后会根据 codeRefs 渲染图片标签
            synchronized (pendingImages) {
                if (!pendingImages.isEmpty()) {
                    JsonArray refs = JsonUtil.array(userMessage, "codeRefs");
                    if (refs == null) {
                        refs = new JsonArray();
                        userMessage.add("codeRefs", refs);
                    }
                    for (JsonObject image : pendingImages) {
                        refs.add(image);
                    }
                    pendingImages.clear();
                }
            }
            synchronized (conversation) {
                conversation.add(userMessage);
            }

            JsonObject assistantMessage = newMessage("assistant", "", true);
            synchronized (conversation) {
                conversation.add(assistantMessage);
            }
            pushConversation();

            startGeneration(question, JsonUtil.text(assistantMessage, "id"));
        }

        private void startGeneration(String question, String assistantId) {
            // 不注册后台任务，避免 IDEA 状态栏弹出「AI 对话」进度条；停止生成仍由对话框按钮触发
            ProgressIndicator indicator = new ProgressIndicatorBase();
            currentIndicator.set(indicator);
            ApplicationManager.getApplication().executeOnPooledThread(() -> {
                StringBuilder answer = new StringBuilder();
                streamingAssistantId = assistantId;
                streamingAnswer = answer;
                streamingThinking = new StringBuilder();
                streamingTools = new LinkedHashMap<>();
                revealLimit.set(0);
                executeJs("window.__dshSetStreaming && window.__dshSetStreaming(true)");
                try {
                    if (ApiKeySettings.getInstance().isDirectChat()) {
                        generateDirect(question, answer, assistantId, indicator);
                    } else {
                        AcpClient client = ensureClient();
                        String sessionId = ensureSession(client);
                        // 会话上下文由 dsh 自己维护，这里只传当前问题（含图片）
                        client.prompt(sessionId, question, currentImages(), PROMPT_TIMEOUT_SECONDS);
                    }
                } catch (Exception e) {
                    // 进程退出等异常后重置连接，下一次提问会重新拉起 dsh
                    resetAcp();
                    LOGGER.warn("dsh chat failed", e);
                    synchronized (answer) {
                        if (answer.length() == 0) {
                            answer.append("请求失败：").append(describe(e));
                        }
                    }
                } finally {
                    // 先把逐字回放播完，避免回答一次性跳出
                    if (!indicator.isCanceled()) {
                        waitRevealFinished(answer);
                    }
                    // 收尾时展示完整内容
                    revealLimit.set(Integer.MAX_VALUE);
                    cancelPendingPermissions();
                    // 先摘掉流式标记，最终内容不再带光标、思考块显示「已思考」
                    streamingAssistantId = null;
                    String finalText = composeAnswer(answer, Integer.MAX_VALUE);
                    streamingAnswer = null;
                    streamingThinking = null;
                    streamingTools = null;
                    if (indicator.isCanceled()) {
                        finalText = finalText.isEmpty() ? "已停止生成" : finalText + "\n\n（已停止）";
                    }
                    setAssistantContent(assistantId, finalText, false);
                    executeJs("window.__dshSetStreaming && window.__dshSetStreaming(false)");
                    currentIndicator.set(null);
                }
            });
        }

        /**
         * 异常信息带上类型和出错位置，方便定位（完整堆栈写 idea.log）
         */
        private static String describe(Throwable e) {
            StackTraceElement[] trace = e.getStackTrace();
            String where = trace.length == 0 ? "" : " @" + trace[0].getClassName() + "." + trace[0].getMethodName()
                    + ":" + trace[0].getLineNumber();
            return e.getClass().getSimpleName() + ": " + e.getMessage() + where;
        }

        /**
         * 按需启动 dsh acp 进程，工作目录取当前项目根目录
         */
        private synchronized AcpClient ensureClient() throws IOException {
            ApiKeySettings settings = ApiKeySettings.getInstance();
            String configured = settings.getDshCommand();
            String model = settings.getSelectedModule();
            ApiKeySettings.ModuleConfig config = settings.getModuleConfigs().get(settings.getSelectedClient());
            String baseUrl = config == null || config.getUrl() == null ? "" : dshBaseUrl(config.getUrl());
            Map<String, String> pluginEnv = buildModelEnv(config, baseUrl);
            String configKey = configured + "|" + baseUrl + "|" + model + "|" + pluginEnv;
            // 设置变化时重启 dsh，否则仍用旧的地址/模型
            if (acpClient != null && !configKey.equals(acpConfigKey)) {
                resetAcp();
            }
            if (acpClient != null) {
                return acpClient;
            }
            // 解析入口放在复用判断之后，避免每次提问都探测本机环境
            String dshCommand = resolveDshCommand(settings, configured);
            String basePath = project.getBasePath();
            Path workingDir = basePath == null ? Paths.get("") : Paths.get(basePath);
            acpClient = AcpClient.start(workingDir, dshCommand, pluginEnv, model, baseUrl,
                    this::onSessionUpdate, this::choosePermission);
            acpConfigKey = configKey;
            return acpClient;
        }

        /**
         * dsh 启动入口：设置里指定的路径优先；没指定时优先用本机已有的 dsh，
         * 都没有再用插件缓存的运行时，缓存为空则首次自动安装
         */
        private String resolveDshCommand(ApiKeySettings settings, String configured) throws IOException {
            if (!configured.isBlank()) {
                return configured;
            }
            // 填了版本或 npm 源，说明要用插件管理的运行时，优先缓存版本
            boolean preferRuntime = !settings.getDshVersion().isBlank() || !settings.getDshRegistry().isBlank();
            if (!preferRuntime) {
                // 本机已装过合适版本的 dsh 就直接用，不必再下一份运行时
                if (AcpClient.isSystemDshUsable()) {
                    return "";
                }
                if (AcpClient.hasSystemDsh()) {
                    // 0.1.5 之前的 dsh 不会自动创建 acp profile，启动即失败
                    showToast("本机 dsh 版本过旧，正在准备插件自带运行环境");
                }
            }
            Path entry = DshRuntime.installedEntry(settings);
            if (entry == null) {
                entry = DshRuntime.ensureInstalled(settings, message -> showToast(message, 60000));
                showToast("dsh 运行环境已就绪");
            }
            return entry.toString();
        }

        /**
         * 把插件里配置的模型地址和密钥转成 dsh 认识的环境变量
         */
        private static Map<String, String> buildModelEnv(ApiKeySettings.ModuleConfig config, String baseUrl) {
            Map<String, String> env = new HashMap<>();
            if (config == null) {
                return env;
            }
            if (config.getApiKey() != null && !config.getApiKey().isBlank()) {
                env.put("DEEPSEEK_API_KEY", config.getApiKey().trim());
            }
            if (!baseUrl.isBlank()) {
                env.put("DEEPSEEK_BASE_URL", baseUrl);
            }
            return env;
        }

        /**
         * dsh 会自己在 base 后拼 /chat/completions，这里统一成以 /v1 结尾的 base
         */
        private static String dshBaseUrl(String url) {
            String normalized = url.trim();
            while (normalized.endsWith("/")) {
                normalized = normalized.substring(0, normalized.length() - 1);
            }
            if (normalized.endsWith("/chat/completions")) {
                normalized = normalized.substring(0, normalized.length() - "/chat/completions".length());
            } else if (normalized.endsWith("/messages")) {
                normalized = normalized.substring(0, normalized.length() - "/messages".length());
            }
            if (!normalized.endsWith("/v1") && !normalized.contains("/v1/")) {
                normalized = normalized + "/v1";
            }
            return normalized;
        }

        /**
         * 关闭并清空 dsh 连接，用于进程异常退出后重试
         */
        private synchronized void resetAcp() {
            if (acpClient != null) {
                acpClient.close();
                acpClient = null;
            }
            acpSessionId = null;
            acpConfigKey = null;
        }

        /**
         * 首次提问时完成 initialize + session/new
         */
        private synchronized String ensureSession(AcpClient client) throws Exception {            if (acpSessionId != null) {
                return acpSessionId;
            }
            client.initialize();
            String basePath = project.getBasePath();
            Path workingDir = basePath == null ? Paths.get("") : Paths.get(basePath);
            acpSessionId = client.newSession(workingDir);
            return acpSessionId;
        }

        /**
         * dsh 推送的增量：只取最终回答片段，思考过程与用量信息不展示
         */
        private void onSessionUpdate(String sessionId, JsonObject update) {
            if (acpSessionId == null || !acpSessionId.equals(sessionId)) {
                return;
            }
            StringBuilder answer = streamingAnswer;
            String assistantId = streamingAssistantId;
            if (answer == null || assistantId == null) {
                return;
            }
            String kind = JsonUtil.text(update, "sessionUpdate");
            switch (kind) {
                case "agent_message_chunk" -> {
                    JsonElement content = update.get("content");
                    String text = content != null && content.isJsonObject()
                            ? JsonUtil.text(content.getAsJsonObject(), "text") : "";
                    if (text.isEmpty()) {
                        return;
                    }
                    synchronized (answer) {
                        answer.append(text);
                    }
                }
                case "agent_thought_chunk" -> {
                    JsonElement content = update.get("content");
                    String text = content != null && content.isJsonObject()
                            ? JsonUtil.text(content.getAsJsonObject(), "text") : "";
                    if (!text.isEmpty() && streamingThinking != null) {
                        synchronized (answer) {
                            streamingThinking.append(text);
                        }
                    }
                }
                case "tool_call" -> recordToolCall(update, answer);
                case "tool_call_update" -> recordToolCall(update, answer);
                default -> {
                    // usage_update / plan 等暂不展示
                    return;
                }
            }
            // dsh 的 ACP 桥按整段下发，这里用逐字回放模拟流式效果
            ensureRevealThread(answer, assistantId);
        }

        /**
         * 逐字回放：把已收到的整段文本按节奏铺开，视觉上等价于流式输出
         */
        private void ensureRevealThread(StringBuilder answer, String assistantId) {
            if (revealThread != null && revealThread.isAlive()) {
                return;
            }
            Thread thread = new Thread(() -> {
                while (streamingAssistantId != null && assistantId.equals(streamingAssistantId)) {
                    int total;
                    synchronized (answer) {
                        total = answer.length();
                    }
                    int limit = revealLimit.get();
                    if (limit >= total) {
                        sleepQuietly(40);
                        continue;
                    }
                    int step = Math.min(6, Math.max(1, (total - limit) / 24 + 1));
                    int next = Math.min(total, limit + step);
                    revealLimit.set(next);
                    pushAssistantContent(assistantId, composeAnswer(answer, next), true);
                    sleepQuietly(30);
                }
            }, "dsh-reveal");
            thread.setDaemon(true);
            revealThread = thread;
            thread.start();
        }

        private static void sleepQuietly(long millis) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /**
         * 等逐字回放把已收到的文本全部铺开，最多等 8 秒
         */
        private void waitRevealFinished(StringBuilder answer) {
            long deadline = System.currentTimeMillis() + 8000L;
            while (System.currentTimeMillis() < deadline) {
                int total;
                synchronized (answer) {
                    total = answer.length();
                }
                if (revealLimit.get() >= total) {
                    return;
                }
                Thread thread = revealThread;
                if (thread == null || !thread.isAlive()) {
                    return;
                }
                sleepQuietly(50);
            }
        }

        /**
         * 直连模式：插件自带 agent 循环，token 级流式 + 文件/命令工具
         */
        private void generateDirect(String question, StringBuilder answer, String assistantId,
                                    ProgressIndicator indicator) {
            ApiKeySettings settings = ApiKeySettings.getInstance();
            ApiKeySettings.ModuleConfig config = settings.getModuleConfigs().get(settings.getSelectedClient());
            if (config == null || config.getUrl() == null || config.getUrl().isBlank()) {
                throw new IllegalStateException("请先在设置里配置模型地址");
            }
            String basePath = project.getBasePath();
            Path workingDir = basePath == null ? Paths.get("") : Paths.get(basePath);
            DirectAgent agent = new DirectAgent(config.getUrl(), config.getApiKey(), settings.getSelectedModule(),
                    workingDir, new DirectAgent.Callback() {
                @Override
                public void onText(String delta) {
                    if (indicator.isCanceled()) {
                        return;
                    }
                    synchronized (answer) {
                        answer.append(delta);
                    }
                    pushStreaming(assistantId);
                }

                @Override
                public void onThinking(String delta) {
                    if (indicator.isCanceled() || streamingThinking == null) {
                        return;
                    }
                    synchronized (answer) {
                        streamingThinking.append(delta);
                    }
                    pushStreaming(assistantId);
                }

                @Override
                public void onToolStart(String toolCallId, String toolName, String detail) {
                    JsonObject entry = new JsonObject();
                    entry.addProperty("title", toolName);
                    entry.addProperty("status", "running");
                    entry.addProperty("input", detail);
                    synchronized (answer) {
                        streamingTools.put(toolCallId, entry);
                    }
                    pushStreaming(assistantId);
                }

                @Override
                public void onToolEnd(String toolCallId, String output) {
                    synchronized (answer) {
                        JsonObject entry = streamingTools.get(toolCallId);
                        if (entry != null) {
                            entry.addProperty("status", "completed");
                            entry.addProperty("output", output);
                        }
                    }
                    pushStreaming(assistantId);
                }

                @Override
                public void onError(Throwable error) {
                    LOGGER.warn("direct agent failed", error);
                    synchronized (answer) {
                        if (answer.length() == 0) {
                            answer.append("请求失败：").append(describe(error));
                        }
                    }
                }
            }, this::approveTool);
            currentAgent.set(agent);
            try {
                agent.run(buildAgentHistory());
            } finally {
                currentAgent.set(null);
            }
        }

        /**
         * 组装直连 agent 的历史消息（保留 codeRefs 供多模态使用）
         */
        private JsonArray buildAgentHistory() {
            List<JsonObject> history = new ArrayList<>();
            synchronized (conversation) {
                for (JsonObject message : conversation) {
                    String content = JsonUtil.text(message, "content");
                    String role = JsonUtil.text(message, "role");
                    if (content.isEmpty() || (!"user".equals(role) && !"assistant".equals(role))) {
                        continue;
                    }
                    history.add(message.deepCopy());
                }
            }
            JsonArray result = new JsonArray();
            int start = Math.max(0, history.size() - 9);
            for (int i = start; i < history.size(); i++) {
                result.add(history.get(i));
            }
            return result;
        }

        /**
         * 当前这条用户消息附带的图片
         */
        private JsonArray currentImages() {
            synchronized (conversation) {
                for (int i = conversation.size() - 1; i >= 0; i--) {
                    JsonObject message = conversation.get(i);
                    if (!"user".equals(JsonUtil.text(message, "role"))) {
                        continue;
                    }
                    JsonArray images = JsonUtil.array(message, "codeRefs");
                    return images == null ? new JsonArray() : images;
                }
            }
            return new JsonArray();
        }

        /**
         * 工具执行前的确认：允许 / 始终允许 / 拒绝
         */
        private boolean approveTool(String toolName, String detail) {
            if (alwaysAllowedTools.contains(toolName)) {
                return true;
            }
            int choice = askPermission(toolName.isEmpty() ? "工具调用" : toolName, detail);
            if (choice == 1) {
                alwaysAllowedTools.add(toolName);
                return true;
            }
            return choice == 0;
        }

        /**
         * 记录工具调用状态，渲染成卡片
         */
        private void recordToolCall(JsonObject update, StringBuilder lock) {
            String toolCallId = JsonUtil.text(update, "toolCallId");
            if (toolCallId.isEmpty()) {
                return;
            }
            synchronized (lock) {
                JsonObject entry = streamingTools.computeIfAbsent(toolCallId, id -> new JsonObject());
                String title = JsonUtil.text(update, "title");
                if (!title.isEmpty()) {
                    entry.addProperty("title", title);
                }
                String status = JsonUtil.text(update, "status");
                if (!status.isEmpty()) {
                    entry.addProperty("status", status);
                }
                JsonElement rawInput = update.get("rawInput");
                if (rawInput != null && rawInput.isJsonObject()) {
                    String command = JsonUtil.text(rawInput.getAsJsonObject(), "command");
                    if (command.isEmpty()) {
                        command = JsonUtil.text(rawInput.getAsJsonObject(), "path");
                    }
                    if (!command.isEmpty()) {
                        entry.addProperty("input", command);
                    }
                }
                JsonElement content = update.get("content");
                if (content != null && content.isJsonArray()) {
                    String output = extractToolOutput(content.getAsJsonArray());
                    if (!output.isEmpty()) {
                        entry.addProperty("output", output);
                    }
                }
            }
        }

        private String extractToolOutput(JsonArray content) {
            StringBuilder output = new StringBuilder();
            for (JsonElement element : content) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonElement inner = element.getAsJsonObject().get("content");
                if (inner == null || !inner.isJsonObject()) {
                    continue;
                }
                String text = JsonUtil.text(inner.getAsJsonObject(), "text");
                if (!text.isEmpty()) {
                    output.append(text);
                }
            }
            return output.toString().trim();
        }

        /**
         * 组装当前展示内容：进展行 + 思考折叠块 + 工具卡片 + 正文。
         * 思考块语言后带 live 标记，页面据此显示一行跑马灯；结束后变成可展开的「已思考」。
         */
        private String composeAnswer(StringBuilder answer, int limit) {
            StringBuilder composed = new StringBuilder();
            synchronized (answer) {
                boolean live = streamingAssistantId != null;
                if (live) {
                    composed.append("```dsh-progress\n").append(currentProgress(answer)).append("\n```\n\n");
                }
                if (streamingThinking != null && streamingThinking.length() > 0) {
                    composed.append("```dsh-think").append(live ? " live" : "").append("\n")
                            .append(streamingThinking).append("\n```\n\n");
                }
                if (streamingTools != null) {
                    for (JsonObject tool : streamingTools.values()) {
                        composed.append("```dsh-tool\n").append(tool).append("\n```\n\n");
                    }
                }
                int visible = Math.min(Math.max(limit, 0), answer.length());
                composed.append(answer, 0, visible);
                if (live) {
                    composed.append(STREAMING_CURSOR);
                }
            }
            return composed.toString();
        }

        /**
         * 当前进展：正在执行的工具优先，否则按思考/正文状态给一句说明
         */
        private String currentProgress(StringBuilder answer) {
            if (streamingTools != null) {
                String running = null;
                for (JsonObject tool : streamingTools.values()) {
                    if (!"running".equals(JsonUtil.text(tool, "status"))) {
                        continue;
                    }
                    String title = JsonUtil.text(tool, "title");
                    String input = JsonUtil.text(tool, "input");
                    running = input.isEmpty() ? "正在执行 " + title : "正在执行 " + title + " · " + input;
                }
                if (running != null) {
                    return oneLine(running);
                }
            }
            if (answer.length() > 0) {
                return streamingThinking != null && streamingThinking.length() > 0
                        ? "正在生成回答…" : "正在输出…";
            }
            return "正在思考…";
        }

        private static String oneLine(String text) {
            String single = text.replace('\n', ' ').replace('\r', ' ').trim();
            return single.length() > 120 ? single.substring(0, 120) + "…" : single;
        }

        /**
         * 流式推送节流：页面每次都会重渲染整条消息，token 级直推会把 CEF 拖卡
         */
        private void pushStreaming(String assistantId) {
            long now = System.currentTimeMillis();
            if (now - lastPushAt.get() < STREAM_PUSH_INTERVAL_MS) {
                return;
            }
            lastPushAt.set(now);
            StringBuilder answer = streamingAnswer;
            if (answer == null || streamingAssistantId == null) {
                return;
            }
            pushAssistantContent(assistantId, composeAnswer(answer, Integer.MAX_VALUE), true);
        }

        /**
         * 工具执行前弹出确认框，仿 Trae 的三选项：允许 / 始终允许 / 拒绝
         */
        private String choosePermission(JsonObject request) {
            String title = "";
            String detail = "";
            JsonElement toolCallElement = request.get("toolCall");
            if (toolCallElement != null && toolCallElement.isJsonObject()) {
                JsonObject toolCall = toolCallElement.getAsJsonObject();
                title = JsonUtil.text(toolCall, "title");
                JsonElement rawInput = toolCall.get("rawInput");
                if (rawInput != null && rawInput.isJsonObject()) {
                    detail = JsonUtil.text(rawInput.getAsJsonObject(), "command");
                    if (detail.isEmpty()) {
                        detail = JsonUtil.text(rawInput.getAsJsonObject(), "path");
                    }
                }
            }
            if (!title.isEmpty() && alwaysAllowedTools.contains(title)) {
                String allowed = findOptionId(request, "allow_always", "allow");
                if (allowed != null) {
                    return allowed;
                }
            }

            int choice = askPermission(title.isEmpty() ? "工具调用" : title, detail);
            if (choice == 1) {
                if (!title.isEmpty()) {
                    alwaysAllowedTools.add(title);
                }
                String always = findOptionId(request, "allow_always", "allow");
                if (always != null) {
                    return always;
                }
            }
            if (choice == 0) {
                return findOptionId(request, "allow_once", "allow");
            }
            return findOptionId(request, "reject_once", "reject");
        }

        /**
         * 请求授权：在输入框上方渐进弹出授权卡片，等用户在页面上点按钮。
         * 页面尚未就绪（或窗口已关闭）时退回原生对话框。
         *
         * @return 0=允许 1=始终允许 2=拒绝
         */
        private int askPermission(String title, String detail) {
            if (!permissionUiReady || browser.getCefBrowser() == null) {
                return askPermissionNative(title, detail);
            }
            String id = UUID.randomUUID().toString();
            BlockingQueue<String> decisions = new ArrayBlockingQueue<>(1);
            pendingPermissions.put(id, decisions);

            JsonObject request = new JsonObject();
            request.addProperty("id", id);
            request.addProperty("title", title);
            request.addProperty("detail", detail);
            executeJs("window.__dshAskPermission && window.__dshAskPermission(" + request + ")");

            try {
                String decision = decisions.poll(PERMISSION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                if (decision == null) {
                    return 2;
                }
                return switch (decision) {
                    case "allow" -> 0;
                    case "always" -> 1;
                    default -> 2;
                };
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return 2;
            } finally {
                pendingPermissions.remove(id);
                executeJs("window.__dshHidePermission && window.__dshHidePermission(" + JsonUtil.GSON.toJson(id) + ")");
            }
        }

        /**
         * 切换模型：只接受当前客户端模型列表里的名字，切换后回推一次状态
         */
        private void switchModel(JsonElement payload) {
            if (payload == null || !payload.isJsonObject()) {
                return;
            }
            String model = JsonUtil.text(payload.getAsJsonObject(), "model");
            if (model.isEmpty()) {
                return;
            }
            ApiKeySettings settings = ApiKeySettings.getInstance();
            String client = settings.getSelectedClient();
            boolean known = false;
            for (String candidate : settings.getModulesForClient(client)) {
                if (model.equals(candidate)) {
                    known = true;
                    break;
                }
            }
            if (!known) {
                return;
            }
            settings.setSelectedModule(model);
            LOGGER.info("switch model to " + model);
            pushModels();
        }

        /**
         * 设置页面保存后刷新模型下拉；配置变化后 dsh 进程会在下次提问时按新配置重启
         */
        private void onSettingsChanged() {
            ApplicationManager.getApplication().invokeLater(this::pushModels);
        }

        /**
         * 把当前模型和可选模型推到页面，页面据此渲染切换入口
         */
        private void pushModels() {
            ApiKeySettings settings = ApiKeySettings.getInstance();
            String current = settings.getSelectedModule();
            JsonArray models = new JsonArray();
            for (String model : settings.getModulesForClient(settings.getSelectedClient())) {
                models.add(model);
            }
            if (models.size() == 0) {
                models.add(current);
            }
            JsonObject payload = new JsonObject();
            payload.addProperty("current", current);
            payload.add("models", models);
            executeJs("window.__dshSetModels && window.__dshSetModels(" + payload + ")");
        }

        /**
         * 页面按钮回执：把决策交给正在等待的授权请求
         */
        private void resolvePermission(JsonElement payload) {
            if (payload == null || !payload.isJsonObject()) {
                return;
            }
            JsonObject object = payload.getAsJsonObject();
            String id = JsonUtil.text(object, "id");
            String decision = JsonUtil.text(object, "decision");
            BlockingQueue<String> decisions = pendingPermissions.get(id);
            if (decisions != null) {
                decisions.offer(decision.isEmpty() ? "deny" : decision);
            }
        }

        /**
         * 停止生成或收尾时，把还挂着的授权请求一律按拒绝处理，避免后台线程一直等
         */
        private void cancelPendingPermissions() {
            for (BlockingQueue<String> decisions : pendingPermissions.values()) {
                decisions.offer("deny");
            }
            pendingPermissions.clear();
            executeJs("window.__dshHidePermission && window.__dshHidePermission()");
        }

        /**
         * 兜底：页面不可用时仍用原生对话框
         */
        private int askPermissionNative(String title, String detail) {
            StringBuilder message = new StringBuilder("AI 请求执行：").append(title);
            if (!detail.isEmpty()) {
                message.append("\n\n").append(detail);
            }
            int[] choice = {2};
            String messageText = message.toString();
            ApplicationManager.getApplication().invokeAndWait(() -> choice[0] = Messages.showDialog(
                    project, messageText, "需要你的授权",
                    new String[]{"允许", "始终允许", "拒绝"}, 0, Messages.getQuestionIcon()));
            return choice[0];
        }

        /**
         * 在权限选项里按 kind 精确匹配，失败时退化为前缀匹配
         */
        private static String findOptionId(JsonObject request, String exactKind, String fallbackKindPrefix) {
            JsonElement optionsElement = request.get("options");
            if (optionsElement == null || !optionsElement.isJsonArray()) {
                return null;
            }
            String fallback = null;
            for (JsonElement element : optionsElement.getAsJsonArray()) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject option = element.getAsJsonObject();
                String kind = JsonUtil.text(option, "kind");
                String optionId = JsonUtil.text(option, "optionId");
                if (optionId.isEmpty()) {
                    continue;
                }
                if (kind.equals(exactKind)) {
                    return optionId;
                }
                if (fallback == null && kind.startsWith(fallbackKindPrefix)) {
                    fallback = optionId;
                }
            }
            return fallback;
        }

        private void stopGeneration() {
            if (acpClient != null && acpSessionId != null) {
                acpClient.cancel(acpSessionId);
            }
            DirectAgent agent = currentAgent.get();
            if (agent != null) {
                agent.cancel();
            }
            ProgressIndicator indicator = currentIndicator.get();
            if (indicator != null) {
                indicator.cancel();
            }
            cancelPendingPermissions();
        }

        private void deleteMessage(JsonElement payload) {
            String id = payload != null && payload.isJsonObject()
                    ? JsonUtil.text(payload.getAsJsonObject(), "id") : "";
            if (id.isEmpty()) {
                return;
            }
            synchronized (conversation) {
                conversation.removeIf(m -> id.equals(JsonUtil.text(m, "id")));
            }
            pushConversation();
        }

        /**
         * 重新生成：丢掉最后一条回答，用最后一条用户提问重新请求
         */
        private void regenerate() {
            String question;
            synchronized (conversation) {
                if (conversation.isEmpty()) {
                    return;
                }
                JsonObject last = conversation.get(conversation.size() - 1);
                if ("assistant".equals(JsonUtil.text(last, "role"))) {
                    conversation.remove(conversation.size() - 1);
                }
                question = null;
                for (int i = conversation.size() - 1; i >= 0; i--) {
                    JsonObject message = conversation.get(i);
                    if ("user".equals(JsonUtil.text(message, "role"))) {
                        question = JsonUtil.text(message, "content");
                        break;
                    }
                }
            }
            if (question == null || question.isEmpty()) {
                return;
            }

            JsonObject assistantMessage = newMessage("assistant", "", true);
            synchronized (conversation) {
                conversation.add(assistantMessage);
            }
            pushConversation();
            startGeneration(question, JsonUtil.text(assistantMessage, "id"));
        }

        private JsonObject newMessage(String role, String content, boolean streaming) {
            JsonObject message = new JsonObject();
            message.addProperty("id", newId());
            message.addProperty("status", "ok");
            message.addProperty("role", role);
            message.addProperty("username", "assistant".equals(role)
                    ? "DevPilot" : System.getProperty("user.name", "User"));
            message.addProperty("avatar", avatarDataUrl(role));
            message.addProperty("time", System.currentTimeMillis());
            message.addProperty("streaming", streaming);
            message.add("actions", new JsonArray());
            message.addProperty("content", content);
            return message;
        }

        /**
         * 聊天头像直接用图标资源：助手用插件 logo，用户用人像
         */
        private static String avatarDataUrl(String role) {
            String resource = "assistant".equals(role) ? "/icons/git-commit-logo.svg" : "/icons/user-avatar.svg";
            String cached = AVATAR_CACHE.get(resource);
            if (cached != null) {
                return cached;
            }
            String dataUrl = "";
            try (InputStream is = WebChatWindowFactory.class.getResourceAsStream(resource)) {
                if (is != null) {
                    dataUrl = "data:image/svg+xml;base64," + Base64.getEncoder().encodeToString(is.readAllBytes());
                }
            } catch (IOException | RuntimeException ignored) {
                // 读不到时留空，页面会用自带默认头像
            }
            AVATAR_CACHE.put(resource, dataUrl);
            return dataUrl;
        }

        private String newId() {
            return UUID.randomUUID().toString().substring(0, 7);
        }

        private void pushAssistantContent(String assistantId, String content, boolean streaming) {
            setAssistantContent(assistantId, content, streaming);
        }

        private void setAssistantContent(String assistantId, String content, boolean streaming) {
            synchronized (conversation) {
                for (JsonObject message : conversation) {
                    if (assistantId.equals(JsonUtil.text(message, "id"))) {
                        message.addProperty("content", content);
                        message.addProperty("streaming", streaming);
                        break;
                    }
                }
            }
            if (streaming && System.currentTimeMillis() - lastPushTime < PUSH_INTERVAL_MS) {
                return;
            }
            lastPushTime = System.currentTimeMillis();
            pushConversation();
        }

        private void pushConversation() {
            persistSession();
            JsonArray messages = new JsonArray();
            synchronized (conversation) {
                for (JsonObject message : conversation) {
                    JsonObject copy = message.deepCopy();
                    if (JsonUtil.text(copy, "avatar").isEmpty()) {
                        copy.addProperty("avatar", avatarDataUrl(JsonUtil.text(copy, "role")));
                    }
                    messages.add(copy);
                }
            }
            JsonObject envelope = new JsonObject();
            envelope.addProperty("command", CMD_RENDER_CHAT_CONVERSATION);
            envelope.add("payload", messages);
            executeJs("window.receiveFromIntelliJ(" + envelope + ")");
        }

        private void sendTheme() {
            JsonObject payload = new JsonObject();
            payload.addProperty("theme", currentTheme());
            JsonObject envelope = new JsonObject();
            envelope.addProperty("command", CMD_THEME_CHANGED);
            envelope.add("payload", payload);
            executeJs("window.receiveFromIntelliJ(" + envelope + ")");
        }

        private String currentTheme() {
            return com.intellij.util.ui.UIUtil.isUnderDarcula() ? "dark" : "light";
        }

        private void executeJs(String script) {
            try {
                if (browser.getCefBrowser() != null) {
                    browser.getCefBrowser().executeJavaScript(script, "about:blank", 0);
                }
            } catch (Exception ignored) {
                // 页面尚未加载完成时忽略
            }
        }

        @Override
        public void dispose() {
            ApiKeySettings.getInstance().removeChangeListener(settingsListener);
            if (busConnection != null) {
                busConnection.disconnect();
            }
            synchronized (this) {
                if (acpClient != null) {
                    acpClient.close();
                    acpClient = null;
                }
            }
            // 窗口关闭时唤醒还挂着的授权请求，避免后台线程一直等
            for (BlockingQueue<String> decisions : pendingPermissions.values()) {
                decisions.offer("deny");
            }
            pendingPermissions.clear();
            query.dispose();
            browser.dispose();
        }
    }
}
