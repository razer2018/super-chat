# SuperChat

基于 AI 的智能聊天助手 Demo，核心特色是**模仿用户说话的语气**。

## 项目简介

SuperChat 通过分析用户的口头禅、句式、语气、用词偏好，生成用户画像，并在 AI 回复时融入用户的说话风格，让回复听起来像用户自己说话。同时支持上传文档进行 RAG 问答。

- 开发语言：Java 17
- 构建工具：Maven 3.9+
- 核心依赖：Jackson（JSON）、Apache PDFBox（PDF 解析）、Apache POI（Word 解析）
- 技术栈最小化：Web 层使用 JDK 自带 HttpServer，零额外 Web 框架依赖；前端使用原生 HTML/CSS/JS，零构建零框架

## 核心功能

1. **风格学习**：每聊 3 句话，自动分析用户的口头禅、句式、语气、用词偏好，生成用户画像
2. **语气模仿**：AI 回复时融入用户的口头禅和句式，让回复听起来像用户自己说话
3. **意图路由**：模糊问题会反问澄清，情绪强烈会先共情，清晰问题直接回答
4. **RAG 文档问答**：支持上传 txt、md、pdf、docx 文档，基于文档内容回答问题

## 技术架构

### 后端模块

- `App.java`：程序入口，解析命令行参数，启动命令行模式或 Web 模式
- `Config.java`：从 `config.properties` 加载配置（API Key、模型名、接口地址）
- `LlmClient.java`：调用 LLM 接口，支持真实模式（OpenAI 兼容接口）和 Mock 模式
- `EmbeddingClient.java`：调用智谱 embedding-2 接口，文本向量化 + 余弦相似度计算
- `Router.java`：意图路由，判断消息是清晰、模糊还是情绪化
- `ProfileStore.java`：用户画像存储，持久化到 `~/.super-chat/profile.json`
- `Prompts.java`：所有 LLM prompt 模板
- `DocumentParser.java`：文档解析（txt/md/pdf/docx）+ 文本分块
- `RagStore.java`：RAG 文档存储与向量索引管理
- `RagService.java`：RAG 流程编排（检索 → 拼 prompt → 调 LLM）
- `WebServer.java`：基于 JDK HttpServer 的 Web 服务

### 前端

- `src/main/resources/static/index.html`：单页面，包含聊天区、用户画像面板、文档库面板

### LLM 与向量模型

- 对话模型：智谱 GLM-4-Flash（完全免费，每天 1000 次调用额度）
- 风格分析模型：默认复用对话模型
- 向量模型：智谱 embedding-2（免费），用于文档向量化与检索

## 配置说明

配置文件 `config.properties`（项目根目录）包含以下项：

| 配置项 | 说明 | 默认值 |
|--------|------|--------|
| `openai.api.key` | API 密钥，留空则走 Mock 模式 | （空） |
| `openai.base.url` | 接口地址 | https://open.bigmodel.cn/api/paas/v4 |
| `openai.model` | 对话模型 | glm-4-flash |
| `openai.style.model` | 风格分析模型 | glm-4-flash |

## 启动方式

```bash
# Web 模式（推荐，浏览器打开 http://localhost:8080）
mvn exec:java -Dexec.args="--web"

# 自定义端口
mvn exec:java -Dexec.args="--web --port=9090"

# 命令行模式
mvn exec:java
```

停止服务：在终端按 `Ctrl+C` 确保干净关闭。

## Web API 接口

| 接口 | 方法 | 说明 |
|------|------|------|
| `/` | GET | 静态聊天页面 |
| `/api/status` | GET | 查询当前模式与模型名 |
| `/api/chat` | POST | 发送消息并获取回复，支持 `rag` 开关 |
| `/api/profile` | GET | 查询当前用户画像 |
| `/api/profile/reset` | POST | 重置用户画像 |
| `/api/docs` | GET | 列出已上传文档 |
| `/api/docs/upload` | POST | 上传文档（multipart/form-data） |
| `/api/docs/delete` | POST | 删除文档（JSON `{docId}`） |

## 数据存储

用户画像和文档索引都存在 `~/.super-chat/` 目录下：

- `profile.json`：用户风格画像
- `rag-index.json`：RAG 文档向量索引（包含所有分块及其向量）
- `docs/`：上传的原始文档文件

## 意图路由规则

- **clear**（意图清晰）：直接回答
- **vague**（表达模糊，如"那个东西"、"帮我搞一下"）：反问澄清
- **emotion**（情绪强烈）：先共情，再处理事情

## RAG 工作流程

1. 上传文档 → 解析文本 → 分块（带重叠）→ 调 embedding-2 向量化 → 入库
2. 提问 → 问题向量化 → 余弦相似度检索 top-K 文档片段 → 拼入 prompt → 调 LLM 生成回答
3. 回答附带命中的文档片段和相似度得分，便于追溯

## 免费获取 API Key

到 https://open.bigmodel.cn 注册（GLM-4-Flash 模型完全免费，每天 1000 次），在「API Keys」页面创建新 Key，粘贴到 `config.properties` 的 `openai.api.key=` 后，重启服务即可切换真实 LLM 模式。
