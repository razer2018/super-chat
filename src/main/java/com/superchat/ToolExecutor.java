package com.superchat;

import com.superchat.tool.Tool;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工具执行器：维护工具注册表，按 name 查找并执行工具。
 *
 * 职责：
 *   1. 注册工具（启动时一次性注册所有工具）
 *   2. 按 name 执行工具，参数校验、异常包装、计时
 *   3. 返回统一结构 {ok, tool, result, error, durationMs}
 *
 * 异常不抛出：单个工具失败时返回 ok:false，让 Agent 继续下一步或让 LLM 换策略。
 */
public class ToolExecutor {

    private final Map<String, Tool> registry = new ConcurrentHashMap<>();

    /** 注册工具 */
    public void register(Tool tool) {
        registry.put(tool.name(), tool);
    }

    /** 获取所有已注册工具（供 Planner 构造工具描述） */
    public List<Tool> listTools() {
        return List.copyOf(registry.values());
    }

    /**
     * 执行工具。
     * @param toolName 工具 name
     * @param args 工具参数
     * @return 执行结果 {ok, tool, result, error, durationMs}
     */
    public Map<String, Object> execute(String toolName, Map<String, Object> args) {
        Map<String, Object> ret = new LinkedHashMap<>();
        ret.put("tool", toolName);
        long start = System.currentTimeMillis();

        Tool tool = registry.get(toolName);
        if (tool == null) {
            ret.put("ok", false);
            ret.put("error", "未注册的工具: " + toolName);
            ret.put("durationMs", System.currentTimeMillis() - start);
            return ret;
        }

        try {
            if (args == null) args = Map.of();
            Object result = tool.execute(args);
            ret.put("ok", true);
            ret.put("result", result);
        } catch (IllegalArgumentException e) {
            // 参数错误
            ret.put("ok", false);
            ret.put("error", "参数错误: " + e.getMessage());
        } catch (Exception e) {
            // 工具内部异常
            ret.put("ok", false);
            ret.put("error", (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
        ret.put("durationMs", System.currentTimeMillis() - start);
        return ret;
    }
}
