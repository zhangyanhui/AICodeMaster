package com.yohannzhang.aigit.ui;

import com.intellij.openapi.diagnostic.Logger;

/**
 * dsh 前端（打包在 index.html 里的 React 页面）的全部定制集中在这里：
 * 一类是加载时注入的脚本（桥接、发送按钮、模型下拉、授权卡片、命令面板等），
 * 另一类是必须就地改写的页面文案/枚举（欢迎语、斜杠命令）。
 *
 * 补丁以字符串替换实现，替换前会校验目标是否存在：
 * dsh 前端升级后若某处未命中，只会在日志里记录并跳过，不会影响插件其余功能。
 */
public final class DshUiPatch {

    /** 这些补丁适配的 dsh 前端版本，升级 dsh 时需要逐项复核 */
    public static final String DSH_UI_VERSION = "0.1.5-rc.1";

    private static final Logger LOGGER = Logger.getInstance(DshUiPatch.class);

    private DshUiPatch() {
    }

    // 页面里 markdown 组件的原始调用与代理版本（页面未装 remark-gfm，表格需要自己渲染）
    private static final String MARKDOWN_RENDERER_CALL =
            "function Tre(e){return K.jsx(Dx,{...e,className:\"markdown-renderer\",components:Ere,rehypePlugins:[gQ]})}";
    private static final String MARKDOWN_RENDERER_PROXY =
            "function Tre(e){var fb=function(){return K.jsx(Dx,{...e,className:\"markdown-renderer\",components:Ere,rehypePlugins:[gQ]})};"
                    + "return window.__dshMarkdown?window.__dshMarkdown(K,Dx,Ere,gQ,e,fb):fb()}";


    /**
     * 发送/停止共用一个按钮：空闲显示发送箭头，生成中显示停止方块。
     * 页面原本把停止按钮渲染在输入框下方，这里隐藏并用注入按钮替代。
     */
    private static final String SEND_BUTTON_JS = """
            (function () {
              if (window.__dshSendInstalled) return;
              window.__dshSendInstalled = true;

              var style = document.createElement("style");
              style.textContent = ""
                // 按钮作为快捷键行的 flex 子项，尺寸受行高约束，不会再压到输入框下边框
                + ".dsh-send{flex:0 0 auto;width:22px;height:22px;border-radius:5px;border:none;"
                + "display:inline-flex;align-items:center;justify-content:center;cursor:pointer;"
                + "margin-left:2px;background:var(--colorPrimary,#0e639c);color:#fff;padding:0}"
                + ".dsh-send:hover{filter:brightness(1.08)}"
                + ".dsh-send[data-streaming='1']{background:transparent;border:1px solid rgba(127,127,127,.45);color:inherit}"
                + ".dsh-send svg{width:12px;height:12px}";
              document.head.appendChild(style);

              var ARROW = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 19V5"/><path d="M5 12l7-7 7 7"/></svg>';
              var SQUARE = '<svg viewBox="0 0 24 24" fill="currentColor"><rect x="7" y="7" width="10" height="10" rx="1.5"/></svg>';

              // 页面自带的停止按钮包在定位层里单独存在，只隐藏按钮本身，不能动它的父容器
              function hideNativeStop(container) {
                var buttons = container.querySelectorAll("button");
                for (var i = 0; i < buttons.length; i++) {
                  var node = buttons[i];
                  if (node.classList.contains("dsh-send")) continue;
                  node.style.display = "none";
                }
              }

              function sendMessage() {
                var area = document.querySelector(".input-container textarea");
                if (!area) return;
                area.focus();
                area.dispatchEvent(new KeyboardEvent("keydown", { key: "Enter", bubbles: true, cancelable: true }));
              }

              function refresh() {
                var container = document.querySelector(".input-container");
                if (!container) return false;
                var shortcuts = container.querySelector(".shortcuts");
                if (!shortcuts) return false;
                var button = shortcuts.querySelector(".dsh-send");
                if (!button) {
                  button = document.createElement("button");
                  button.className = "dsh-send";
                  button.type = "button";
                  button.title = "发送";
                  button.addEventListener("click", function (event) {
                    event.preventDefault();
                    event.stopPropagation();
                    if (window.__dshStreaming) {
                      window.sendToIntelliJ(JSON.stringify({ command: "InterruptChatStream", payload: {} }));
                    } else {
                      sendMessage();
                    }
                  });
                }
                // 始终作为快捷键行的最后一个子项，参与 flex 布局
                if (button.parentNode !== shortcuts || shortcuts.lastElementChild !== button) {
                  shortcuts.appendChild(button);
                }
                var streaming = !!window.__dshStreaming;
                var flag = streaming ? "1" : "0";
                if (button.getAttribute("data-streaming") !== flag) {
                  button.setAttribute("data-streaming", flag);
                  button.innerHTML = streaming ? SQUARE : ARROW;
                  button.title = streaming ? "停止" : "发送";
                }
                hideNativeStop(container);
                return true;
              }

              window.__dshSetStreaming = function (flag) {
                window.__dshStreaming = !!flag;
                refresh();
              };

              // 窗口尺寸或输入框高度变化时重算按钮位置
              window.addEventListener("resize", function () { refresh(); });

              // 页面由 React 异步挂载，容器可能稍后才出现：先轮询，再交给 MutationObserver 兜底重挂
              var poll = setInterval(function () {
                if (refresh()) {
                  clearInterval(poll);
                  poll = null;
                }
              }, 300);

              var timer;
              var observer = new MutationObserver(function () {
                clearTimeout(timer);
                timer = setTimeout(refresh, 60);
              });
              var observing = false;

              function startObserve() {
                if (observing) return;
                var root = document.body || document.documentElement;
                if (!root) return;
                observer.observe(root, { childList: true, subtree: true });
                observing = true;
              }

              if (!document.body) {
                document.addEventListener("DOMContentLoaded", startObserve, { once: true });
              }
              startObserve();
              refresh();
            })();
            """;

