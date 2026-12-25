# DSH Pilot — JetBrains IDE AI 编程助手

DSH Pilot 是 dsh（DeepSeek Harness）的 IntelliJ 平台扩展，把 dsh 的模型配置、AI 提交信息生成与 Web 智能体界面接入 IntelliJ IDEA、PyCharm 等 JetBrains IDE。插件不再维护独立的模型设置页，模型、接口地址与 API 密钥统一沿用本机 dsh 的配置。

## 功能特点

- **AI 生成提交信息**
  - 在 Git 提交面板中分析已勾选的变更（包含新增、修改、删除文件摘要），一键生成规范提交信息。
  - 优先读取 dsh 的模型路由与凭据直接调用模型 API，省去 dsh 冷启动；配置无法解析、路由不支持或直连失败时，自动回退到 `dsh --profile headless`，并通过 stdin 传入完整提示词；旧版 dsh 不支持 stdin 时自动改用位置参数重试（Windows 下直接由 node 启动 `bin.js`，避开 cmd.exe 限制）。
  - 支持 DeepSeek Messages 协议，以及 pi-ai 的 `openai-completions`、`anthropic-messages` 协议。
  - 支持自定义提示词模板、输出语言，以及工程根目录的 `commit-prompt.txt`。
  - 默认模板生成单行提交信息，自定义模板可保留多行正文；自动清理思考过程、代码围栏和模型添加的 AI 标记，并统一以 `【AI辅助】` 结尾。
  - 生成结果自动带当前分支名前缀，格式为 `分支名:提交信息`，例如 `main:fix: 修复登录时的空指针异常【AI辅助】`。
  - 生成过程中按钮会切换为 `Stop Generation` 可用于取消；格式不合规时自动重试一次。
- **dsh Web 窗口**
  - 在右侧工具栏打开 DSH Pilot 工具窗口，插件在后台启动 `dsh --profile web` 并同时初始化 JCEF 加载其 Web UI，缩短首次进入等待。
  - 当前项目会注册为 dsh 工作区，页面加载完成后自动选中，无需手动选择目录（存储格式不匹配时会跳过预置，可在 Web UI 中手动选择）。
  - 启动页与错误页自动跟随 IDE 主题配色和字体；启动失败时可点击“重试启动”或“复制诊断信息”。
  - 多轮对话、工具调用（读写项目文件、执行命令）、技能、斜杠命令与会话历史与 dsh Web 端保持一致。
- **轻量配置**
  - 设置页只保存提交信息提示词、输出语言与可选的 dsh 路径，不保存 API 密钥或模型配置。

## 与 dsh 的关系

DSH Pilot 是 dsh 在 IntelliJ IDEA 里的扩展，不内置 dsh 运行时，也不维护第二套模型设置：

- 需要在终端里安装并配置好 dsh，插件会从登录 shell、Windows 注册表 PATH、PATH 及常见安装目录中查找 `dsh` 可执行文件。
- 模型、接口地址与 API 密钥全部来自 dsh 自己的配置（`$DSH_HOME` 或 `~/.dsh`，以及登录 shell 环境变量）。
- 提交信息生成会读取 `$DSH_HOME/profiles/web/cordis.patch.yml` 与 `$DSH_HOME/cordis.patch.yml` 中的默认模型路由；凭据按「进程 / 登录 shell 环境变量 → `$DSH_HOME/.credentials.yaml` → 项目 `.env` → `$DSH_HOME/.env`」的顺序解析。
- Web 窗口由本机 `dsh --profile web` 提供界面与智能体能力，插件只负责启动进程、获取访问地址并加载到 IDE。

## 环境要求

- IntelliJ 平台 2021.3 及以上版本（IntelliJ IDEA、PyCharm 等均可），并启用 Git 插件
- 本机已安装 dsh **0.1.5 及以上版本**，且终端中可以直接执行：
  ```bash
  npm i -g @deepseek-ai/dsh
  ```
- Node.js 20 及以上版本
- 已在 dsh 中配置好可用的模型、接口地址与 API 密钥
- Web 窗口需要 IDE 支持 JCEF（部分发行版需启用 JCEF 插件）

安装或修改 dsh / Node 环境变量后，如果插件仍提示未找到 dsh，重启 IDE 让插件重新探测即可；Windows 下如 dsh 安装在自定义目录，可设置环境变量 `DSH_PATH` 指向 `dsh.cmd` 的完整路径后重启 IDE。

## 安装方法

### 从 Marketplace 安装

1. 打开 IntelliJ IDEA
2. 进入 `File > Settings > Plugins`（Windows/Linux）或 `IntelliJ IDEA > Preferences > Plugins`（macOS）
3. 打开 `Marketplace` 选项卡，搜索 `DSH Pilot`
4. 点击 `Install`，安装完成后重启 IDE
5. 升级时建议先卸载旧版本再安装，避免 IDEA 提示插件来源冲突

### 本地构建安装

需要 JDK 17；产物按 Java 11 编译，兼容 2021.3 及以上版本的 IDE 运行时：

```bash
./gradlew buildPlugin
```

产物位于 `build/distributions/DSH Pilot-<version>.zip`，在 `Settings > Plugins` 中点击齿轮菜单选择 `Install Plugin from Disk...` 安装即可。

## 使用方法

### 生成提交信息

1. 打开 Git 提交面板，勾选要提交的变更
2. 点击提交信息框旁的 `Generate AI Commit Message`
3. 等待生成完成，结果会自动写入提交信息框；生成过程中可点击 `Stop Generation` 取消
4. 默认生成单行规范提交信息并带当前分支前缀，例如：
   ```text
   main:fix: 修复登录时的空指针异常【AI辅助】
   ```

