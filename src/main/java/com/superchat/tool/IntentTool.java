package com.superchat.tool;

import com.superchat.IntentRecognizer;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 意图识别工具：复用现有 IntentRecognizer。
 * Planner 可在规划第一步先识别意图，作为后续步骤的上下文。
 *
 * 参数：{input: "用户消息", rag: true/false}
 * 返回：{ok, intent, label, confidence, reason}
 */
public class IntentTool implements Tool {

    @Override
    public String name() { return "intent"; }

    @Override
    public String description() {
        return "识别用户消息的任务意图。参数: {input: 用户消息, rag: 是否开启了文档问答}。"
                + "返回意图类型（chat/qa/doc_qa/code/translate/calc/emotion/vague）、置信度、理由。"
                + "可在规划第一步调用，帮助后续步骤选择工具。";
    }

    @Override
    public Object execute(Map<String, Object> args) throws Exception {
        String input = (String) args.get("input");
        boolean rag = Boolean.TRUE.equals(args.get("rag"));
        if (input == null || input.isBlank()) {
            throw new IllegalArgumentException("参数 input 不能为空");
        }
        IntentRecognizer.Result r = IntentRecognizer.recognize(input, rag);
        Map<String, Object> ret = new LinkedHashMap<>();
        ret.put("ok", true);
        ret.put("intent", r.intent.type);
        ret.put("label", r.intent.label);
        ret.put("confidence", Math.round(r.confidence * 100) / 100.0);
        ret.put("reason", r.reason);
        return ret;
    }
}
