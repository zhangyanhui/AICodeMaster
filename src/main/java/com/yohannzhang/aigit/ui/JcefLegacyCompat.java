package com.yohannzhang.aigit.ui;

import com.intellij.openapi.diagnostic.Logger;
import org.cef.CefApp;
import org.cef.browser.CefBrowser;
import org.cef.browser.CefFrame;
import org.cef.callback.CefCallback;
import org.cef.handler.CefRequestHandlerAdapter;
import org.cef.handler.CefResourceHandler;
import org.cef.handler.CefResourceHandlerAdapter;
import org.cef.handler.CefResourceRequestHandler;
import org.cef.handler.CefResourceRequestHandlerAdapter;
import org.cef.misc.BoolRef;
import org.cef.misc.IntRef;
import org.cef.misc.StringRef;
import org.cef.network.CefRequest;
import org.cef.network.CefResponse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 兼容旧版 JCEF（Chromium &lt; 94）：dsh Web 前端使用了 class static block、
 * Object.hasOwn、Array/String.prototype.at、Promise.withResolvers、AbortSignal.any
 * 等较新的语法和 API，2021.3 自带 JCEF（Chromium 89）会解析失败或运行报错导致白屏。
 * 这里通过 CEF 资源拦截在本地改写 JS：静态块转为静态字段 IIFE，无法解析的 v 正则降级
 * 为 u 模式，并在脚本开头注入最小 polyfill。
 */
final class JcefLegacyCompat {

    private static final Logger LOGGER = Logger.getInstance(JcefLegacyCompat.class);
    private static final int MIN_CHROME_WITH_STATIC_BLOCK = 94;

    // dsh PDF 预览 chunk 中的 linkify 正则在 Chromium 112+ 才支持 v flag，
    // 替换为语义等价的 u 模式写法，避免 Chromium 89 整段脚本解析失败。
    private static final String PDF_LINKIFY_V_REGEX =
            "/\\b(?:https?:\\/\\/|mailto:|www\\.)(?:[\\S--[\\p{P}<>]]|\\/|[\\S--[\\[\\]]]+[\\S--[\\p{P}<>]])+"
                    + "|(?=\\p{L})[\\S--[@\\p{Ps}\\p{Pe}<>]]{1,64}@([\\S--[[\\p{P}--\\-]<>]]{1,63}"
                    + "(?:\\.[\\S--[[\\p{P}--\\-]<>]]{1,63})+)/gv";
    private static final String PDF_LINKIFY_U_REGEX =
            "/\\b(?:https?:\\/\\/|mailto:|www\\.)(?:[^\\s\\p{P}<>]|\\/|[^\\s\\[\\]]+[^\\s\\p{P}<>])+"
                    + "|(?=\\p{L})[^\\s@\\p{Ps}\\p{Pe}<>]{1,64}@((?:[^\\s\\p{P}<>]|-){1,63}"
                    + "(?:\\.(?:[^\\s\\p{P}<>]|-){1,63})+)/gu";

    private static final String POLYFILL_JS = loadPolyfill();

    private JcefLegacyCompat() {
    }

    private static String loadPolyfill() {
        try (InputStream in = JcefLegacyCompat.class.getResourceAsStream("legacy-polyfill.js")) {
            if (in == null) {
                LOGGER.warn("未找到旧版 JCEF polyfill 资源 legacy-polyfill.js");
                return "";
            }
            return new String(readAll(in), StandardCharsets.UTF_8) + "\n";
        } catch (IOException e) {
            LOGGER.warn("加载旧版 JCEF polyfill 失败: " + e.getMessage());
            return "";
        }
    }

    static int chromiumMajorVersion() {
        try {
            return CefApp.getInstance().getVersion().CHROME_VERSION_MAJOR;
        } catch (Throwable t) {
            return -1;
        }
    }

