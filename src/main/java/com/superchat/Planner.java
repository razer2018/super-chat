package com.superchat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superchat.tool.Tool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 规划器：调 LLM 把用户问题拆成多步工具调用计划。
 *
 * 输出 Plan 对象（thinking + steps）。
 * LLM 返回非法 JSON 时降级为空 plan（让 AgentController 直接走 LLM 回答），保证可用。
 */
public class Planner {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ToolExecutor toolExecutor;

    public Planner(ToolExecutor toolExecutor) {
        this.toolExecutor = toolExecutor;
    }

    /** 单步计划 */
    public static class Step {
        public int step;
        public String tool;
        public Map<String, Object> args;
        public String goal;
    }

    /** 完整计划 */
    public static class Plan {
        public String thinking;
        public List<Step> steps;
        public Plan(String thinking, List<Step> steps) { this.thinking = thinking; this.steps = steps; }
    }

    /**
     * 生成执行计划。
     * @param userInput 用户消息
     * @param ragOn 是否开启了文档问答
     * @return Plan（steps 可能为空，表示不需要工具，直接走 LLM 回答）
     */
    public Plan plan(String userInput, boolean ragOn) throws Exception {
        // 构造工具描述
        StringBuilder toolDesc = new StringBuilder();
        for (Tool t : toolExecutor.listTools()) {
            toolDesc.append("- ").append(t.name()).append(": ").append(t.description()).append("\n");
        }

        String prompt = Prompts.PLAN_GENERATE
                .replace("{{toolDescriptions}}", toolDesc.toString())
                .replace("{{hasDocs}}", ragOn ? "是" : "否")
                .replace("{{userInput}}", userInput);

        String result = LlmClient.callLLM(prompt, Config.get("openai.model", "glm-4-flash"));

        try {
            String json = extractJson(result);
            JsonNode node = MAPPER.readTree(json);
            String thinking = node.path("thinking").asText("");
            List<Step> steps = new ArrayList<>();
            JsonNode stepsNode = node.path("steps");
            if (stepsNode.isArray()) {
                for (JsonNode s : stepsNode) {
                    Step step = new Step();
                    step.step = s.path("step").asInt(steps.size() + 1);
                    step.tool = s.path("tool").asText("");
                    step.goal = s.path("goal").asText("");
                    JsonNode argsNode = s.path("args");
                    if (argsNode.isObject()) {
                        step.args = MAPPER.convertValue(argsNode, Map.class);
                    } else {
                        step.args = new LinkedHashMap<>();
                    }
                    // 跳过空工具名
                    if (!step.tool.isBlank()) steps.add(step);
                }
            }
            return new Plan(thinking, steps);
        } catch (Exception e) {
            System.err.println("[Planner] JSON 解析失败，降级为空 plan: " + e.getMessage());
            return new Plan("规划失败，直接回答", new ArrayList<>());
        }
    }

    /** 从 LLM 返回中提取 JSON（兼容纯 JSON / 代码块 / 混合文本） */
    private static String extractJson(String text) {
        if (text == null) return "{}";
        String s = text.trim();
        if (s.startsWith("```")) {
            int nl = s.indexOf('\n');
            if (nl > 0) s = s.substring(nl + 1);
            int lf = s.lastIndexOf("```");
            if (lf >= 0) s = s.substring(0, lf);
            s = s.trim();
        }
        if (s.startsWith("{") && s.endsWith("}")) return s;
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start >= 0 && end > start) return s.substring(start, end + 1);
        return s;
    }
}