    /**
     * 页面本身不支持粘贴图片，这里拦截粘贴事件，把图片转成 data URL 发给宿主
     */
    private static final String PASTE_IMAGE_JS = """
            (function () {
              document.addEventListener("paste", function (event) {
                var items = (event.clipboardData && event.clipboardData.items) || [];
                var handled = false;
                for (var i = 0; i < items.length; i++) {
                  var item = items[i];
                  if (!item.type || item.type.indexOf("image/") !== 0) continue;
                  var file = item.getAsFile();
                  if (!file) continue;
                  handled = true;
                  (function (pasted) {
                    var reader = new FileReader();
                    reader.onload = function () {
                      window.sendToIntelliJ(JSON.stringify({
                        command: "ImagePasted",
                        payload: { fileName: pasted.name || ("pasted-" + Date.now() + ".png"), base64: reader.result }
                      }));
                    };
                    reader.readAsDataURL(pasted);
                  })(file);
                }
                if (handled) event.preventDefault();
              }, true);
              window.__pasteHook = "installed";
            })();
            """;

    /**
     * 页面本身只在消息条数变化时滚到底部，流式更新最后一条消息的内容不会触发滚动。
     * 这里监听消息列表的 DOM 变化跟着滚动，用户上翻查看历史时暂停跟随，回到底部后恢复。
     */
    private static final String AUTO_SCROLL_JS = """
            (function () {
              if (window.__dshAutoScrollInstalled) return;
              window.__dshAutoScrollInstalled = true;

              var STICK_PX = 120;
              var bound = null;
              var lastTop = 0;
              var lastGap = 0;

              function bind() {
                var element = document.querySelector(".message-stack");
                if (element && element !== bound) {
                  bound = element;
                  lastTop = element.scrollTop;
                  lastGap = element.scrollHeight - element.scrollTop - element.clientHeight;
                }
                return bound;
              }

              // 用户自己拖动过滚动条（scrollTop 变化）才以当前距离判断是否还跟随；
              // 否则沿用上一轮跟随后的距离，保证流式追加再多的内容也不会掉队。
              function follow() {
                var element = bind();
                if (!element) return;
                var top = element.scrollTop;
                var gap = element.scrollHeight - top - element.clientHeight;
                var moved = Math.abs(top - lastTop) > 2;
                var stick = moved ? gap <= STICK_PX : lastGap <= STICK_PX;
                if (stick) {
                  element.scrollTop = element.scrollHeight;
                  top = element.scrollTop;
                  gap = element.scrollHeight - top - element.clientHeight;
                }
                lastTop = top;
                lastGap = gap;
              }

              // 用户滚动后不一定马上有新内容：定时采样位置，避免下一次渲染时误判
              setInterval(function () {
                var element = bind();
                if (!element) return;
                var top = element.scrollTop;
                var gap = element.scrollHeight - top - element.clientHeight;
                if (Math.abs(top - lastTop) > 2 || gap < lastGap) {
                  lastTop = top;
                  lastGap = gap;
                }
              }, 100);

              window.__dshScrollToBottom = function () {
                var element = bind();
                if (!element) return false;
                element.scrollTop = element.scrollHeight;
                lastTop = element.scrollTop;
                lastGap = 0;
                return true;
              };

              var timer;
              new MutationObserver(function () {
                clearTimeout(timer);
                timer = setTimeout(follow, 16);
              }).observe(document.documentElement, { childList: true, subtree: true, characterData: true });
              follow();
            })();
            """;

    /**
     * 回答里的行内代码与链接原本用 --vscode-textPreformat-foreground / --vscode-textLink-foreground，
     * 在暗色主题下是黄褐色与亮蓝色，混在正文里很杂乱；这里统一成正文颜色，浅色主题正文直接用纯黑。
     */
    private static final String TEXT_COLOR_JS = """
            (function () {
              if (window.__dshTextColorInstalled) return;
              window.__dshTextColorInstalled = true;
              var style = document.createElement("style");
              style.textContent = ""
                + ".message-stack .markdown-renderer code:not([class]){color:inherit;background:rgba(127,127,127,.16);"
                + "border-radius:3px;padding:0 4px;font-size:13px}"
                + ".message-stack .markdown-renderer a{color:inherit;text-decoration:underline;"
                + "text-decoration-thickness:1px;text-decoration-color:rgba(127,127,127,.6)}"
                + ".devpilot-light .message-stack .markdown-renderer{color:#000}";
              document.head.appendChild(style);
            })();
            """;

    /**
     * 输入区快捷键栏的模型切换：隐藏页面原生的「上下文」入口，换成当前模型名，点开可切换
     */

