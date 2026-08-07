package com.superchat.tool;

import com.superchat.Config;
import com.superchat.LlmClient;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 翻译工具：复用 LlmClient 调用 LLM 做专门翻译。
 * 单独成工具而非直接走普通对话，是因为 Planner 可以在多步任务中显式调用翻译，
 * 把翻译结果作为中间产物喂给后续步骤。
 *
 * 参数：{text: "待翻译文本", target: "目标语言"}
 * 返回：{ok, text, target, translation}
 */
public class TranslateTool implements Tool {

    private static final String PROMPT = """
            把下面文本翻译成%s，只返回译文，不要其他内容。

            原文：
            %s

            译文：""";

    @Override
    public String name() { return "translate"; }

    @Override
    public String description() {
        return "把文本翻译成指定语言。参数: {text: 待翻译文本, target: 目标语言（如英文/中文/日文）}。"
                + "返回译文。用于需要跨语言转换的场景。";
    }

    @Override
    public Object execute(Map<String, Object> args) throws Exception {
        String text = (String) args.get("text");
        String target = (String) args.getOrDefault("target", "英文");
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("参数 text 不能为空");
        }
        String prompt = String.format(PROMPT, target, text);
        String translation = LlmClient.callLLM(prompt, Config.get("openai.model", "glm-4-flash"));

        Map<String, Object> ret = new LinkedHashMap<>();
        ret.put("ok", true);
        ret.put("text", text);
        ret.put("target", target);
        ret.put("translation", translation.trim());
        return ret;
    }
}
