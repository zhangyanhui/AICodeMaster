package com.yohannzhang.aigit.ui;

import com.intellij.ide.ui.LafManagerListener;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationInfo;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.ide.CopyPasteManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.content.Content;
import com.intellij.ui.jcef.JBCefApp;
import com.intellij.ui.jcef.JBCefBrowser;
import com.intellij.ui.jcef.JBCefClient;
import com.intellij.ui.JBColor;
import com.intellij.util.ui.UIUtil;
import com.yohannzhang.aigit.dsh.DshRuntime;
import com.yohannzhang.aigit.dsh.DshWebServer;
import org.cef.CefSettings;
import org.cef.browser.CefBrowser;
import org.cef.browser.CefFrame;
import org.cef.handler.CefDisplayHandler;
import org.cef.handler.CefDisplayHandlerAdapter;
import org.cef.handler.CefLoadHandler;
import org.cef.handler.CefLoadHandlerAdapter;
import org.cef.handler.CefRequestHandler;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 工具窗口：直接加载 dsh 自带的 Web UI（`dsh --profile web`），
 * 前端、模型与接口地址全部复用 dsh 自己的配置，插件不再维护第二套设置。
 */
public class DshWebWindowFactory implements ToolWindowFactory {

    private static final Logger LOGGER = Logger.getInstance(DshWebWindowFactory.class);

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        toolWindow.setStripeTitle("DSH Pilot");
        DshWebPanel panel = new DshWebPanel(project);
        Content content = toolWindow.getContentManager().getFactory().createContent(panel, "", false);
        content.setDisposer(panel);
        toolWindow.getContentManager().addContent(content);
    }

    private static final class DshWebPanel extends JPanel implements Disposable {

        private final Project project;
        private final JPanel centerPanel;
        private final JPanel actionsPanel;
        private final JButton retryButton;
        private final JButton copyButton;
        private final AtomicBoolean starting = new AtomicBoolean(false);
        private final AtomicInteger startGeneration = new AtomicInteger();
        private final List<String> consoleErrors = Collections.synchronizedList(new ArrayList<>());
        private volatile JBCefBrowser browser;
        private volatile CefLoadHandler loadHandler;
        private volatile CefDisplayHandler displayHandler;
        private volatile CefRequestHandler requestHandler;
        private volatile JcefLegacyCompat.LegacyRequestHandler compatHandler;
        private volatile DshWebServer server;
        private volatile boolean disposed;
        private volatile boolean webLoaded;
        private volatile boolean showingSwingPage;
        private volatile String currentTitle;
        private volatile String currentDetail = "";
        private volatile boolean currentError;
        private volatile String lastDiagnostics = "";
        private volatile String lastExecutable;
        private JPanel swingPage;
        private JLabel swingTitleLabel;
        private JTextArea swingDetailArea;

        private DshWebPanel(Project project) {
            super(new BorderLayout());
            this.project = project;

            centerPanel = new JPanel(new BorderLayout());
            centerPanel.setBackground(UIUtil.getPanelBackground());
            add(centerPanel, BorderLayout.CENTER);

            retryButton = new JButton("重试启动");
            retryButton.addActionListener(e -> retryStart());
            copyButton = new JButton("复制诊断信息");
            copyButton.addActionListener(e -> copyDiagnostics());
            actionsPanel = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 8));
            actionsPanel.setOpaque(false);
            actionsPanel.add(retryButton);
            actionsPanel.add(copyButton);
            actionsPanel.setVisible(false);
            add(actionsPanel, BorderLayout.SOUTH);

            setBackground(UIUtil.getPanelBackground());
            ApplicationManager.getApplication().getMessageBus().connect(this).subscribe(
                    LafManagerListener.TOPIC,
                    (LafManagerListener) source -> ApplicationManager.getApplication()
                            .invokeLater(this::refreshPageTheme));

            if (!jcefSupported()) {
                String detail = jcefUnsupportedMessage();
                lastDiagnostics = buildDiagnostics(detail, null);
                showSwingPage("dsh Web 无法加载", detail, true, true);
                return;
            }

            // 先起 dsh 后台进程，让进程冷启动与 JCEF 初始化并行
            startServer();
            if (!initBrowser()) {
                closeServer();
                lastDiagnostics = buildDiagnostics(currentDetail, lastExecutable);
                showSwingPage("JCEF 初始化失败", currentDetail, true, true);
                return;
            }
            try {
                showPage("正在启动 dsh Web…", "首次启动需要准备 profile，请稍候", false, false);
            } catch (RuntimeException | LinkageError e) {
                LOGGER.warn("加载占位页失败", e);
                lastDiagnostics = buildDiagnostics("加载占位页失败: " + e, lastExecutable);
                showSwingPage("JCEF 初始化失败", currentDetail, true, true);
            }
        }

        private static boolean jcefSupported() {
            try {
                return JBCefApp.isSupported();
            } catch (Throwable t) {
                LOGGER.warn("检查 JCEF 支持失败", t);
                return false;
            }
        }

        private static String jcefUnsupportedMessage() {
            return "当前 IDE 未启用或无法初始化 JCEF 内嵌浏览器，dsh Web 窗口无法显示。\n"
                    + "请确认使用 JetBrains Runtime，并在 Registry 中启用 ide.browser.jcef.enabled；"
                    + "也可以升级 IDE 后重试。";
        }

        private boolean initBrowser() {
            try {
                JBCefClient client = JBCefApp.getInstance().createClient();
                JBCefBrowser created = new JBCefBrowser(client, "about:blank");
                CefLoadHandler handler = new CefLoadHandlerAdapter() {
                    @Override
                    public void onLoadEnd(CefBrowser cefBrowser, CefFrame frame, int httpStatusCode) {
                        if (disposed || !webLoaded || (frame != null && !frame.isMain())) {
                            return;
                        }
                        ApplicationManager.getApplication().invokeLater(() -> {
                            if (!disposed && webLoaded) {
                                injectAutoSelect();
                            }
                        });
                    }

                    @Override
                    public void onLoadError(CefBrowser cefBrowser, CefFrame frame, ErrorCode errorCode,
                                            String errorText, String failedUrl) {
                        if (disposed || !webLoaded || (frame != null && !frame.isMain())) {
                            return;
                        }
                        if (errorCode == ErrorCode.ERR_ABORTED) {
                            return;
                        }
                        String message = "页面加载失败（" + errorCode + "）：" + errorText;
                        LOGGER.warn("[dsh web] " + message);
                        lastDiagnostics = buildDiagnostics(message, lastExecutable);
                        ApplicationManager.getApplication().invokeLater(() -> {
                            if (!disposed) {
                                showPage("dsh Web 页面加载失败", message, true, true);
                            }
                        });
                    }
                };
                loadHandler = handler;
                created.getJBCefClient().addLoadHandler(handler, created.getCefBrowser());

                CefDisplayHandler display = new CefDisplayHandlerAdapter() {
                    @Override
                    public boolean onConsoleMessage(CefBrowser cefBrowser, CefSettings.LogSeverity level,
                                                    String message, String source, int line) {
                        if (level == CefSettings.LogSeverity.LOGSEVERITY_ERROR
                                || level == CefSettings.LogSeverity.LOGSEVERITY_FATAL) {
                            String text = message + " (" + source + ":" + line + ")";
                            LOGGER.warn("[dsh web console] " + sanitize(text));
                            recordConsoleError(text);
                        }
                        return false;
                    }
                };
                displayHandler = display;
                created.getJBCefClient().addDisplayHandler(display, created.getCefBrowser());

                // 2021.3 的 JCEF 是 Chromium 89，无法解析 dsh 前端的新语法，
                // 通过资源拦截把脚本改写成旧内核可执行的形式，避免白屏
                if (JcefLegacyCompat.needsLegacySupport()) {
                    JcefLegacyCompat.LegacyRequestHandler compat = new JcefLegacyCompat.LegacyRequestHandler();
                    compatHandler = compat;
                    requestHandler = compat;
                    created.getJBCefClient().addRequestHandler(compat, created.getCefBrowser());
                    LOGGER.info("检测到旧版 JCEF（Chromium " + JcefLegacyCompat.chromiumVersionText()
                            + "），启用 dsh Web 前端兼容模式");
                }

                Component browserComponent = created.getComponent();
                if (browserComponent instanceof JComponent) {
                    browserComponent.setBackground(UIUtil.getPanelBackground());
                }
                browser = created;
                showingSwingPage = false;
                centerPanel.removeAll();
                centerPanel.add(browserComponent, BorderLayout.CENTER);
                centerPanel.revalidate();
                centerPanel.repaint();
                return true;
            } catch (RuntimeException | LinkageError e) {
                LOGGER.warn("JCEF 初始化失败", e);
                currentTitle = "JCEF 初始化失败";
                currentDetail = "当前 IDE 的 JCEF（内嵌浏览器）初始化失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
                return false;
            }
        }

        private void injectAutoSelect() {
            JBCefBrowser current = browser;
            String script = autoSelectScript();
            if (current == null || current.getCefBrowser() == null || script.isEmpty()) {
                return;
            }
            try {
                current.getCefBrowser().executeJavaScript(script, "about:blank", 0);
            } catch (Exception e) {
                LOGGER.info("注入自动选工作区脚本失败: " + e.getMessage());
            }
        }

        /**
         * 注入脚本：页面停在「选择一个工作区」时，自动点开同名工作区条目。
         * 纯 DOM 操作，找不到就什么都不做，不影响用户手动选择。
         */
        private String autoSelectScript() {
            String basePath = project.getBasePath();
            if (basePath == null || basePath.isBlank()) {
                return "";
            }
            java.nio.file.Path root = Paths.get(basePath);
            java.nio.file.Path name = root.getFileName();
            String title = name == null ? basePath : name.toString();
            return "(function(){"
                    + "if(window.__dshAutoWorkspace)return;window.__dshAutoWorkspace=true;"
                    + "var title=" + new com.google.gson.JsonPrimitive(title) + ";"
                    + "var picked=false,expanded=false,sawSelector=false,ticks=0;"
                    + "function hasSelector(){"
                    + "if(!document.body)return false;"
                    + "var text=document.body.innerText||\"\";"
                    + "return text.indexOf(\"选择一个工作区\")>=0||text.indexOf(\"Select a workspace\")>=0;}"
                    + "function expandRail(){"
                    + "if(expanded)return;"
                    + "var nodes=document.querySelectorAll('[aria-label],button');"
                    + "for(var i=0;i<nodes.length;i++){"
                    + "var label=(nodes[i].getAttribute('aria-label')||nodes[i].textContent||'').trim();"
                    + "if(label.indexOf('打开侧边栏')>=0||label.toLowerCase().indexOf('open sidebar')>=0){"
                    + "nodes[i].click();expanded=true;return;}}}"
                    + "function matches(el){"
                    + "var aria=(el.getAttribute('aria-label')||'').trim();"
                    + "if(aria===title)return true;"
                    + "var own='';"
                    + "for(var n=el.firstChild;n;n=n.nextSibling){if(n.nodeType===3)own+=n.nodeValue;}"
                    + "if(own.trim()===title)return true;"
                    + "return el.textContent.trim()===title;}"
                    + "function stop(){"
                    + "if(timer)clearInterval(timer);"
                    + "if(observer)observer.disconnect();}"
                    + "function pick(){"
                    + "if(picked)return;"
                    + "if(!hasSelector()){"
                    + "if(sawSelector&&document.querySelector('[role=\"treeitem\"]')){picked=true;stop();}"
                    + "return;}"
                    + "sawSelector=true;"
                    + "var items=document.querySelectorAll('[role=\"treeitem\"]');"
                    + "for(var i=0;i<items.length;i++){"
                    + "if(matches(items[i])){picked=true;items[i].click();stop();return;}}"
                    + "expandRail();}"
                    + "var timer=setInterval(function(){"
                    + "if(ticks++>150){stop();return;}pick();},200);"
                    + "var observer=new MutationObserver(pick);"
                    + "if(document.body)observer.observe(document.body,{childList:true,subtree:true});"
                    + "pick();"
                    + "})();";
        }

        private void retryStart() {
            if (disposed) {
                return;
            }
            DshRuntime.resetCache();
            lastDiagnostics = "";
            consoleErrors.clear();
            closeServer();

            if (browser == null) {
                showPage("正在启动 dsh Web…", "正在重新检测 JCEF 并启动，请稍候", false, false);
                if (!jcefSupported()) {
                    String detail = jcefUnsupportedMessage();
                    lastDiagnostics = buildDiagnostics(detail, null);
                    showSwingPage("dsh Web 无法加载", detail, true, true);
                    return;
                }
                if (!initBrowser()) {
                    lastDiagnostics = buildDiagnostics(currentDetail, lastExecutable);
                    showSwingPage("JCEF 初始化失败", currentDetail, true, true);
                    return;
                }
            }
            showPage("正在启动 dsh Web…", "正在重新检测 dsh 并启动，请稍候", false, false);
            startServer();
        }

        /**
         * 起 dsh web 并把带 token 的地址交给 JCEF
         */
        private void startServer() {
            if (disposed || !starting.compareAndSet(false, true)) {
                return;
            }
            final int generation = startGeneration.incrementAndGet();
            ApplicationManager.getApplication().executeOnPooledThread(() -> {
                String executable = null;
                try {
                    executable = DshRuntime.executable();
                    lastExecutable = executable;
                    if (executable == null || executable.isBlank()) {
                        throw new IllegalStateException(DshRuntime.notFoundMessage());
                    }
                    String basePath = project.getBasePath();
                    Path workingDir = basePath == null ? Paths.get("") : Paths.get(basePath);
                    DshWebServer started = DshWebServer.start(workingDir, executable);
                    if (disposed || generation != startGeneration.get()) {
                        started.close();
                        return;
                    }
                    server = started;
                    String url = started.getUrl();
                    ApplicationManager.getApplication().invokeLater(() -> {
                        if (disposed || generation != startGeneration.get()) {
                            return;
                        }
                        JcefLegacyCompat.LegacyRequestHandler compat = compatHandler;
                        if (compat != null) {
                            compat.setServerUrl(url);
                        }
                        webLoaded = true;
                        currentTitle = null;
                        currentDetail = "";
                        currentError = false;
                        actionsPanel.setVisible(false);
                        JBCefBrowser current = browser;
                        if (current != null) {
                            current.loadURL(url);
                        }
                    });
                } catch (Exception e) {
                    LOGGER.warn("dsh web 启动失败", e);
                    String message = e.getMessage() == null ? e.toString() : e.getMessage();
                    lastDiagnostics = buildDiagnostics(message, executable);
                    ApplicationManager.getApplication().invokeLater(() -> {
                        if (disposed || generation != startGeneration.get()) {
                            return;
                        }
                        showPage("dsh Web 启动失败", message, true, true);
                    });
                } finally {
                    starting.set(false);
                }
            });
        }

        private void showPage(String title, String detail, boolean error, boolean showActions) {
            currentTitle = title;
            currentDetail = detail == null ? "" : detail;
            currentError = error;
            webLoaded = false;
            actionsPanel.setVisible(showActions);
            JBCefBrowser current = browser;
            if (current == null) {
                showSwingPage(title, currentDetail, error, showActions);
                return;
            }
            if (showingSwingPage) {
                showingSwingPage = false;
                centerPanel.removeAll();
                Component component = current.getComponent();
                if (component != null) {
                    centerPanel.add(component, BorderLayout.CENTER);
                }
                centerPanel.revalidate();
                centerPanel.repaint();
            }
            current.loadHTML(page(title, currentDetail, error));
        }

        private void showSwingPage(String title, String detail, boolean error, boolean showActions) {
            currentTitle = title;
            currentDetail = detail == null ? "" : detail;
            currentError = error;
            webLoaded = false;
            actionsPanel.setVisible(showActions);
            if (swingPage == null) {
                swingPage = buildSwingPage();
            }
            swingTitleLabel.setText(title);
            swingDetailArea.setText(currentDetail);
            swingDetailArea.setCaretPosition(0);
            applySwingTheme();
            showingSwingPage = true;
            centerPanel.removeAll();
            centerPanel.add(swingPage, BorderLayout.CENTER);
            centerPanel.revalidate();
            centerPanel.repaint();
        }

        private JPanel buildSwingPage() {
            JPanel pagePanel = new JPanel(new GridBagLayout());
            pagePanel.setBorder(new EmptyBorder(24, 24, 24, 24));
            JPanel box = new JPanel();
            box.setLayout(new BoxLayout(box, BoxLayout.Y_AXIS));
            box.setOpaque(false);
            swingTitleLabel = new JLabel("", SwingConstants.CENTER);
            swingTitleLabel.setAlignmentX(Component.CENTER_ALIGNMENT);
            swingDetailArea = new JTextArea();
            swingDetailArea.setEditable(false);
            swingDetailArea.setOpaque(false);
            swingDetailArea.setLineWrap(true);
            swingDetailArea.setWrapStyleWord(true);
            swingDetailArea.setBorder(null);
            swingDetailArea.setRows(3);
            swingDetailArea.setColumns(42);
            swingDetailArea.setAlignmentX(Component.CENTER_ALIGNMENT);
            box.add(swingTitleLabel);
            box.add(Box.createVerticalStrut(10));
            box.add(swingDetailArea);
            pagePanel.add(box);
            return pagePanel;
        }

        private void applySwingTheme() {
            if (swingPage == null || swingTitleLabel == null || swingDetailArea == null) {
                return;
            }
            Color background = UIUtil.getPanelBackground();
            Color muted = UIUtil.getContextHelpForeground();
            Color accent = currentError
                    ? JBColor.namedColor("Notification.errorForeground", new Color(0xC7222D))
                    : JBColor.namedColor("Link.activeForeground", new Color(0x2470B3));
            Font font = UIUtil.getLabelFont();
            int fontSize = Math.max(12, font.getSize());
            swingPage.setBackground(background);
            swingTitleLabel.setFont(font.deriveFont(Font.BOLD, fontSize + 1f));
            swingTitleLabel.setForeground(accent);
            swingDetailArea.setFont(font.deriveFont((float) Math.max(12, fontSize - 1)));
            swingDetailArea.setForeground(muted);
            swingDetailArea.setBackground(background);
        }

        /**
         * 主题切换时刷新占位页/错误页，已加载的 dsh Web 页面保持不动
         */
        private void refreshPageTheme() {
            if (disposed) {
                return;
            }
            Color background = UIUtil.getPanelBackground();
            setBackground(background);
            centerPanel.setBackground(background);
            JBCefBrowser current = browser;
            Component component = current == null ? null : current.getComponent();
            if (component != null) {
                component.setBackground(background);
            }
            if (showingSwingPage) {
                applySwingTheme();
                return;
            }
            String title = currentTitle;
            if (!webLoaded && title != null && current != null) {
                current.loadHTML(page(title, currentDetail, currentError));
            }
        }

        private void recordConsoleError(String message) {
            String clean = sanitize(message);
            if (clean.length() > 400) {
                clean = clean.substring(0, 400) + "…";
            }
            synchronized (consoleErrors) {
                consoleErrors.add(clean);
                while (consoleErrors.size() > 5) {
                    consoleErrors.remove(0);
                }
            }
        }

        private String recentConsoleErrors() {
            synchronized (consoleErrors) {
                if (consoleErrors.isEmpty()) {
                    return "";
                }
                StringBuilder sb = new StringBuilder();
                for (String error : consoleErrors) {
                    if (sb.length() > 0) {
                        sb.append('\n');
                    }
                    sb.append("- ").append(error);
                }
                return sb.toString();
            }
        }

        private void copyDiagnostics() {
            String text = lastDiagnostics;
            if (text == null || text.isBlank()) {
                text = buildDiagnostics(currentDetail, lastExecutable);
            }
            CopyPasteManager.getInstance().setContents(new StringSelection(text));
            Messages.showInfoMessage(project, "诊断信息已复制到剪贴板", "DSH Pilot");
        }

        private String buildDiagnostics(String message, String executable) {
            StringBuilder sb = new StringBuilder();
            sb.append("DSH Pilot 诊断信息\n");
            sb.append("操作系统: ").append(System.getProperty("os.name", ""))
                    .append(' ').append(System.getProperty("os.version", "")).append('\n');
            try {
                ApplicationInfo info = ApplicationInfo.getInstance();
                sb.append("IDE: ").append(info.getFullVersion())
                        .append(" (").append(info.getBuild().asString()).append(")\n");
            } catch (Throwable ignored) {
                // 获取 IDE 版本失败不影响诊断
            }
            sb.append("JCEF Chromium: ").append(JcefLegacyCompat.chromiumVersionText()).append('\n');
            sb.append("前端兼容模式: ").append(compatHandler != null ? "已启用" : "未启用").append('\n');
            sb.append("dsh 路径: ")
                    .append(executable == null || executable.isBlank() ? "未找到" : executable).append('\n');
            appendEnv(sb, "DSH_PATH");
            appendEnv(sb, "DSH_HOME");
            sb.append("错误信息: ").append(sanitize(message == null ? "" : message));
            String errors = recentConsoleErrors();
            if (!errors.isEmpty()) {
                sb.append("\n浏览器控制台错误:\n").append(errors);
            }
            return sb.toString();
        }

        private static void appendEnv(StringBuilder sb, String name) {
            String value = System.getenv(name);
            if (value != null && !value.isBlank()) {
                sb.append(name).append(": ").append(value.trim()).append('\n');
            }
        }

        private static String sanitize(String text) {
            if (text == null) {
                return "";
            }
            return text.replaceAll("(?i)([?&]token=)[^&\\s]+", "$1***");
        }

        /**
         * 启动中/失败时的占位页，颜色、字体跟随当前 IDE 主题
         */
        private static String page(String title, String detail, boolean error) {
            Color background = UIUtil.getPanelBackground();
            Color foreground = UIUtil.getLabelForeground();
            Color muted = UIUtil.getContextHelpForeground();
            Color accent = error
                    ? JBColor.namedColor("Notification.errorForeground", new Color(0xC7222D))
                    : JBColor.namedColor("Link.activeForeground", new Color(0x2470B3));
            Font font = UIUtil.getLabelFont();
            int fontSize = Math.max(12, font.getSize());
            String family = font.getFamily()
                    .replace("'", "").replace("\"", "").replace("<", "").replace(">", "");
            String fontStack = "'" + family + "',-apple-system,'PingFang SC','Microsoft YaHei',sans-serif";
            return "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><style>"
                    + "html,body{height:100%;margin:0;background:" + hex(background) + ";color:" + hex(foreground)
                    + ";font:" + fontSize + "px/1.6 " + fontStack + "}"
                    + ".box{height:100%;display:flex;flex-direction:column;align-items:center;"
                    + "justify-content:center;gap:10px;padding:24px;box-sizing:border-box;text-align:center}"
                    + ".title{font-size:" + (fontSize + 1) + "px;font-weight:600;color:" + hex(accent) + "}"
                    + ".detail{font-size:" + Math.max(12, fontSize - 1) + "px;color:" + hex(muted)
                    + ";max-width:520px;word-break:break-word;white-space:pre-wrap}"
                    + "</style></head><body><div class=\"box\"><div class=\"title\">" + escape(title)
                    + "</div><div class=\"detail\">" + escape(detail) + "</div></div></body></html>";
        }

        private static String hex(Color color) {
            Color value = color == null ? Color.GRAY : color;
            return String.format("#%02x%02x%02x", value.getRed(), value.getGreen(), value.getBlue());
        }

        private static String escape(String text) {
            if (text == null) {
                return "";
            }
            return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        }

        private void closeServer() {
            startGeneration.incrementAndGet();
            DshWebServer current = server;
            server = null;
            if (current != null) {
                current.close();
            }
        }

        @Override
        public void dispose() {
            disposed = true;
            closeServer();
            JBCefBrowser current = browser;
            browser = null;
            if (current != null) {
                CefBrowser cefBrowser = current.getCefBrowser();
                if (cefBrowser != null) {
                    CefLoadHandler lh = loadHandler;
                    loadHandler = null;
                    if (lh != null) {
                        try {
                            current.getJBCefClient().removeLoadHandler(lh, cefBrowser);
                        } catch (Exception ignored) {
                            // 浏览器已销毁时忽略
                        }
                    }
                    CefDisplayHandler dh = displayHandler;
                    displayHandler = null;
                    if (dh != null) {
                        try {
                            current.getJBCefClient().removeDisplayHandler(dh, cefBrowser);
                        } catch (Exception ignored) {
                            // 浏览器已销毁时忽略
                        }
                    }
                    CefRequestHandler rh = requestHandler;
                    requestHandler = null;
                    if (rh != null) {
                        try {
                            current.getJBCefClient().removeRequestHandler(rh, cefBrowser);
                        } catch (Exception ignored) {
                            // 浏览器已销毁时忽略
                        }
                    }
                }
                current.dispose();
            }
            JcefLegacyCompat.LegacyRequestHandler compat = compatHandler;
            compatHandler = null;
            if (compat != null) {
                compat.clear();
            }
        }
    }
}