    private static final String MODEL_SELECTOR_JS = """
            (function () {
              if (window.__dshModelSelectorInstalled) return;
              window.__dshModelSelectorInstalled = true;

              var style = document.createElement("style");
              style.textContent = ""
                + ".dsh-model{display:inline-flex;align-items:center;gap:4px;cursor:pointer;padding:2px 6px;"
                + "border-radius:4px;font-size:12px;max-width:180px;white-space:nowrap;overflow:hidden;"
                + "text-overflow:ellipsis}"
                + ".dsh-model:hover{background:rgba(127,127,127,.16)}"
                + ".dsh-model::after{content:'▾';font-size:9px;opacity:.7}"
                + ".dsh-model-menu{position:fixed;z-index:60;min-width:190px;max-height:260px;overflow:auto;padding:4px;"
                + "border:1px solid rgba(127,127,127,.45);border-radius:8px;background:var(--inputContainerBG,#fff);"
                + "color:var(--text,#333);box-shadow:0 6px 20px rgba(0,0,0,.28);font-size:12px}"
                + ".dsh-model-item{padding:6px 10px;border-radius:6px;cursor:pointer;white-space:nowrap;"
                + "overflow:hidden;text-overflow:ellipsis}"
                + ".dsh-model-item:hover{background:rgba(127,127,127,.16)}"
                + ".dsh-model-item.active{color:var(--colorPrimary,#0e639c);font-weight:600}";
              document.head.appendChild(style);

              var current = "";
              var models = [];
              var menu = null;
              var requested = false;

              function requestModels() {
                try {
                  window.sendToIntelliJ(JSON.stringify({ command: "RequestModels", payload: {} }));
                } catch (e) {
                }
              }

              function closeMenu() {
                if (menu) {
                  menu.remove();
                  menu = null;
                }
              }

              function openMenu(button) {
                if (menu) {
                  closeMenu();
                  return;
                }
                if (!models.length) {
                  requestModels();
                }
                menu = document.createElement("div");
                menu.className = "dsh-model-menu";
                for (var i = 0; i < models.length; i++) {
                  (function (model) {
                    var item = document.createElement("div");
                    item.className = "dsh-model-item" + (model === current ? " active" : "");
                    item.textContent = model;
                    item.addEventListener("click", function (event) {
                      event.preventDefault();
                      event.stopPropagation();
                      closeMenu();
                      if (model && model !== current) {
                        window.sendToIntelliJ(JSON.stringify({
                          command: "SwitchModel",
                          payload: { model: model }
                        }));
                      }
                    });
                    menu.appendChild(item);
                  })(models[i]);
                }
                document.body.appendChild(menu);
                var rect = button.getBoundingClientRect();
                var width = menu.offsetWidth;
                var height = menu.offsetHeight;
                menu.style.left = Math.max(8, Math.min(rect.left, window.innerWidth - width - 8)) + "px";
                menu.style.top = Math.max(8, rect.top - height - 6) + "px";
              }

              // 「上下文」入口去掉换成模型名；「对话」入口由发送按钮占据（文案可能带图标前缀，用包含判断）
              function hideShortcutEntries(shortcuts) {
                var spans = shortcuts.querySelectorAll("span");
                for (var i = 0; i < spans.length; i++) {
                  var text = (spans[i].textContent || "").trim();
                  if (!text) continue;
                  if (text.indexOf("上下文") >= 0 || text === "Context"
                      || text.indexOf("对话") >= 0 || text === "Chat") {
                    spans[i].style.display = "none";
                  }
                }
              }

              function refresh() {
                var shortcuts = document.querySelector(".input-container .shortcuts");
                if (!shortcuts) return false;
                hideShortcutEntries(shortcuts);
                var button = shortcuts.querySelector(".dsh-model");
                if (!button) {
                  button = document.createElement("span");
                  button.className = "dsh-model";
                  button.title = "切换模型";
                  button.textContent = current || "模型";
                  button.addEventListener("click", function (event) {
                    event.preventDefault();
                    event.stopPropagation();
                    openMenu(button);
                  });
                  var anchor = null;
                  var spans = shortcuts.querySelectorAll("span");
                  for (var i = 0; i < spans.length; i++) {
                    if ((spans[i].textContent || "").indexOf("对话") >= 0) {
                      anchor = spans[i];
                      break;
                    }
                  }
                  if (anchor && anchor.parentNode) {
                    anchor.parentNode.insertBefore(button, anchor);
                  } else {
                    shortcuts.appendChild(button);
                  }
                  if (!requested) {
                    requested = true;
                    requestModels();
                  }
                } else if (current && button.textContent !== current) {
                  button.textContent = current;
                }
                return true;
              }

              window.__dshSetModels = function (state) {
                if (state && state.current) current = state.current;
                if (state && state.models) models = state.models;
                closeMenu();
                var button = document.querySelector(".dsh-model");
                if (button) button.textContent = current;
                refresh();
              };

              // /model 命令复用同一个下拉
              window.__dshOpenModelMenu = function () {
                var button = document.querySelector(".dsh-model");
                if (button) openMenu(button);
              };

              document.addEventListener("click", function (event) {
                if (!menu) return;
                var target = event.target;
                if (target && target.closest && target.closest(".dsh-model, .dsh-model-menu")) return;
                closeMenu();
              }, true);

              var timer;
              new MutationObserver(function () {
                clearTimeout(timer);
                timer = setTimeout(refresh, 60);
              }).observe(document.documentElement, { childList: true, subtree: true });
              var poll = setInterval(function () {
                if (refresh()) {
                  clearInterval(poll);
                  poll = null;
                }
              }, 300);
              refresh();
            })();
            """;

