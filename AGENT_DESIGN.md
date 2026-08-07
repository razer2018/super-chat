# SuperChat Agent 架构设计文档

> 在现有 Web 聊天 + 意图识别 + RAG 基础上，新增多步推理与工具调用能力，让 LLM 自主拆解步骤、选用工具、迭代思考，最终流式输出回答。

## 1. 设计目标

| 目标 | 说明 |
|------|------|
| 多步推理 | 复杂问题（如"算 1+2+3 再结合 README 看项目能否做 RAG"）由 LLM 自主拆成多个步骤，而非一次性回答 |
| 工具调用 | LLM 可选择调用已注册的工具（RAG 检索 / 计算 / 翻译 / 列文档等），拿结果再思考 |
| 过程可见 | 前端实时展示思考步骤、工具调用参数、工具返回结果，不再是黑盒 |
| 向后兼容 | 现有 chat / RAG / 风格模仿 / 意图识别链路 100% 保留，仅对复杂意图走 Agent 路径 |
| 可扩展 | 工具统一接口，未来新增 WebSearch / DB / API 工具无需改 Agent 核心 |

## 2. 三层架构

```
┌─────────────────────────────────────────────────────┐
│  前端 UI 层                                          │
│  思考步骤面板 + 工具调用卡片 + 聊天气泡（流式）       │
└─────────────────────────────────────────────────────┘
              ▲ SSE 事件：thinking / tool_call / tool_result / delta / done
              │
┌─────────────────────────────────────────────────────┐
│  Agent 核心层                                        │
│  AgentController ─ Planner ─ ToolExecutor ─ Reflector│
└─────────────────────────────────────────────────────┘
              │ 调用                      │ 复用
              ▼                           ▼
┌─────────────────────────────────────────────────────┐
│  工具 & 能力层                                       │
│  RagTool · ListDocsTool · CalculatorTool            │
│  TranslateTool · IntentTool · 扩展点（WebSearch…）   │
└─────────────────────────────────────────────────────┘
```

### 2.1 前端 UI 层
- 思考步骤面板：每一步 thinking 以 chip 形式展示（"步骤 1/3：计算 1+2+3"）
- 工具调用卡片：`tool_call(参数) → tool_result` 折叠卡片，可展开查看检索片段/计算结果
- 聊天气泡：保留现有流式 delta + 意图 chip + 来源卡片

### 2.2 Agent 核心层
| 组件 | 职责 |
|------|------|
| AgentController | 主循环入口：Planner 拿 plan → 循环执行 ToolExecutor → ≤maxSteps 或 final_answer 停止 → 流式生成最终回答 |
| Planner | 调 LLM 输出 JSON plan：`{thinking, steps:[{stepNum, tool, args, goal}]}`；意图识别结果作为上下文输入 |
| ToolExecutor | 按 tool name 找已注册 Tool，参数校验、异常包装、计时；返回 `{ok, result, error, durationMs}` |
| Reflector | 可选：工具失败/结果不理想时，让 LLM 反思并重新规划下一步 |

### 2.3 工具层
所有工具实现统一 `Tool` 接口，注册后 Planner 可自动选用。

| 工具 | 作用 | 实现方式 |
|------|------|---------|
| RagTool | 文档检索 | 复用现有 EmbeddingClient + RagStore，返回 topK hits |
| ListDocsTool | 列出已上传文档 | 复用 `ragStore.listDocuments()` |
| CalculatorTool | 解数学表达式 | 手写递归下降解析器（零依赖，白名单防注入） |
| TranslateTool | 翻译 | 复用 LlmClient + 翻译专用 prompt |
| IntentTool | 识别意图 | 复用现有 IntentRecognizer.recognize() |
| 扩展点 | WebSearch / DB / API | 未来接入，不改 Agent 核心 |

## 2b. 架构组件关系图

下图为 Mermaid 格式，支持在 VS Code（Markdown Preview Mermaid Support 插件）、Typora、Notion、GitHub 等平台直接渲染。

