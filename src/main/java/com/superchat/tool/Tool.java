package com.superchat.tool;

import java.util.Map;

/**
 * 工具接口：所有 Agent 可调用的工具都实现此接口。
 *
 * 工具注册到 ToolExecutor 后，Planner 可在 plan 中通过 name 选用。
 * execute 由 ToolExecutor 统一调用，参数已做校验，异常由 ToolExecutor 包装。
 */
public interface Tool {

    /** 工具唯一名称（Planner 在 plan 中用这个 name 选用工具） */
    String name();

    /** 工具描述（告诉 LLM 这个工具能做什么、什么时候用） */
    String description();

    /**
     * 执行工具。
     * @param args 工具参数（来自 Planner 输出的 plan.steps[i].args）
     * @return 工具结果（任意可序列化为 JSON 的对象：String / Map / List 等）
     * @throws Exception 工具内部异常，由 ToolExecutor 捕获并包装为 tool_result(ok:false)
     */
    Object execute(Map<String, Object> args) throws Exception;
}