    static String chromiumVersionText() {
        try {
            return CefApp.getInstance().getVersion().getChromeVersion();
        } catch (Throwable t) {
            return "未知";
        }
    }

    static boolean needsLegacySupport() {
        int major = chromiumMajorVersion();
        return major < 0 || major < MIN_CHROME_WITH_STATIC_BLOCK;
    }

    static byte[] transformJs(byte[] source) {
        String js = new String(source, StandardCharsets.UTF_8);
        if (!js.isEmpty() && js.charAt(0) == '\uFEFF') {
            js = js.substring(1);
        }
        if (js.contains(PDF_LINKIFY_V_REGEX)) {
            js = js.replace(PDF_LINKIFY_V_REGEX, PDF_LINKIFY_U_REGEX);
        }
        String transformed = POLYFILL_JS + rewriteStaticBlocks(js);
        return transformed.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] readAll(InputStream input) throws IOException {
        try (InputStream in = input; ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read > 0) {
                    out.write(buffer, 0, read);
                }
            }
            return out.toByteArray();
        }
    }

    // ---- class static block 改写 ----

    private static final int TOK_START = 0;
    private static final int TOK_VALUE = 1;
    private static final int TOK_PUNCT = 2;
    private static final int TOK_KEYWORD = 3;

    static String rewriteStaticBlocks(String src) {
        return rewriteStaticBlocks(src, new int[]{0});
    }

    private static String rewriteStaticBlocks(String src, int[] counter) {
        int n = src.length();
        StringBuilder out = new StringBuilder(n + 64);
        int i = 0;
        int copyFrom = 0;
        int last = TOK_START;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '"' || c == '\'') {
                i = skipQuoted(src, i, c);
                last = TOK_VALUE;
                continue;
            }
            if (c == '`') {
                i = skipTemplate(src, i);
                last = TOK_VALUE;
                continue;
            }
            if (c == '/' && i + 1 < n) {
                char next = src.charAt(i + 1);
                if (next == '/') {
                    i = skipLineComment(src, i);
                    continue;
                }
                if (next == '*') {
                    i = skipBlockComment(src, i);
                    continue;
                }
                if (canStartRegex(last)) {
                    i = skipRegex(src, i);
                    last = TOK_VALUE;
                    continue;
                }
            }
            if (isIdentStart(c)) {
                int start = i;
                i++;
                while (i < n && isIdentPart(src.charAt(i))) {
                    i++;
                }
                String word = src.substring(start, i);
                if ("static".equals(word)) {
                    int brace = skipTrivia(src, i);
                    if (brace < n && src.charAt(brace) == '{') {
                        int end = findMatchingBrace(src, brace);
                        if (end > brace) {
                            out.append(src, copyFrom, start);
                            int id = counter[0]++;
                            out.append("static __dshPilotStaticBlock").append(id).append("=(()=>{");
                            out.append(rewriteStaticBlocks(src.substring(brace + 1, end), counter));
                            out.append("})();");
                            copyFrom = end + 1;
                            i = end + 1;
                            last = TOK_VALUE;
                            continue;
                        }
                    }
                }
                last = keywordAllowsRegex(word) ? TOK_KEYWORD : TOK_VALUE;
                continue;
            }
            if (isDigit(c) || (c == '.' && i + 1 < n && isDigit(src.charAt(i + 1)))) {
                i = skipNumber(src, i);
                last = TOK_VALUE;
                continue;
            }
            if (!Character.isWhitespace(c)) {
                last = punctuatorToken(c);
            }
            i++;
        }
        out.append(src, copyFrom, n);
        return out.toString();
    }

    private static int findMatchingBrace(String src, int openBrace) {
        int n = src.length();
        int depth = 0;
        int i = openBrace;
        int last = TOK_START;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '"' || c == '\'') {
                i = skipQuoted(src, i, c);
                last = TOK_VALUE;
                continue;
            }
            if (c == '`') {
                i = skipTemplate(src, i);
                last = TOK_VALUE;
                continue;
            }
            if (c == '/' && i + 1 < n) {
                char next = src.charAt(i + 1);
                if (next == '/') {
                    i = skipLineComment(src, i);
                    continue;
                }
                if (next == '*') {
                    i = skipBlockComment(src, i);
                    continue;
                }
                if (canStartRegex(last)) {
                    i = skipRegex(src, i);
                    last = TOK_VALUE;
                    continue;
                }
            }
            if (isIdentStart(c)) {
                int start = i;
                i++;
                while (i < n && isIdentPart(src.charAt(i))) {
                    i++;
                }
                last = keywordAllowsRegex(src.substring(start, i)) ? TOK_KEYWORD : TOK_VALUE;
                continue;
            }
            if (isDigit(c) || (c == '.' && i + 1 < n && isDigit(src.charAt(i + 1)))) {
                i = skipNumber(src, i);
                last = TOK_VALUE;
                continue;
            }
            if (c == '{') {
                depth++;
                i++;
                last = TOK_PUNCT;
                continue;
            }
            if (c == '}') {
                depth--;
                i++;
                if (depth == 0) {
                    return i - 1;
                }
                last = TOK_VALUE;
                continue;
            }
            if (!Character.isWhitespace(c)) {
                last = punctuatorToken(c);
            }
            i++;
        }
        return -1;
    }

    private static int skipQuoted(String src, int start, char quote) {
        int n = src.length();
        int i = start + 1;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == quote) {
                return i + 1;
            }
            if (c == '\n' || c == '\r') {
                return i + 1;
            }
            i++;
        }
        return n;
    }

    private static int skipTemplate(String src, int start) {
        int n = src.length();
        int i = start + 1;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == '`') {
                return i + 1;
            }
            if (c == '$' && i + 1 < n && src.charAt(i + 1) == '{') {
                i = skipTemplateExpression(src, i + 2);
                continue;
            }
            i++;
        }
        return n;
    }

    private static int skipTemplateExpression(String src, int start) {
        int n = src.length();
        int depth = 1;
        int i = start;
        int last = TOK_START;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '"' || c == '\'') {
                i = skipQuoted(src, i, c);
                last = TOK_VALUE;
                continue;
            }
            if (c == '`') {
                i = skipTemplate(src, i);
                last = TOK_VALUE;
                continue;
            }
            if (c == '/' && i + 1 < n) {
                char next = src.charAt(i + 1);
                if (next == '/') {
                    i = skipLineComment(src, i);
                    continue;
                }
                if (next == '*') {
                    i = skipBlockComment(src, i);
                    continue;
                }
                if (canStartRegex(last)) {
                    i = skipRegex(src, i);
                    last = TOK_VALUE;
                    continue;
                }
            }
            if (isIdentStart(c)) {
                int identStart = i;
                i++;
                while (i < n && isIdentPart(src.charAt(i))) {
                    i++;
                }
                last = keywordAllowsRegex(src.substring(identStart, i)) ? TOK_KEYWORD : TOK_VALUE;
                continue;
            }
            if (isDigit(c) || (c == '.' && i + 1 < n && isDigit(src.charAt(i + 1)))) {
                i = skipNumber(src, i);
                last = TOK_VALUE;
                continue;
            }
            if (c == '{') {
                depth++;
                i++;
                last = TOK_PUNCT;
                continue;
            }
            if (c == '}') {
                depth--;
                i++;
                if (depth == 0) {
                    return i;
                }
                last = TOK_VALUE;
                continue;
            }
            if (!Character.isWhitespace(c)) {
                last = punctuatorToken(c);
            }
            i++;
        }
        return n;
    }

    private static int skipLineComment(String src, int start) {
        int n = src.length();
        int i = start + 2;
        while (i < n && src.charAt(i) != '\n' && src.charAt(i) != '\r') {
            i++;
        }
        return i;
    }

    private static int skipBlockComment(String src, int start) {
        int n = src.length();
        int i = start + 2;
        while (i + 1 < n) {
            if (src.charAt(i) == '*' && src.charAt(i + 1) == '/') {
                return i + 2;
            }
            i++;
        }
        return n;
    }

    private static int skipRegex(String src, int start) {
        int n = src.length();
        int i = start + 1;
        boolean inClass = false;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == '\n' || c == '\r') {
                return i;
            }
            if (c == '[') {
                inClass = true;
                i++;
                continue;
            }
            if (c == ']') {
                inClass = false;
                i++;
                continue;
            }
            if (c == '/' && !inClass) {
                i++;
                while (i < n && Character.isLetter(src.charAt(i))) {
                    i++;
                }
                return i;
            }
            i++;
        }
        return n;
    }

    private static int skipTrivia(String src, int start) {
        int n = src.length();
        int i = start;
        while (i < n) {
            char c = src.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (c == '/' && i + 1 < n) {
                char next = src.charAt(i + 1);
                if (next == '/') {
                    i = skipLineComment(src, i);
                    continue;
                }
                if (next == '*') {
                    i = skipBlockComment(src, i);
                    continue;
                }
            }
            return i;
        }
        return n;
    }

    private static int skipNumber(String src, int start) {
        int n = src.length();
        int i = start + 1;
        while (i < n) {
            char c = src.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '_' || c == '.') {
                i++;
                continue;
            }
            if ((c == '+' || c == '-') && i > start && (src.charAt(i - 1) == 'e' || src.charAt(i - 1) == 'E')) {
                i++;
                continue;
            }
            break;
        }
        return i;
    }

    private static boolean isIdentStart(char c) {
        return Character.isLetter(c) || c == '_' || c == '$' || c >= 0x80;
    }

    private static boolean isIdentPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$' || c >= 0x80;
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean keywordAllowsRegex(String word) {
        switch (word) {
            case "return":
            case "throw":
            case "case":
            case "delete":
            case "void":
            case "typeof":
            case "instanceof":
            case "in":
            case "of":
            case "new":
            case "do":
            case "else":
            case "yield":
            case "await":
                return true;
            default:
                return false;
        }
    }

    private static boolean canStartRegex(int token) {
        return token == TOK_START || token == TOK_PUNCT || token == TOK_KEYWORD;
    }

    private static int punctuatorToken(char c) {
        switch (c) {
            case '(':
            case '[':
            case '{':
            case ',':
            case ';':
            case ':':
            case '?':
            case '=':
            case '+':
            case '-':
            case '*':
            case '%':
            case '&':
            case '|':
            case '^':
            case '!':
            case '~':
            case '<':
            case '>':
                return TOK_PUNCT;
            default:
                return TOK_VALUE;
        }
    }

    // ---- 旧版 JCEF 资源拦截 ----

    static final class LegacyRequestHandler extends CefRequestHandlerAdapter {

        private final Map<String, byte[]> cache = new ConcurrentHashMap<>();
        private volatile String origin;

        void setServerUrl(String url) {
            cache.clear();
            if (url == null || url.isEmpty()) {
                origin = null;
                return;
            }
            try {
                URI uri = URI.create(url);
                String scheme = uri.getScheme();
                String authority = uri.getRawAuthority();
                origin = scheme == null || authority == null ? null : scheme + "://" + authority;
            } catch (Exception e) {
                origin = null;
            }
        }

        void clear() {
            cache.clear();
            origin = null;
        }

        @Override
        public CefResourceRequestHandler getResourceRequestHandler(CefBrowser browser, CefFrame frame,
                                                                   CefRequest request, boolean isNavigation,
                                                                   boolean isDownload, String requestInitiator,
                                                                   BoolRef disableDefaultHandling) {
            if (request == null) {
                return null;
            }
            CefRequest.ResourceType resourceType = null;
            try {
                resourceType = request.getResourceType();
            } catch (Throwable ignore) {
            }
            String url = request.getURL();
            if (!isScriptRequest(url, resourceType == CefRequest.ResourceType.RT_SCRIPT)) {
                return null;
            }
            return new CefResourceRequestHandlerAdapter() {
                @Override
                public CefResourceHandler getResourceHandler(CefBrowser b, CefFrame f, CefRequest req) {
                    if (req == null) {
                        return null;
                    }
                    byte[] data;
                    try {
                        data = loadTransformed(req);
                    } catch (Exception e) {
                        LOGGER.info("旧版 JCEF 兼容改写失败，回退原始脚本: " + e.getMessage());
                        return null;
                    }
                    if (data == null) {
                        return null;
                    }
                    return new BytesResourceHandler(data);
                }
            };
        }

        private boolean isScriptRequest(String url, boolean scriptResource) {
            String base = origin;
            if (base == null || url == null || !url.startsWith(base + "/")) {
                return false;
            }
            int end = url.length();
            int query = url.indexOf('?');
            if (query >= 0) {
                end = Math.min(end, query);
            }
            int hash = url.indexOf('#');
            if (hash >= 0) {
                end = Math.min(end, hash);
            }
            String path = url.substring(0, end).toLowerCase(Locale.ROOT);
            if (path.endsWith(".js") || path.endsWith(".mjs")) {
                return true;
            }
            if (scriptResource) {
                return true;
            }
            // dsh 插件 combo 拼包 URL 形如 /plugins/??pkg1/client.js,pkg2/client.js&rev=...
            if (path.equals("/plugins/") || path.equals("/plugins")) {
                String rawQuery = query >= 0 ? url.substring(query) : "";
                return rawQuery.indexOf("client.js") >= 0 && rawQuery.indexOf(".map") < 0;
            }
            return false;
        }

        private byte[] loadTransformed(CefRequest request) throws IOException {
            String url = request.getURL();
            byte[] cached = cache.get(url);
            if (cached != null) {
                return cached;
            }
            HttpURLConnection connection = null;
            try {
                URL target = URI.create(url).toURL();
                connection = (HttpURLConnection) target.openConnection();
                connection.setConnectTimeout(3000);
                connection.setReadTimeout(8000);
                connection.setUseCaches(false);
                connection.setRequestProperty("Accept-Encoding", "identity");
                String cookie = request.getHeaderByName("Cookie");
                if (cookie != null && !cookie.isEmpty()) {
                    connection.setRequestProperty("Cookie", cookie);
                }
                if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                    return null;
                }
                byte[] raw = readAll(connection.getInputStream());
                byte[] transformed = transformJs(raw);
                cache.put(url, transformed);
                return transformed;
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
        }
    }

    private static final class BytesResourceHandler extends CefResourceHandlerAdapter {

        private final byte[] content;
        private int offset;

        BytesResourceHandler(byte[] content) {
            this.content = content;
        }

        @Override
        public boolean processRequest(CefRequest request, CefCallback callback) {
            callback.Continue();
            return true;
        }

        @Override
        public void getResponseHeaders(CefResponse response, IntRef responseLength, StringRef redirectUrl) {
            response.setMimeType("application/javascript");
            response.setStatus(200);
            response.setStatusText("OK");
            response.setHeaderByName("Content-Type", "application/javascript; charset=utf-8", true);
            response.setHeaderByName("Cache-Control", "no-store", true);
            responseLength.set(content.length);
        }

        @Override
        public boolean readResponse(byte[] dataOut, int bytesToRead, IntRef bytesRead, CefCallback callback) {
            if (offset >= content.length) {
                bytesRead.set(0);
                return false;
            }
            int length = Math.min(bytesToRead, content.length - offset);
            System.arraycopy(content, offset, dataOut, 0, length);
            offset += length;
            bytesRead.set(length);
            return true;
        }
    }
}