```mermaid
flowchart TB
    subgraph UI [前端 UI 层]
        A0[用户输入框]
        A1[聊天气泡<br/>流式 delta]
        A2[🧠 思考步骤 chip<br/>thinking 事件]
        A3[🧰 工具调用卡片<br/>可折叠 tool_call/tool_result]
        A4[📚 来源卡片<br/>RAG hits]
    end

    subgraph CORE [Agent 核心层]
        B1[AgentController<br/>主循环 maxSteps=5]
        B2[Planner<br/>LLM 输出 JSON plan]
        B3[ToolExecutor<br/>注册表 + 异常包装 + 计时]
        B4[Reflector<br/>可选：反思/重新规划]
    end

    subgraph TOOL [工具 & 能力层]
        C1[RagTool<br/>文档检索]
        C2[ListDocsTool<br/>列文档]
        C3[CalculatorTool<br/>数学计算]
        C4[TranslateTool<br/>翻译]
        C5[IntentTool<br/>意图识别]
        C6[扩展点<br/>WebSearch / DB / API...]
    end

    subgraph LEGACY [已复用的现有能力]
        D1[EmbeddingClient]
        D2[RagStore / RagService]
        D3[IntentRecognizer]
        D4[LlmClient]
        D5[ProfileStore]
    end

    A0 -- "POST /api/chat" --> B1
    B1 -- "plan(query,ragOn)" --> B2
    B2 -- "读工具描述" --> B3
    B1 -- "execute(tool,args)" --> B3
    B3 -- "调用 Tool.execute" --> TOOL
    C1 -- "向量化+检索" --> D1 & D2
    C5 -- "意图分类" --> D3
    C4 & B2 & B1 -- "流式 / 非流式" --> D4
    B1 -- "风格画像" --> D5
    B3 -- "thinking / tool_call / tool_result" --> A2 & A3
    B1 -- "delta" --> A1
    B1 -- "sources" --> A4
```

渲染说明：
- **最上层 UI**：用户输入 → 5 种展示组件（回答文本 / 思考步骤 / 工具卡片 / RAG 来源 / 画像 chip）
- **中间层 CORE**：数据流是 `AgentController` 指挥 → `Planner` 拆步骤 → 循环 `ToolExecutor` 调工具
- **下层 TOOL + LEGACY**：每个 Tool 不做"从零实现"，而是直接代理到你已有的模块（EmbeddingClient / IntentRecognizer / LlmClient / ProfileStore），零重复代码

## 3. 时序流程

示例提问："帮我算 1+2+3 等于多少，再结合 README 文档说这个项目能做 RAG 吗？"

### 3.1 Mermaid 时序泳道图

```mermaid
sequenceDiagram
    actor U as 用户/前端
    participant W as WebServer<br/>handleChat
    participant A as AgentController
    participant P as Planner<br/>(调 LLM)
    participant T as ToolExecutor
    participant C as CalculatorTool
    participant R as RagTool
    participant L as LLM<br/>(最终回答流式)

    U->>W: POST /api/chat {input, rag}
    W->>W: 意图识别 → QA/CODE/CALC
    Note over W: IntentRouter.route → STRATEGY_AGENT
    W->>W: 发 SSE intent + tag(Agent)
    W->>A: agentController.run(input, rag, emitEvent)

    %% Step 0: 规划
    A->>P: plan(input, ragOn)
    P->>P: 调 LLM 输出 JSON plan
    P-->>A: plan: [step1: calculator,<br/>step2: rag]
    A->>U: SSE thinking(🧠 规划思路 + totalSteps=2)

    %% Step 1: CalculatorTool
    A->>U: SSE thinking(步骤 1/2：计算 1+2+3)
    A->>U: SSE tool_call(calculator, {expr})
    A->>T: execute("calculator", {expr:"1+2+3"})
    T->>C: CalculatorTool.execute(args)
    C-->>T: {ok:true, result:"6"} 2ms
    T-->>A: {ok, result:"6", durationMs:2}
    A->>U: SSE tool_result(step1, ok=true, result=6)

    %% Step 2: RagTool
    A->>U: SSE thinking(步骤 2/2：检索 RAG 相关片段)
    A->>U: SSE tool_call(rag, {query:"项目是否支持 RAG"})
    A->>T: execute("rag", {query:"...支持 RAG"})
    T->>R: RagTool.execute(args)
    R->>R: embed(query) + ragStore.search()
    R-->>T: {ok:true, hits:[{doc,score,text}*3]}
    T-->>A: {ok, result:{hits:[...]}, durationMs:XXX}
    A->>U: SSE tool_result(step2, ok=true, hits=3条)

    %% 最终回答
    A->>A: 拼 AGENT_FINAL_ANSWER prompt<br/>(问题+画像+所有工具结果)
    A->>L: LlmClient.callLLMStream → Consumer<token>
    loop 流式逐 token
        L-->>A: token
        A->>U: SSE delta(text=token)
    end
    A-->>W: Result(sources, toolResults)
    W->>U: SSE done(tag, sources, profile)
```

渲染说明（5 条泳道，从左到右时间推进）：
- **用户/前端**：发送请求、逐次接收 7 类 SSE 事件渲染 UI
- **WebServer**：做意图路由 + SSE 写入桥接，是入口
- **AgentController**：整个流程的"总调度"，每一步都先通知 UI 再执行
- **Planner / ToolExecutor / Tools / LLM**：各司其职，横向箭头清晰体现"调用-返回"关系