    /**
     * 授权卡片：需要工具授权时在输入框上方渐进弹出，替代原生对话框。
     * 用户点按钮后发回 ResolvePermission，宿主据此继续或拒绝这次工具调用。
     */
    private static final String PERMISSION_UI_JS = """
            (function () {
              if (window.__dshPermissionInstalled) return;
              window.__dshPermissionInstalled = true;

              var style = document.createElement("style");
              style.textContent = ""
                + ".dsh-perm{overflow:hidden;max-height:0;opacity:0;transform:translateY(12px);padding:0 8px;"
                + "transition:max-height .26s ease,opacity .2s ease,transform .26s ease,padding .26s ease}"
                + ".dsh-perm.dsh-perm-show{max-height:320px;opacity:1;transform:none;padding:8px 8px 0}"
                + ".dsh-perm-card{border:1px solid rgba(127,127,127,.45);border-radius:8px;padding:10px 12px;margin-bottom:6px;"
                + "background:var(--inputContainerBG,#fff);color:var(--text,#333);box-shadow:0 -4px 18px rgba(0,0,0,.18)}"
                + ".dsh-perm-head{display:flex;align-items:center;gap:8px;font-size:13px;font-weight:600}"
                + ".dsh-perm-dot{width:7px;height:7px;border-radius:50%;background:var(--colorPrimary,#0e639c)}"
                + ".dsh-perm-tool{margin-left:auto;font-size:12px;font-weight:400;opacity:.7;"
                + "font-family:ui-monospace,Menlo,Consolas,monospace}"
                + ".dsh-perm-detail{margin:8px 0 0;max-height:110px;overflow:auto;white-space:pre-wrap;word-break:break-all;"
                + "font-size:12px;line-height:1.6;opacity:.85;font-family:ui-monospace,Menlo,Consolas,monospace}"
                + ".dsh-perm-actions{display:flex;justify-content:flex-end;gap:8px;margin-top:10px}"
                + ".dsh-perm-btn{border:1px solid rgba(127,127,127,.5);background:transparent;color:inherit;"
                + "border-radius:6px;padding:5px 14px;font-size:12px;cursor:pointer;transition:background .15s ease}"
                + ".dsh-perm-btn:hover{background:rgba(127,127,127,.14)}"
                + ".dsh-perm-btn.primary{background:var(--colorPrimary,#0e639c);border-color:transparent;color:#fff}"
                + ".dsh-perm-btn.primary:hover{filter:brightness(1.1)}";
              document.head.appendChild(style);

              var card = null;
              var currentId = null;

              function ensureCard() {
                var container = document.querySelector(".input-container");
                if (!container || !container.parentNode) return null;
                if (!card) {
                  card = document.createElement("div");
                  card.className = "dsh-perm";
                  card.innerHTML = '<div class="dsh-perm-card">'
                    + '<div class="dsh-perm-head"><span class="dsh-perm-dot"></span>需要你的授权'
                    + '<span class="dsh-perm-tool"></span></div>'
                    + '<pre class="dsh-perm-detail"></pre>'
                    + '<div class="dsh-perm-actions">'
                    + '<button type="button" class="dsh-perm-btn" data-decision="deny">拒绝</button>'
                    + '<button type="button" class="dsh-perm-btn" data-decision="always">始终允许</button>'
                    + '<button type="button" class="dsh-perm-btn primary" data-decision="allow">允许</button>'
                    + '</div></div>';
                  card.addEventListener("click", function (event) {
                    var button = event.target && event.target.closest
                      ? event.target.closest("button[data-decision]") : null;
                    if (!button) return;
                    event.preventDefault();
                    event.stopPropagation();
                    var id = currentId;
                    hideCard();
                    if (id) {
                      window.sendToIntelliJ(JSON.stringify({
                        command: "ResolvePermission",
                        payload: { id: id, decision: button.getAttribute("data-decision") }
                      }));
                    }
                  });
                }
                if (card.parentNode !== container.parentNode || card.nextSibling !== container) {
                  container.parentNode.insertBefore(card, container);
                }
                return card;
              }

              function hideCard() {
                currentId = null;
                if (card) card.classList.remove("dsh-perm-show");
                scrollToBottomSoon();
              }

              // 卡片展开/收起会改变消息区高度，过渡结束后跟着滚一下，避免最后一行被压住
              function scrollToBottomSoon() {
                setTimeout(function () {
                  if (window.__dshScrollToBottom) window.__dshScrollToBottom();
                }, 280);
              }

              window.__dshAskPermission = function (request) {
                var element = ensureCard();
                if (!element) return false;
                currentId = request.id;
                element.querySelector(".dsh-perm-tool").textContent = request.title || "";
                var detail = element.querySelector(".dsh-perm-detail");
                var text = request.detail || "";
                detail.textContent = text;
                detail.style.display = text ? "" : "none";
                // 先回到收起态并强制一次布局，下一帧再展开，保证有过渡动画
                element.classList.remove("dsh-perm-show");
                element.offsetHeight;
                setTimeout(function () { element.classList.add("dsh-perm-show"); }, 20);
                scrollToBottomSoon();
                return true;
              };

              window.__dshHidePermission = function (id) {
                if (id && currentId && id !== currentId) return;
                hideCard();
              };

              new MutationObserver(function () {
                if (currentId && card && !card.isConnected) ensureCard();
              }).observe(document.documentElement, { childList: true, subtree: true });

              try {
                window.sendToIntelliJ(JSON.stringify({ command: "PermissionReady", payload: {} }));
              } catch (e) {
              }
            })();
            """;

