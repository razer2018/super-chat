package com.superchat;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Agent 主控制器：多步推理 + 工具调用循环。
 *
 * 流程：
 *   1. Planner 生成 plan（thinking + steps）
 *   2. 逐步执行 steps[i]：先发 thinking 事件，再发 tool_call，执行后发 tool_result
 *   3. 所有步骤完成后，把「用户问题 + 所有工具结果」喂给 LLM 流式生成最终回答（delta 事件）
 *   4. 返回 {sources, toolResults} 给调用方（WebServer 用于 done 事件）
 *
 * 安全保障：
 *   - maxSteps 硬上限（默认 5），防止死循环
 *   - 单个工具异常不中断主流程，由 ToolExecutor 包装为 ok:false
 *   - Planner 解析失败时降级为空 plan，直接走 LLM 回答
 */
public class AgentController {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int DEFAULT_MAX_STEPS = 5;

    private final Planner planner;
    private final ToolExecutor toolExecutor;
    private final ProfileStore profileStore;

    public AgentController(Planner planner, ToolExecutor toolExecutor, ProfileStore profileStore) {
        this.planner = planner;
        this.toolExecutor = toolExecutor;
        this.profileStore = profileStore;
    }

    /**
     * 运行 Agent。
     * @param userInput 用户消息
     * @param ragOn 是否开启了文档问答
     * @param emitEvent SSE 事件回调：(type, payload)
     * @throws Exception 不可恢复的异常（如 LLM 完全不可用）
     */
    public Result run(String userInput, boolean ragOn,
                      BiConsumer<String, Object> emitEvent) throws Exception {
        return run(userInput, ragOn, emitEvent, DEFAULT_MAX_STEPS);
    }

    public Result run(String userInput, boolean ragOn,
                      BiConsumer<String, Object> emitEvent, int maxSteps) throws Exception {

        // 1. 规划
        Planner.Plan plan = planner.plan(userInput, ragOn);
        // 推送规划思考（让用户看到 Agent 在想什么）
        Map<String, Object> planEvt = new LinkedHashMap<>();
        planEvt.put("thinking", plan.thinking);
        planEvt.put("totalSteps", Math.min(plan.steps.size(), maxSteps));
        emitEvent.accept("thinking", planEvt);

        // 2. 逐步执行
        List<Map<String, Object>> toolResults = new ArrayList<>();
        int executed = 0;
        for (Planner.Step step : plan.steps) {
            if (executed >= maxSteps) {
                // 超过上限，停止执行剩余步骤
                Map<String, Object> limit = new LinkedHashMap<>();
                limit.put("step", executed + 1);
                limit.put("text", "已达最大步数 " + maxSteps + "，停止后续步骤");
                emitEvent.accept("thinking", limit);
                break;
            }
            executed++;

            // 2.1 发 thinking 事件（这一步要做什么）
            Map<String, Object> thinkEvt = new LinkedHashMap<>();
            thinkEvt.put("step", executed);
            thinkEvt.put("total", Math.min(plan.steps.size(), maxSteps));
            thinkEvt.put("text", step.goal == null || step.goal.isBlank()
                    ? "调用工具: " + step.tool
                    : step.goal);
            emitEvent.accept("thinking", thinkEvt);

            // 2.2 发 tool_call 事件（参数）
            Map<String, Object> callEvt = new LinkedHashMap<>();
            callEvt.put("step", executed);
            callEvt.put("tool", step.tool);
            callEvt.put("args", step.args);
            emitEvent.accept("tool_call", callEvt);

            // 2.3 执行工具
            Map<String, Object> execResult = toolExecutor.execute(step.tool, step.args);

            // 2.4 发 tool_result 事件
            Map<String, Object> resEvt = new LinkedHashMap<>();
            resEvt.put("step", executed);
            resEvt.put("tool", step.tool);
            resEvt.put("ok", execResult.get("ok"));
            resEvt.put("result", execResult.get("result"));
            resEvt.put("error", execResult.get("error"));
            resEvt.put("durationMs", execResult.get("durationMs"));
            emitEvent.accept("tool_result", resEvt);

            // 2.5 收集结果用于最终回答
            Map<String, Object> tr = new LinkedHashMap<>();
            tr.put("step", executed);
            tr.put("tool", step.tool);
            tr.put("goal", step.goal);
            tr.put("ok", execResult.get("ok"));
            tr.put("result", execResult.get("result"));
            tr.put("error", execResult.get("error"));
            toolResults.add(tr);
        }

        // 3. 流式生成最终回答
        // 3.1 构造工具结果上下文
        StringBuilder toolCtx = new StringBuilder();
        if (toolResults.isEmpty()) {
            toolCtx.append("（无工具调用）");
        } else {
            for (Map<String, Object> tr : toolResults) {
                toolCtx.append("[步骤 ").append(tr.get("step")).append("] 工具: ").append(tr.get("tool")).append("\n");
                toolCtx.append("  目的: ").append(tr.get("goal")).append("\n");
                toolCtx.append("  成功: ").append(tr.get("ok")).append("\n");
                if (Boolean.TRUE.equals(tr.get("ok"))) {
                    try {
                        toolCtx.append("  结果: ").append(MAPPER.writeValueAsString(tr.get("result"))).append("\n");
                    } catch (Exception e) {
                        toolCtx.append("  结果: (序列化失败)\n");
                    }
                } else {
                    toolCtx.append("  错误: ").append(tr.get("error")).append("\n");
                }
                toolCtx.append("\n");
            }
        }

        // 3.2 拼 prompt 并流式生成
        ProfileStore.Profile profile = profileStore.load();
        String userProfile = profileStore.toPromptString(profile);
        String prompt = Prompts.AGENT_FINAL_ANSWER
                .replace("{{userInput}}", userInput)
                .replace("{{userProfile}}", userProfile)
                .replace("{{toolResults}}", toolCtx.toString());

        LlmClient.callLLMStream(prompt, Config.get("openai.model", "glm-4-flash"), token -> {
            emitEvent.accept("delta", Map.of("text", token));
        });

        // 4. 提取 RAG 来源（如果 RagTool 被调用过，把 hits 汇总给前端展示）
        List<Map<String, Object>> sources = new ArrayList<>();
        for (Map<String, Object> tr : toolResults) {
            if (!"rag".equals(tr.get("tool"))) continue;
            if (!Boolean.TRUE.equals(tr.get("ok"))) continue;
            Object result = tr.get("result");
            if (!(result instanceof Map)) continue;
            Object hits = ((Map<?, ?>) result).get("hits");
            if (!(hits instanceof List)) continue;
            for (Object h : (List<?>) hits) {
                if (h instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> hm = (Map<String, Object>) h;
                    Map<String, Object> s = new LinkedHashMap<>();
                    s.put("doc", hm.get("doc"));
                    s.put("score", hm.get("score"));
                    Object text = hm.get("text");
                    String ts = text == null ? "" : text.toString();
                    s.put("text", ts.length() > 200 ? ts.substring(0, 200) + "..." : ts);
                    sources.add(s);
                }
            }
        }

        return new Result(sources, toolResults);
    }

    /** Agent 运行结果 */
    public static class Result {
        public final List<Map<String, Object>> sources;
        public final List<Map<String, Object>> toolResults;
        public Result(List<Map<String, Object>> sources, List<Map<String, Object>> toolResults) {
            this.sources = sources; this.toolResults = toolResults;
        }
    }
}