如果使用了要求多行正文的自定义提示词模板，结果会保留标题与正文，并同样带分支前缀与 `【AI辅助】` 结尾：

```text
main:docs: 更新 README 并补充使用说明

- 重写插件介绍与功能说明
- 补充提交信息生成与 dsh Web 窗口配置步骤

【AI辅助】
```

### 使用 dsh Web 窗口

1. 点击 IDE 右侧工具栏的 `DSH Pilot`
2. 插件会启动本机 `dsh --profile web`，等待其输出访问地址后加载 Web UI
3. 当前项目会自动注册并选为 dsh 工作区，可直接开始对话、使用工具与斜杠命令
4. 关闭工具窗口或退出 IDE 时，插件会结束由它启动的 dsh 进程

## 配置说明

### 插件设置

打开 `Settings > Tools > DSH Pilot`：

- **提示词模板**：`{diff}` 表示 Git 变更内容，`{language}` 表示输出语言；模板缺少占位符时插件会自动补齐
- **输出语言**：支持 English、Chinese、Japanese、Korean、French、Spanish、German、Russian、Arabic、Portuguese
- **优先使用工程根目录的 `commit-prompt.txt`**：勾选且文件存在时，优先读取该文件内容作为模板
- **dsh 路径**：留空自动探测；Windows 可填写 `dsh.cmd` 的完整路径，点击“检测”可查看解析结果与版本
- **恢复默认提示词**：一键恢复内置默认模板

> 说明：旧版 AI Code Master 的自定义提示词保存在旧设置文件中，不会自动迁移到 DSH Pilot。如果你之前自定义过提示词，需要在上述设置页重新填写。

### dsh 配置

插件不提供模型设置页，模型相关配置请在 dsh 中完成。常见配置位置：

- 工作目录：`$DSH_HOME`，未设置时默认为 `~/.dsh`
- 模型路由：`$DSH_HOME/profiles/web/cordis.patch.yml`、`$DSH_HOME/cordis.patch.yml`
- 凭据：环境变量（登录 shell）、`$DSH_HOME/.credentials.yaml`、项目 `.env`、`$DSH_HOME/.env`

可先在终端确认 `dsh --profile web` 能正常打开并完成模型配置，再在 IDE 中使用。

## 常见问题

- **提示“未找到 dsh”**：确认终端中执行 `dsh --version` 正常；Windows 下确认 `dsh.cmd` 可用，插件会读取注册表 PATH 并扫描常见 Node 目录，如仍找不到可在 `Settings > Tools > DSH Pilot` 指定 dsh 路径或设置 `DSH_PATH`，重启 IDE 后重试。
- **生成提交信息较慢或报错**：如果无法直连模型，插件会回退到 `dsh --profile headless`，可先检查 dsh 配置与凭据是否可用。
- **生成结果变成问候语或无关内容**：通常说明模型没有按提交信息任务回答，常见于 vLLM 直连失败后回退到 `dsh --profile headless`。插件会拒绝非法格式并提示错误；可在 `Help > Show Log` 中搜索 `提交信息直连模型`、`回退 headless` 与 `原始返回`，确认实际走的路径。使用 vLLM 时请确保 dsh 的 `llm-pi-ai` 路由已配置 `api: openai-completions`、以 `/v1` 结尾的 `baseURL` 和可用凭据。
- **提示词没有生效**：确认保存了 `Settings > Tools > DSH Pilot` 的修改；若勾选了优先使用 `commit-prompt.txt`，检查工程根目录是否存在该文件；旧版 AI Code Master 的提示词不会自动迁移。
- **dsh Web 窗口启动失败**：在终端执行 `dsh --profile web` 检查是否正常；确认 Node.js 20+ 与 JCEF 可用，并查看 IDE 日志中的 `[dsh web]` 输出。旧版 dsh 不支持 `--no-open` 时，插件会自动去掉该参数重试；错误页可点击“重试启动”或“复制诊断信息”。
- **IntelliJ 2021.3 白屏**：2021.3 自带 JCEF（Chromium 89）不支持 dsh 前端的新语法和 API，插件会自动启用兼容模式改写脚本并注入 polyfill。如果仍显示空白或报错，请点击错误页的“复制诊断信息”查看 JCEF 版本与浏览器控制台错误；若 IDE 未启用 JCEF，可在 `Settings > Plugins` 中确认 JCEF 插件可用。
- **变更过大**：为控制耗时，提交信息生成最多读取约 20000 字符的 diff，超出部分会截断，建议拆分为较小的提交。

## 贡献与反馈

如果你在使用过程中遇到问题或有改进建议，请提交 issue 到我们的 GitHub 仓库：[https://github.com/zhangyanhui/AICodeMaster](https://github.com/zhangyanhui/AICodeMaster)

我们欢迎任何形式的贡献，包括但不限于：

- 提交 bug 报告
- 提出功能建议
- 贡献代码
- 改进文档

## 许可证

本项目采用 [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0) 许可证。

## 联系我们

如果你在使用过程中遇到任何问题，或者有任何建议和意见，欢迎通过以下方式联系我们：

- 邮箱：<yohannzhang@qq.com>

## 鸣谢

本项目是在以下开源项目上进行的改造，在此表示感谢：

- [AIGitCommit](https://github.com/HMYDK/AIGitCommit)