    /**
     * 注入到页面的增强渲染器：
     * 1) GFM 表格（含单元格行内格式）
     * 2) dsh-think / dsh-tool 围栏渲染成折叠块与工具卡片
     * 3) 流式光标
     * 其余内容仍交给页面原有的 react-markdown
     */
    private static final String TABLE_RENDERER_JS = """
            (function () {
              var CURSOR = String.fromCharCode(8291);
              var style = document.createElement("style");
              style.textContent = ""
                + ".dsh-caret{display:inline-block;width:7px;height:14px;margin-left:2px;background:currentColor;opacity:.6;animation:dshBlink 1s steps(1) infinite;vertical-align:text-bottom}"
                + "@keyframes dshBlink{50%{opacity:0}}"
                + ".dsh-tool{border:1px solid rgba(127,127,127,.35);border-radius:6px;margin:8px 0;overflow:hidden}"
                + ".dsh-tool-head{display:flex;gap:8px;align-items:center;padding:6px 10px;background:rgba(127,127,127,.10);font-size:12px}"
                + ".dsh-tool-title{font-weight:600}"
                + ".dsh-tool-status{margin-left:auto;opacity:.65}"
                + ".dsh-tool pre{margin:0;padding:8px 10px;white-space:pre-wrap;font-size:12px}"
                + ".dsh-tool summary{cursor:pointer;font-size:12px;padding:6px 10px;opacity:.8}"
                + ".dsh-progress{display:flex;align-items:center;gap:6px;font-size:12px;line-height:1.7;"
                + "opacity:.8;margin:2px 0 6px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}"
                + ".dsh-progress-dot{width:6px;height:6px;border-radius:50%;background:currentColor;"
                + "flex:none;opacity:.6;animation:dshBlink 1s steps(1) infinite}"
                + ".dsh-think{margin:6px 0}"
                + ".dsh-think summary{display:flex;align-items:center;gap:6px;cursor:pointer;font-size:12px;"
                + "line-height:1.7;opacity:.75;list-style:none;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}"
                + ".dsh-think summary::-webkit-details-marker{display:none}"
                + ".dsh-think summary::before{content:'▸';font-size:10px;opacity:.8}"
                + ".dsh-think[open] summary::before{content:'▾'}"
                + ".dsh-think.live summary{opacity:.9;gap:4px}"
                + ".dsh-think.live summary::after{content:'';width:6px;height:6px;border-radius:50%;"
                + "background:currentColor;opacity:.6;flex:none;animation:dshBlink 1s steps(1) infinite}"
                + ".dsh-think.live summary::before{flex:none}"
                + ".dsh-marquee{flex:1;min-width:0;overflow:hidden;white-space:nowrap;"
                + "-webkit-mask-image:linear-gradient(90deg,transparent,#000 10px,#000 calc(100% - 10px),transparent)}"
                + ".dsh-marquee-inner{display:inline-block;white-space:nowrap;will-change:transform;"
                + "animation-name:dshMarquee;animation-timing-function:linear;animation-iteration-count:infinite}"
                + "@keyframes dshMarquee{from{transform:translateX(0)}to{transform:translateX(-50%)}}"
                + ".dsh-think pre{max-height:220px;overflow:auto;margin:4px 0 0;padding-left:10px;"
                + "border-left:2px solid rgba(127,127,127,.3);white-space:pre-wrap;font-size:12px;opacity:.85}";
              document.head.appendChild(style);

              function splitRow(line) {
                var s = line.trim();
                if (s.charAt(0) === "|") s = s.slice(1);
                if (s.charAt(s.length - 1) === "|") s = s.slice(0, -1);
                return s.split("|").map(function (c) { return c.trim(); });
              }
              function isDelimiter(line) {
                if (line.indexOf("|") < 0) return false;
                var cells = splitRow(line);
                for (var i = 0; i < cells.length; i++) {
                  if (!/^:?-+:?$/.test(cells[i])) return false;
                }
                return true;
              }

              window.__dshMarkdown = function (K, Dx, Ere, gQ, props, fallback) {
                var raw = typeof props.children === "string" ? props.children : "";
                var hasCursor = raw.indexOf(CURSOR) >= 0;
                var md = hasCursor ? raw.split(CURSOR).join("") : raw;
                var lines = md.split("\\n");
                var special = hasCursor;
                for (var t = 0; t < lines.length && !special; t++) {
                  var trimmed = lines[t].trim();
                  if (trimmed.indexOf("```dsh-think") === 0 || trimmed.indexOf("```dsh-tool") === 0) special = true;
                  else if (t + 1 < lines.length && lines[t].indexOf("|") >= 0 && isDelimiter(lines[t + 1])) special = true;
                }
                if (!special) return fallback();

                function inline(text, prefix) {
                  var nodes = [];
                  var buffer = "";
                  var pos = 0;
                  function flushBuffer() {
                    if (buffer) { nodes.push(buffer); buffer = ""; }
                  }
                  while (pos < text.length) {
                    var ch = text.charAt(pos);
                    if (ch === "`") {
                      var endCode = text.indexOf("`", pos + 1);
                      if (endCode > pos) {
                        flushBuffer();
                        nodes.push(K.jsx("code", { children: text.slice(pos + 1, endCode) }, prefix + "c" + nodes.length));
                        pos = endCode + 1;
                        continue;
                      }
                    }
                    if (ch === "*" && text.charAt(pos + 1) === "*") {
                      var endBold = text.indexOf("**", pos + 2);
                      if (endBold > pos) {
                        flushBuffer();
                        nodes.push(K.jsx("strong", { children: text.slice(pos + 2, endBold) }, prefix + "b" + nodes.length));
                        pos = endBold + 2;
                        continue;
                      }
                    }
                    buffer += ch;
                    pos++;
                  }
                  flushBuffer();
                  return nodes;
                }

                var blocks = [];
                var text = [];
                var flush = function () {
                  if (text.length) { blocks.push({ type: "md", value: text.join("\\n") }); text = []; }
                };
                var index = 0;
                while (index < lines.length) {
                  var line = lines[index];
                  var trimmedLine = line.trim();
                  if (trimmedLine.indexOf("```") === 0) {
                    var lang = trimmedLine.slice(3).trim();
                    var langInfo = lang.split(" ");
                    var langName = langInfo[0];
                    var body = [];
                    index++;
                    while (index < lines.length && lines[index].trim().indexOf("```") !== 0) {
                      body.push(lines[index]);
                      index++;
                    }
                    index++;
                    if (langName === "dsh-think" || langName === "dsh-tool" || langName === "dsh-progress") {
                      flush();
                      var blockType = langName === "dsh-think" ? "think"
                        : langName === "dsh-tool" ? "tool" : "progress";
                      blocks.push({
                        type: blockType,
                        value: body.join("\\n").trim(),
                        live: langInfo.indexOf("live") >= 0
                      });
                    } else {
                      text.push(line);
                      for (var bi = 0; bi < body.length; bi++) text.push(body[bi]);
                      text.push("```");
                    }
                    continue;
                  }
                  if (line.indexOf("|") >= 0 && index + 1 < lines.length && isDelimiter(lines[index + 1])) {
                    var header = splitRow(line);
                    var aligns = splitRow(lines[index + 1]).map(function (c) {
                      var left = c.charAt(0) === ":";
                      var right = c.charAt(c.length - 1) === ":";
                      return left && right ? "center" : right ? "right" : "left";
                    });
                    var rows = [];
                    index += 2;
                    while (index < lines.length && lines[index].trim() !== "" && lines[index].indexOf("|") >= 0) {
                      rows.push(splitRow(lines[index]));
                      index++;
                    }
                    flush();
                    blocks.push({ type: "table", header: header, aligns: aligns, rows: rows });
                    continue;
                  }
                  text.push(line);
                  index++;
                }
                flush();

                var cellStyle = { border: "1px solid rgba(127,127,127,0.35)", padding: "6px 10px", verticalAlign: "top" };
                function renderTable(block, key) {
                  var head = K.jsx("tr", { children: block.header.map(function (cell, ci) {
                    return K.jsx("th", {
                      style: Object.assign({}, cellStyle, {
                        background: "rgba(127,127,127,0.12)",
                        fontWeight: 600,
                        textAlign: block.aligns[ci] || "left"
                      }),
                      children: inline(cell, "h" + ci)
                    }, ci);
                  }) }, "head");
                  var body = block.rows.map(function (row, ri) {
                    return K.jsx("tr", { children: block.header.map(function (unused, ci) {
                      return K.jsx("td", {
                        style: Object.assign({}, cellStyle, { textAlign: block.aligns[ci] || "left" }),
                        children: inline(row[ci] || "", "c" + ri + "_" + ci)
                      }, ci);
                    }) }, ri);
                  });
                  return K.jsx("div", {
                    style: { overflowX: "auto", margin: "10px 0" },
                    children: K.jsx("table", {
                      style: { borderCollapse: "collapse", width: "100%", fontSize: "13px" },
                      children: [
                        K.jsx("thead", { children: head }, "thead"),
                        K.jsx("tbody", { children: body }, "tbody")
                      ]
                    })
                  }, key);
                }

                // 思考过程折叠：生成中一行跑马灯滚动，点开看全文；结束后收起成「已思考」
                function renderThink(block, key) {
                  var full = K.jsx("pre", { children: block.value }, "p");
                  var props = {
                    className: "dsh-think" + (block.live ? " live" : ""),
                    open: !!window.__dshThinkOpen,
                    onToggle: function (event) { window.__dshThinkOpen = !!event.currentTarget.open; }
                  };
                  if (!block.live) {
                    props.children = [K.jsx("summary", { children: "已思考" }, "s"), full];
                    return K.jsx("details", props, key);
                  }
                  var oneLine = (block.value || "").replace(/\\s+/g, " ").trim();
                  var tail = oneLine.length > 160 ? oneLine.slice(-160) : oneLine;
                  var duration = Math.max(8, Math.round(tail.length * 0.12));
                  props.children = [
                    K.jsx("summary", {
                      children: K.jsx("div", {
                        className: "dsh-marquee",
                        children: K.jsx("div", {
                          className: "dsh-marquee-inner",
                          style: { animationDuration: duration + "s" },
                          children: tail + "   ·   " + tail
                        })
                      })
                    }, "s"),
                    full
                  ];
                  return K.jsx("details", props, key);
                }

                // 当前进展：一行状态，生成结束时不再输出
                function renderProgress(block, key) {
                  return K.jsx("div", { className: "dsh-progress", children: [
                    K.jsx("span", { className: "dsh-progress-dot" }, "dot"),
                    K.jsx("span", { children: block.value }, "text")
                  ] }, key);
                }

                function renderTool(block, key) {
                  var data;
                  try { data = JSON.parse(block.value); } catch (e) { data = { title: "工具调用", input: block.value }; }
                  var parts = [];
                  if (data.input) parts.push(K.jsx("pre", { children: "› " + data.input }, "in"));
                  if (data.output) parts.push(K.jsx("details", { children: [
                    K.jsx("summary", { children: "输出" }, "s"),
                    K.jsx("pre", { children: data.output }, "out")
                  ] }, "out"));
                  return K.jsx("div", { className: "dsh-tool", children: [
                    K.jsx("div", { className: "dsh-tool-head", children: [
                      K.jsx("span", { className: "dsh-tool-title", children: data.title || "工具调用" }, "t"),
                      K.jsx("span", { className: "dsh-tool-status", children: data.status || "" }, "st")
                    ] }, "h"),
                    parts.length ? K.jsx("div", { className: "dsh-tool-body", children: parts }, "b") : null
                  ] }, key);
                }

                var children = blocks.map(function (block, bi) {
                  if (block.type === "table") return renderTable(block, bi);
                  if (block.type === "think") return renderThink(block, bi);
                  if (block.type === "tool") return renderTool(block, bi);
                  if (block.type === "progress") return renderProgress(block, bi);
                  return K.jsx(Dx, {
                    className: "markdown-renderer",
                    components: Ere,
                    rehypePlugins: [gQ],
                    children: block.value
                  }, bi);
                });
                if (hasCursor) {
                  children.push(K.jsx("span", { className: "dsh-caret" }, "caret"));
                }
                return K.jsx("div", { className: "markdown-renderer", children: children });
              };
            })();
            """;

