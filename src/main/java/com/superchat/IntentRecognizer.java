package com.superchat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 意图识别层：在用户消息进入回复生成前，先识别任务类型。
 *
 * 识别 8 类任务意图，每类对应一个 chip 标签和处理策略：
 *   chat       - 闲聊/问候/寒暄           → 普通对话回复
 *   qa         - 知识问答/事实查询         → 直接回答
 *   doc_qa     - 针对已上传文档提问        → 走 RAG 检索
 *   code       - 编程/代码/技术问题        → 代码风格回复
 *   translate  - 翻译请求                 → 翻译处理
 *   calc       - 计算/换算/数学            → 计算并回答
 *   emotion    - 情绪强烈/吐槽/倾诉        → 先共情再处理
 *   vague      - 表达模糊/指代不清         → 反问澄清
 *
 * 实现方式：真实 LLM 模式用 GLM 精准分类（JSON 输出 + 置信度），
 * Mock 模式用关键词规则兜底，保证无 API Key 也能演示。
 */
public class IntentRecognizer {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 意图类型枚举：type 是机器可读 key，label 是中文标签，chip 是前端展示用 emoji 标签 */
    public enum IntentType {
        CHAT     ("chat",      "闲聊",     "💬 闲聊"),
        QA       ("qa",        "问答",     "❓ 问答"),
        DOC_QA   ("doc_qa",    "文档问答", "📚 文档问答"),
        CODE     ("code",      "代码",     "💻 代码"),
        TRANSLATE("translate", "翻译",     "🌐 翻译"),
        CALC     ("calc",      "计算",     "🔢 计算"),
        EMOTION  ("emotion",   "共情",     "💝 共情"),
        VAGUE    ("vague",     "澄清",     "🤔 澄清");

        public final String type;
        public final String label;
        public final String chip;
        IntentType(String type, String label, String chip) {
            this.type = type; this.label = label; this.chip = chip;
        }
        public static IntentType fromType(String t) {
            if (t == null) return CHAT;
            for (IntentType it : values()) if (it.type.equalsIgnoreCase(t.trim())) return it;
            return CHAT;
        }
    }

    /** 识别结果 */
    public static class Result {
        public final IntentType intent;
        public final double confidence;
        public final String reason;
        public Result(IntentType intent, double confidence, String reason) {
            this.intent = intent; this.confidence = confidence; this.reason = reason;
        }
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("intent", intent.type);
            m.put("label", intent.label);
            m.put("chip", intent.chip);
            m.put("confidence", Math.round(confidence * 100) / 100.0);
            m.put("reason", reason);
            return m;
        }
    }

    /**
     * 识别意图：真实模式调 LLM，Mock 模式走规则。
     * ragOn=true 时若识别为 doc_qa，调用方可据此开启 RAG 流程。
     */
    public static Result recognize(String input, boolean ragOn) throws Exception {
        if (LlmClient.isRealMode()) {
            return recognizeByLLM(input, ragOn);
        }
        return recognizeByRule(input, ragOn);
    }

    // ==================== LLM 识别 ====================
    private static Result recognizeByLLM(String input, boolean ragOn) throws Exception {
        String prompt = Prompts.INTENT_RECOGNIZE
                .replace("{{userInput}}", input)
                .replace("{{hasDocs}}", ragOn ? "是" : "否");
        String result = LlmClient.callLLM(prompt, Config.get("openai.model", "glm-4-flash"));
        try {
            String json = extractJson(result);
            JsonNode node = MAPPER.readTree(json);
            String type = node.path("intent").asText("chat");
            double conf = node.path("confidence").asDouble(0.8);
            String reason = node.path("reason").asText("");
            IntentType it = IntentType.fromType(type);
            // 如果用户没开 RAG 但 LLM 说是 doc_qa，降级为 qa
            if (it == IntentType.DOC_QA && !ragOn) it = IntentType.QA;
            return new Result(it, conf, reason);
        } catch (Exception e) {
            System.err.println("[意图识别] LLM JSON 解析失败，回退规则: " + e.getMessage());
            return recognizeByRule(input, ragOn);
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

    // ==================== 规则识别（Mock 兜底 + LLM 失败降级） ====================
    private static Result recognizeByRule(String input, boolean ragOn) {
        String s = input.toLowerCase();

        // 1. 情绪强烈
        String[] angryKeys = {"气死", "烦死", "受不了", "崩溃", "卧槽", "我去", "离谱", "过分", "气", "傻逼", "垃圾", "恶心"};
        String[] sadKeys = {"难过", "哭", "伤心", "累", "委屈", "孤独", "绝望", "失败", "不行了", "撑不住"};
        for (String k : angryKeys) if (input.contains(k)) return new Result(IntentType.EMOTION, 0.85, "检测到强烈情绪词: " + k);
        for (String k : sadKeys) if (input.contains(k)) return new Result(IntentType.EMOTION, 0.8, "检测到负面情绪词: " + k);

        // 2. 翻译
        if (containsAny(input, "翻译", "translate", "译成", "译为", "英文怎么说", "中文怎么说", "英语怎么说")
                || (containsAny(input, "英文", "英语", "中文", "日文", "日语") && containsAny(input, "怎么说", "怎么讲", "翻译"))) {
            return new Result(IntentType.TRANSLATE, 0.85, "包含翻译相关关键词");
        }

        // 3. 计算
        if (containsAny(input, "计算", "算一下", "算算", "等于多少", "换算")
                || s.matches(".*[\\d.]+\\s*[+\\-*/×÷].*[\\d.]+.*")
                || s.matches(".*多少[加减乘除以].*")) {
            return new Result(IntentType.CALC, 0.85, "包含计算表达式或关键词");
        }

        // 4. 代码
        if (containsAny(input, "代码", "code", "函数", "function", "bug", "报错", "异常", "报异常",
                "java", "python", "javascript", "js", "html", "css", "sql", "sql",
                "怎么写", "怎么实现", "编程", "算法", "编译", "运行报错")
                || s.matches(".*\\b(public|private|class|def|import|var|let|const)\\b.*")) {
            return new Result(IntentType.CODE, 0.8, "包含编程相关关键词");
        }

        // 5. 文档问答（仅在开了 RAG 且有文档时）
        if (ragOn && containsAny(input, "文档", "资料", "上传的", "文档里", "文档中", "根据文档", "文档提到")) {
            return new Result(IntentType.DOC_QA, 0.8, "显式提到文档");
        }

        // 6. 模糊/指代不清
        String[] vagueKeys = {"那个", "这个", "东西", "搞一下", "就是", "嗯", "一下", "它", "他", "她", "啥", "帮我", "xxx"};
        int vagueCount = 0;
        for (String k : vagueKeys) if (input.contains(k)) vagueCount++;
        if (vagueCount >= 2 || input.length() < 5) {
            return new Result(IntentType.VAGUE, 0.7, "表达模糊或过短");
        }

        // 7. 问答：含疑问词且非闲聊
        if (containsAny(input, "什么是", "是什么", "为什么", "怎么", "如何", "哪些", "是不是", "吗", "？", "?")
                && !containsAny(input, "你好", "hi", "hello", "嗨", "早上好", "晚上好")) {
            return new Result(IntentType.QA, 0.75, "包含疑问词");
        }

        // 8. 闲聊（默认）
        return new Result(IntentType.CHAT, 0.7, "默认闲聊");
    }

    private static boolean containsAny(String src, String... keys) {
        if (src == null) return false;
        for (String k : keys) if (src.contains(k)) return true;
        return false;
    }
}
