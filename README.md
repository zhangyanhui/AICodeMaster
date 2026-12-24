# DSH Pilot — IntelliJ IDEA AI 编程助手

DSH Pilot 是一款基于 AI 的 IntelliJ IDEA 插件，将 AI 能力直接融入你的开发流程，聚焦两个核心功能：一键生成规范的 Git 提交信息，以及在工具窗口中与 AI 进行上下文相关的编程对话。插件基于 dsh 构建，支持多种主流大模型，界面简洁，开箱即用。


## 与 dsh 的关系

DSH Pilot 是 dsh（DeepSeek Harness）在 IntelliJ IDEA 里的扩展，对话能力由 dsh 智能体驱动。首次使用时会自动准备 dsh 运行环境，不需要单独安装 dsh；本机需要 Node.js 20 及以上版本。

在 IDE 内可用：

- 多轮智能体对话，工具调用（读写项目文件、执行命令）
- 技能（skills）与上下文自动压缩
- 会话持久化，历史会话可回看
- 斜杠命令：`/fix`、`/explain`、`/comment`、`/test`、`/d2c`、`/clear`、`/model`、`/export`、`/help`

不可用：dsh Web 端独有的交互命令（`/compact`、`/goal`、`/plan`、`/permission`），因为 IDE 集成走的是 ACP 通道，这些命令依赖 Web 端的 RPC。菜单里保留入口，点击会提示不支持。

### 运行环境

- 插件自带 dsh 运行时，首次打开工具窗口会自动准备，不需要手动安装 dsh
- 本机已装 dsh **0.1.5 及以上**版本会直接复用，不重复下载
- 更早的版本（如 0.1.0、0.1.1）不会自动创建 ACP profile，启动即失败，插件会自动跳过并改用自带运行时
- 本机需要 Node.js 20 及以上版本
- 内网环境可在设置中配置 `dsh npm registry`、`dsh version`、`dsh runtime dir`，运行时目录默认 `~/.aicodemaster/runtime`

### 常见问题

- **首次打开一直停在“正在准备 dsh 运行环境”**：检查本机 Node 版本是否 20+，以及 npm 源（内网需在设置里配置）是否可达
- **提示“本机 dsh 版本过旧”**：这是正常行为，插件会自行安装新版运行时；也可以执行 `npm i -g @deepseek-ai/dsh@latest` 升级后重开工具窗口
- **启动报 `prepareProfile` / `profile` 相关错误**：多为复用了过旧的 dsh，升级全局 dsh 或在设置里指定 `dsh version` 即可


## 功能特点

- **dsh 智能体对话**：基于 dsh 的对话窗口，支持工具调用（读写项目文件、执行命令）与技能
- **斜杠命令**：`/fix`、`/explain`、`/comment`、`/test`、`/d2c` 等代码相关操作，输入 `/` 即可使用
- **上下文文件**：可添加项目文件作为对话上下文，让回答更精准
- **模型切换**：对话窗口内直接切换模型，与设置页面保持一致
- **会话历史**：多轮对话自动保留，可在历史会话间切换
- **AI 生成提交信息**：分析 Git 代码变更，一键生成简洁、规范的提交信息
- **回答代码高亮**：支持代码高亮显示、一键复制与 Markdown 表格
- **多模型支持**：支持 OpenAI、Gemini、DeepSeek、阿里云百炼、SiliconFlow、Ollama、vLLM 等

## 安装方法

1. 打开 IntelliJ IDEA
2. 进入 `File > Settings > Plugins` (Windows/Linux) 或 `IntelliJ IDEA > Preferences > Plugins` (Mac)
3. 点击 `Marketplace` 选项卡
4. 搜索 "DSH Pilot"
5. 点击 `Install` 安装插件
6. 安装完成后点击 `Restart IDE` 重启 IDE
7. 升级插件时先卸载旧版本再安装，避免 IDEA 提示插件来源冲突

首次打开工具窗口会自动准备 dsh 运行环境，需要本机有 Node.js 20 及以上版本。

## 使用方法

1. 安装并重启 IDE 后，在右侧工具栏打开 "DSH Pilot" 工具窗口
2. 在底部输入框输入问题，回车发送
3. 输入 `/` 可打开斜杠命令面板，例如 `/fix` 修复选中的代码、`/explain` 解释代码、`/test` 生成测试
4. 输入框右下角可切换当前模型，可选模型来自设置页面配置
5. 需要引用项目文件时，通过输入区的上下文入口添加文件
6. 在提交面板点击「Generate AI Commit Message」，根据 Git 变更生成提交信息

## 界面介绍

插件界面主要分为三部分：

1. **对话区**：展示提问与回答，支持代码高亮、代码块复制、Markdown 表格
2. **输入区**：输入问题与上下文文件，右侧为发送/停止按钮
3. **快捷键行**：斜杠命令入口、上下文入口、模型切换入口

## 配置说明

1. 打开 `Settings > Tools > DSH Pilot`
2. 配置模型服务：接口地址、API 密钥、模型名
3. 选择当前使用的模型，保存后工具窗的模型入口会同步更新
4. 内网环境可配置 dsh 的 npm 源、版本与运行时目录，留空则使用默认值
5. 点击 `OK` 或 `Apply` 保存

## 示例

使用 AI 生成提交信息：

```text
main:docs: 更新 README.md 并调整图片引用

更新 README.md 文件，新增智能问答和代码优化示例的图片引用：
- 替换 img_4.png 的说明内容
- 添加 img_6.png 作为代码优化示例的展示

确保文档更准确地反映项目功能与示例。
```

对话窗口中可直接提问，也可用斜杠命令，例如输入 `/explain` 解释选中的代码、`/fix` 给出修复建议；回答中的代码块支持一键复制。


## 贡献与反馈

如果你在使用过程中遇到问题或有改进建议，请提交 issue 到我们的 GitHub
仓库：[https://github.com/zhangyanhui/AICodeMaster](https://github.com/zhangyanhui/AICodeMaster)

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

## 作者的其他项目，欢迎体验

- 公众号：[诗在盛唐]
  ![img.png](/images/img.png)
- 小程序：[诗在盛唐]
  ![img_2.png](/images/img_2.png)
- 小程序：[不用上班倒计时]
  ![img_3.png](/images/img_3.png)
- 小程序：[模拟手机来电]
  ![img_5.png](/images/img_5.png)

## 鸣谢

本项目是在以下开源项目上进行的改造，在此表示感谢：

- [AIGitCommit](https://github.com/HMYDK/AIGitCommit)