    /**
     * 命令补到 dsh 全量后，命令面板需要限高滚动，避免撑出工具窗；
     * 同时提供轻量提示条，命令结果不写进会话历史
     */
    private static final String COMMAND_LIST_JS = """
            (function () {
              if (window.__dshCommandListInstalled) return;
              window.__dshCommandListInstalled = true;
              var style = document.createElement("style");
              style.textContent = ""
                + ".command-box{max-height:220px;overflow-y:auto!important}"
                + ".dsh-toast{position:fixed;left:50%;bottom:140px;transform:translateX(-50%);max-width:82%;"
                + "padding:8px 12px;border-radius:8px;font-size:12px;line-height:1.6;background:rgba(32,32,32,.94);"
                + "color:#fff;box-shadow:0 6px 20px rgba(0,0,0,.32);z-index:80;opacity:0;transition:opacity .25s;"
                + "pointer-events:none;white-space:pre-wrap}";
              document.head.appendChild(style);

              window.__dshToast = function (text, duration) {
                if (!text) return;
                var box = document.querySelector(".dsh-toast");
                if (!box) {
                  box = document.createElement("div");
                  box.className = "dsh-toast";
                  document.body.appendChild(box);
                }
                box.textContent = text;
                box.style.opacity = "1";
                // 始终贴在当前输入框上沿，输入框变高时跟着上移
                var container = document.querySelector(".input-container");
                if (container) {
                  var top = container.getBoundingClientRect().top;
                  box.style.bottom = Math.max(12, window.innerHeight - top + 8) + "px";
                }
                clearTimeout(box.__timer);
                box.__timer = setTimeout(function () {
                  box.style.opacity = "0";
                }, duration || 3200);
              };
            })();
            """;