### 3.2 文字时序描述（无 Mermaid 渲染时快速理解）
```
用户 POST /api/chat
  │
  ▼
AgentController.run(query, ragOn, emitEvent, maxSteps=5)
  │
  ├─► Planner.plan(query, intent) 
  │     返回 plan: [step1: CalculatorTool("1+2+3"), step2: ListDocsTool, step3: RagTool("RAG")]
  │
  ├─► emit SSE thinking("步骤 1/3：计算 1+2+3")
  ├─► ToolExecutor.execute("CalculatorTool", {expr:"1+2+3"})
  │     返回 {ok:true, result:"6"}
  ├─► emit SSE tool_call + tool_result
  │
  ├─► emit SSE thinking("步骤 2/3：列出文档")
  ├─► ToolExecutor.execute("ListDocsTool", {})
  │     返回 {ok:true, result:[{name:"README.md", chunks:10}, ...]}
  │
  ├─► emit SSE thinking("步骤 3/3：检索 RAG 相关片段")
  ├─► ToolExecutor.execute("RagTool", {query:"项目是否支持 RAG"})
  │     返回 {ok:true, result:[{doc:"README.md", score:0.55, text:"..."}, ...]}
  │
  └─► 所有步骤完成 → LLM 流式生成最终回答
        emit SSE delta("1+2+3=6，项目已支持 RAG...")
        emit SSE done({sources, profile})
```

## 4. SSE 事件协议

| 事件 type | 载荷 | 时机 |
|-----------|------|------|
| `intent` | `{intent, label, chip, confidence, reason}` | 意图识别后（沿用现有） |
| `thinking` | `{step, total, text}` | 每步执行前 |
| `tool_call` | `{step, tool, args}` | 工具调用前 |
| `tool_result` | `{step, tool, ok, result, error, durationMs}` | 工具返回后 |
| `tag` | `{tag}` | 最终回答标签（沿用现有） |
| `delta` | `{text}` | 最终回答逐 token（沿用现有） |
| `done` | `{tag, sources, profile, profileUpdated, newCatchphrases}` | 全部完成 |
| `error` | `{error}` | 任意阶段异常 |

## 5. 代码结构

### 5.1 新增文件
```
src/main/java/com/superchat/
├── tool/
│   ├── Tool.java              # 工具接口
│   ├── RagTool.java           # 文档检索（复用 RagService）
│   ├── ListDocsTool.java      # 列出文档（复用 ragStore）
│   ├── CalculatorTool.java    # 数学计算（ScriptEngine）
│   ├── TranslateTool.java     # 翻译（复用 LlmClient）
│   └── IntentTool.java        # 意图识别（复用 IntentRecognizer）
├── Planner.java               # LLM 拆步骤
├── ToolExecutor.java          # 工具注册表 + 执行
└── AgentController.java       # 主循环
```

### 5.2 修改文件
| 文件 | 改动 |
|------|------|
| `WebServer.java` | handleChat 中：qa/code/translate/calc/doc_qa 意图走 AgentController，chat/vague/emotion 走旧路径 |
| `Prompts.java` | 新增 PLAN_GENERATE 模板 |
| `index.html` | sendMessage SSE 解析新增 thinking/tool_call/tool_result 三个事件分支 |

## 6. 安全与可靠性

| 风险 | 对策 |
|------|------|
| Planner 死循环 | maxSteps=5 硬上限，超限强制让 LLM 总结已有结果回答 |
| CalculatorTool 注入 | 正则白名单只允许 `数字 +-*/().空格`，拒绝其他字符 |
| 工具异常中断 | 单个 Tool 抛错 → 包装成 `tool_result(ok:false)` 推给 LLM，让它换策略，不中断主流程 |
| LLM 返回非法 JSON | Planner 解析失败时降级为单步 plan（直接走 LLM 回答），保证可用 |
| Agent 路径不稳定 | 默认仅复杂意图走 Agent，简单意图走已验证的旧链路；前端不处理新事件也能正常聊天 |

## 7. 接入策略（渐进式）

| 意图 | 走哪条路径 | 理由 |
|------|-----------|------|
| chat | 旧路径 | 简单闲聊，无需工具 |
| vague | 旧路径（反问） | 需要澄清，不适合多步 |
| emotion | 旧路径（共情） | 情绪优先，不适合工具 |
| qa | Agent 路径 | 可能需要 RAG 检索 |
| code | Agent 路径 | 可能需要查文档/代码 |
| translate | Agent 路径 | 走 TranslateTool |
| calc | Agent 路径 | 走 CalculatorTool，避免 LLM 算错 |
| doc_qa | Agent 路径 | 走 RagTool |

## 8. 验证用例

| 用例 | 输入 | 期望工具链 |
|------|------|-----------|
| 纯计算 | "算一下 123 * 456" | CalculatorTool |
| 文档问答 | "README 里说支持哪些格式" | RagTool |
| 多步混合 | "算 1+2+3 再看 README 能不能做 RAG" | CalculatorTool → RagTool |
| 翻译 | "把'你好'翻译成英文" | TranslateTool |
| 闲聊（不走 Agent） | "你好啊" | 旧路径直接回答 |