    // ===== index.html 就地改写 =====
    // 斜杠命令枚举（页面 → 宿主命令）
    private static final String COMMAND_ENUM_BEFORE =
            ",e.SwitchSession=\"SwitchSession\",e.DeleteSession=\"DeleteSession\",e))(Ve||{}),Ui=(e=>(e.Fix=\"/fix\"";
    private static final String COMMAND_ENUM_AFTER =
            ",e.SwitchSession=\"SwitchSession\",e.DeleteSession=\"DeleteSession\",e.ModelCommand=\"ModelCommand\",e.CompactCommand=\"CompactCommand\",e.GoalCommand=\"GoalCommand\",e.PlanCommand=\"PlanCommand\",e.PermissionCommand=\"PermissionCommand\",e.FeedbackCommand=\"FeedbackCommand\",e.ExportSession=\"ExportSession\",e.HelpCommand=\"HelpCommand\",e))(Ve||{}),Ui=(e=>(e.Fix=\"/fix\"";

    // 命令名列表，输入 / 时显示
    private static final String COMMAND_NAME_BEFORE =
            "e.Test=\"/test\",e.D2C=\"/d2c\",e))(Ui||{})";
    private static final String COMMAND_NAME_AFTER =
            "e.Test=\"/test\",e.D2C=\"/d2c\",e.Model=\"/model\",e.Compact=\"/compact\",e.Goal=\"/goal\",e.Plan=\"/plan\",e.Permission=\"/permission\",e.Feedback=\"/feedback\",e.Export=\"/export\",e.Help=\"/help\",e))(Ui||{})";

    // 命令名到宿主命令的映射
    private static final String COMMAND_MAP_BEFORE =
            "Hb={[Ui.Clear]:Ve.ClearChatHistory,[Ui.Fix]:Ve.FixCode,[Ui.Explain]:Ve.ExplainCode,[Ui.Comment]:Ve.CommentCode,[Ui.Test]:Ve.TestCode,[Ui.D2C]:Ve.D2C}";
    private static final String COMMAND_MAP_AFTER =
            "Hb={[Ui.Clear]:Ve.ClearChatHistory,[Ui.Fix]:Ve.FixCode,[Ui.Explain]:Ve.ExplainCode,[Ui.Comment]:Ve.CommentCode,[Ui.Test]:Ve.TestCode,[Ui.D2C]:Ve.D2C,[Ui.Model]:Ve.ModelCommand,[Ui.Compact]:Ve.CompactCommand,[Ui.Goal]:Ve.GoalCommand,[Ui.Plan]:Ve.PlanCommand,[Ui.Permission]:Ve.PermissionCommand,[Ui.Feedback]:Ve.FeedbackCommand,[Ui.Export]:Ve.ExportSession,[Ui.Help]:Ve.HelpCommand}";

    // 欢迎语：原来的长文案简化成两段
    // 注意：替换串必须带上原串结尾的代码结构（`},eN= 与 `};function jo()），
    // 否则会把后面的对象成员和函数定义一起吞掉，页面 bundle 语法损坏后首页会直接空白
    private static final String WELCOME_CN_BEFORE =
            "welcome:`欢迎您 {{USER}}! 很高兴您的使用， 我是您值得信赖的助理，随时准备帮助您更有效地完成任务。\n  \n您可以提出一般性问题，但我真正的专业知识在于帮助您满足编码需求，以下是我如何提供帮助的几个例子：\n\n[1. 解释所选代码含义](#/explain)\n\n[2. 修复所选代码错误](#/fix)\n\n[3. 生成所选代码注释](#/comment)\n\n作为一名人工智能助手，我努力提供最好的帮助，但是请记住，偶尔可能会出现意外或错误，仔细检查任何生成的代码或建议总是一个好主意。`},eN=";
    private static final String WELCOME_CN_AFTER =
            "welcome:`欢迎使用 DevPilot\n\n直接提问开始对话；输入 / 查看命令；选中代码后可用 /fix、/explain 等快捷指令。`},eN=";
    private static final String WELCOME_EN_BEFORE =
            "welcome:`Welcome **{{USER}}**! It's a pleasure to have you here. I am your trusty Assistant,ready to assist you in achieving your tasks more efficiently.\n\nWhile you can certainly ask general questions, my true expertise lies in assisting you with your coding needs.\nHere are a few examples of how I can be of assistance:\n\n\n[1. Explain the meaning of the selected code.](#/explain)\n\n[2. Fix the errors in the selected code.](#/fix)\n\n[3. Generate comments for the selected code.](#/comment)\n\n\nAs an AI-powered assistant, I strive to provide the best possible assistance. However, please keep in mind that there might be occasional surprises or mistakes. It's always a good idea to double-check any generated code or suggestions.`};function jo()";
    private static final String WELCOME_EN_AFTER =
            "welcome:`Welcome to DevPilot\n\nAsk anything to start; type / for commands, or select code and use /fix, /explain.`};function jo()";

    /**
     * 对 index.html 做就地改写；每处替换前先确认目标存在，未命中只记日志
     */
    public static String applyHtml(String html) {
        String result = replaceOnce(html, "斜杠命令枚举", COMMAND_ENUM_BEFORE, COMMAND_ENUM_AFTER);
        result = replaceOnce(result, "斜杠命令名", COMMAND_NAME_BEFORE, COMMAND_NAME_AFTER);
        result = replaceOnce(result, "斜杠命令映射", COMMAND_MAP_BEFORE, COMMAND_MAP_AFTER);
        result = replaceOnce(result, "中文欢迎语", WELCOME_CN_BEFORE, WELCOME_CN_AFTER);
        result = replaceOnce(result, "英文欢迎语", WELCOME_EN_BEFORE, WELCOME_EN_AFTER);
        // 页面自带的 react-markdown 没装 remark-gfm，表格会原样显示，把渲染入口代理到补丁实现
        result = replaceOnce(result, "markdown 渲染入口", MARKDOWN_RENDERER_CALL, MARKDOWN_RENDERER_PROXY);
        return result;
    }

    private static String replaceOnce(String html, String name, String from, String to) {
        if (!html.contains(from)) {
            LOGGER.warn("dsh 页面补丁未命中：" + name + "，当前适配版本 " + DSH_UI_VERSION + "，dsh 前端可能已升级");
            return html;
        }
        return html.replace(from, to);
    }

    /**
     * 生成在 head 里注入的脚本：宿主桥接 + 各页面定制，必须先于页面 bundle 执行
     *
     * @param appConfig   页面读取的 IDE 配置 JSON
     * @param injectCode  JBCefJSQuery 生成的注入调用，把页面消息送回宿主
     */
    public static String bridge(String appConfig, String injectCode) {
        return "<script>\n"
                + "window.intellijConfig = " + appConfig + ";\n"
                + "window.sendToIntelliJ = function (message) {\n"
                + injectCode
                + "\n};\n"
                + PASTE_IMAGE_JS
                + SEND_BUTTON_JS
                + AUTO_SCROLL_JS
                + TEXT_COLOR_JS
                + PERMISSION_UI_JS
                + MODEL_SELECTOR_JS
                + COMMAND_LIST_JS
                + TABLE_RENDERER_JS
                + "</script>\n";
    }
}
