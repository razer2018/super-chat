package com.superchat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;

/**
 * LLM 调用：支持真实 OpenAI 兼容接口 + Mock 模式
 */
public class LlmClient {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();

    public static boolean isRealMode() {
        return Config.hasApiKey();
    }

    // ==================== 真实 LLM 调用 ====================
    public static String callLLM(String prompt, String model) throws Exception {
        String apiKey = Config.get("openai.api.key", "");
        String baseUrl = Config.get("openai.base.url", "https://api.openai.com/v1");
        String useModel = (model != null && !model.isEmpty()) ? model : Config.get("openai.model", "gpt-4o-mini");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", useModel);
        body.put("temperature", 0.8);
        List<Map<String, String>> messages = new ArrayList<>();
        Map<String, String> msg = new LinkedHashMap<>();
        msg.put("role", "user");
        msg.put("content", prompt);
        messages.add(msg);
        body.put("messages", messages);

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/chat/completions"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                .timeout(Duration.ofSeconds(60))
                .build();

        HttpResponse<String> res = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) {
            // 错误体可能很长，只截取前 300 字符用于排查
            String errBody = res.body();
            if (errBody != null && errBody.length() > 300) errBody = errBody.substring(0, 300) + "...";
            throw new RuntimeException("LLM 调用失败 HTTP " + res.statusCode() + ": " + errBody);
        }
        JsonNode json = MAPPER.readTree(res.body());
        // 优先取 content；若为空（如开了 reasoning 的模型），尝试 reasoning_content 兜底
        String content = json.path("choices").get(0).path("message").path("content").asText().trim();
        if (content.isEmpty()) {
            content = json.path("choices").get(0).path("message").path("reasoning_content").asText().trim();
        }
        return content;
    }

    /**
     * 流式调用 LLM：每收到一个 token 片段就回调 onToken。
     * 通过 OpenAI 兼容接口的 stream:true（SSE 协议）实现。
     */
    public static void callLLMStream(String prompt, String model, Consumer<String> onToken) throws Exception {
        String apiKey = Config.get("openai.api.key", "");
        String baseUrl = Config.get("openai.base.url", "https://api.openai.com/v1");
        String useModel = (model != null && !model.isEmpty()) ? model : Config.get("openai.model", "gpt-4o-mini");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", useModel);
        body.put("temperature", 0.8);
        body.put("stream", true);
        List<Map<String, String>> messages = new ArrayList<>();
        Map<String, String> msg = new LinkedHashMap<>();
        msg.put("role", "user");
        msg.put("content", prompt);
        messages.add(msg);
        body.put("messages", messages);

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/chat/completions"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                .timeout(Duration.ofSeconds(120))
                .build();

        // 用 InputStream 方式接收，逐行解析 SSE
        HttpResponse<InputStream> res = HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (res.statusCode() != 200) {
            String errBody = new String(res.body().readAllBytes(), StandardCharsets.UTF_8);
            if (errBody.length() > 300) errBody = errBody.substring(0, 300) + "...";
            throw new RuntimeException("LLM 流式调用失败 HTTP " + res.statusCode() + ": " + errBody);
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(res.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if (data.equals("[DONE]")) break;
                try {
                    JsonNode json = MAPPER.readTree(data);
                    // 流式响应在 choices[0].delta.content
                    String token = json.path("choices").get(0).path("delta").path("content").asText("");
                    if (!token.isEmpty()) onToken.accept(token);
                } catch (Exception parseEx) {
                    // 单行解析失败不影响整体流
                }
            }
        }
    }

    // ==================== 统一接口 ====================

    /** 意图分类，返回 "clear" / "vague" / "emotion" */
    public static String classifyIntent(String input) throws Exception {
        if (isRealMode()) {
            String prompt = Prompts.INTENT_CLASSIFY.replace("{{userInput}}", input);
            String result = callLLM(prompt, Config.get("openai.model", "gpt-4o-mini")).toLowerCase();
            if (result.contains("vague")) return "vague";
            if (result.contains("emotion")) return "emotion";
            return "clear";
        }
        return mockClassify(input);
    }

    /** 风格分析，返回 Map（对应 JSON 结构） */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> analyzeStyle(List<String> messages) throws Exception {
        if (isRealMode()) {
            String prompt = Prompts.STYLE_ANALYSIS.replace("{{userMessages}}", String.join("\n", messages));
            String result = callLLM(prompt, Config.get("openai.style.model", "gpt-4o-mini"));
            try {
                String json = extractJson(result);
                return MAPPER.readValue(json, Map.class);
            } catch (Exception e) {
                System.err.println("[风格分析] JSON 解析失败，回退 Mock: " + e.getMessage());
                return mockAnalyzeStyle(messages);
            }
        }
        return mockAnalyzeStyle(messages);
    }

    /**
     * 从 LLM 返回文本中提取 JSON 对象。
     * 兼容三种情况：纯 JSON / ```json ... ``` 代码块 / 含说明文字的混合文本。
     */
    private static String extractJson(String text) {
        if (text == null) return "{}";
        String s = text.trim();
        // 去掉 markdown 代码块包裹
        if (s.startsWith("```")) {
            int firstNewline = s.indexOf('\n');
            if (firstNewline > 0) s = s.substring(firstNewline + 1);
            int lastFence = s.lastIndexOf("```");
            if (lastFence >= 0) s = s.substring(0, lastFence);
            s = s.trim();
        }
        // 已经是纯 JSON
        if (s.startsWith("{") && s.endsWith("}")) return s;
        // 从混合文本里抠出第一个 {...} 块
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start >= 0 && end > start) return s.substring(start, end + 1);
        return s;
    }

    /** 主对话回复 */
    public static String generateReply(String input, ProfileStore.Profile profile, ProfileStore store) throws Exception {
        if (isRealMode()) {
            String prompt = Prompts.CHAT_WITH_STYLE
                    .replace("{{userProfile}}", store.toPromptString(profile))
                    .replace("{{userInput}}", input);
            return callLLM(prompt, Config.get("openai.model", "gpt-4o-mini"));
        }
        return mockGenerateReply(input, profile);
    }

    /** 反问生成 */
    public static String generateAskBack(String input, ProfileStore.Profile profile, ProfileStore store) throws Exception {
        if (isRealMode()) {
            String prompt = Prompts.ASK_BACK
                    .replace("{{userProfile}}", store.toPromptString(profile))
                    .replace("{{userInput}}", input);
            return callLLM(prompt, Config.get("openai.model", "gpt-4o-mini"));
        }
        return mockGenerateQuestion(input, profile);
    }

    /** 共情回复 */
    public static String generateEmpathy(String input, ProfileStore.Profile profile, ProfileStore store) throws Exception {
        if (isRealMode()) {
            String prompt = Prompts.EMPATHY
                    .replace("{{userProfile}}", store.toPromptString(profile))
                    .replace("{{userInput}}", input);
            return callLLM(prompt, Config.get("openai.model", "gpt-4o-mini"));
        }
        mockThinkDelay();
        return applyStyle(mockGenerateEmpathy(input, profile), profile);
    }

    // ==================== 流式版本（逐 token 回调） ====================

    /** 主对话回复（流式） */
    public static void generateReplyStream(String input, ProfileStore.Profile profile, ProfileStore store, Consumer<String> onToken) throws Exception {
        if (isRealMode()) {
            String prompt = Prompts.CHAT_WITH_STYLE
                    .replace("{{userProfile}}", store.toPromptString(profile))
                    .replace("{{userInput}}", input);
            callLLMStream(prompt, Config.get("openai.model", "gpt-4o-mini"), onToken);
        } else {
            mockStream(mockGenerateReply(input, profile), onToken);
        }
    }

    /** 反问生成（流式） */
    public static void generateAskBackStream(String input, ProfileStore.Profile profile, ProfileStore store, Consumer<String> onToken) throws Exception {
        if (isRealMode()) {
            String prompt = Prompts.ASK_BACK
                    .replace("{{userProfile}}", store.toPromptString(profile))
                    .replace("{{userInput}}", input);
            callLLMStream(prompt, Config.get("openai.model", "gpt-4o-mini"), onToken);
        } else {
            mockStream(mockGenerateQuestion(input, profile), onToken);
        }
    }

    /** 共情回复（流式） */
    public static void generateEmpathyStream(String input, ProfileStore.Profile profile, ProfileStore store, Consumer<String> onToken) throws Exception {
        if (isRealMode()) {
            String prompt = Prompts.EMPATHY
                    .replace("{{userProfile}}", store.toPromptString(profile))
                    .replace("{{userInput}}", input);
            callLLMStream(prompt, Config.get("openai.model", "gpt-4o-mini"), onToken);
        } else {
            mockThinkDelay();
            mockStream(applyStyle(mockGenerateEmpathy(input, profile), profile), onToken);
        }
    }

    /** Mock 模式模拟流式输出：按 1-3 字一小段逐段回调，制造打字机效果 */
    private static void mockStream(String text, Consumer<String> onToken) throws Exception {
        int i = 0;
        while (i < text.length()) {
            int step = 1 + RNG.nextInt(3);
            int end = Math.min(text.length(), i + step);
            onToken.accept(text.substring(i, end));
            i = end;
            Thread.sleep(30 + RNG.nextInt(50));
        }
    }

    // ==================== 演示模式（增强 Mock：更真实的本地规则模拟） ====================

    // ---- 通用回复模板（按场景分类）----
    private static final String[] REPLY_GENERAL = {
            "收到，我大概明白你的意思了。",
            "嗯嗯，这个我懂，继续聊聊？",
            "好的，收到～ 有什么想深入的吗？",
            "嗯嗯，我理解你的出发点，然后呢？",
            "这个角度不错，我觉得可以。",
            "我觉得这个想法挺有意思的，展开说说？",
            "明白，那我们一起理一理思路？",
            "没问题，这个事情我来帮你想想办法。",
            "嗯，我在听，你继续。",
            "懂了，那你希望我帮你做什么呢？"
    };
    private static final String[] REPLY_QUESTION = {
            "这个问题嘛，我觉得可以从两方面来看。",
            "我觉得这个要看具体情况，你说的是哪种场景？",
            "嗯… 我建议先确认需求，再动手比较好。",
            "我的第一感觉是这样，你觉得呢？",
            "这是个好问题，我们一步一步来捋。"
    };
    private static final String[] REPLY_POSITIVE = {
            "太棒啦！恭喜恭喜～",
            "哇，这真的太好了！为你开心！",
            "厉害厉害，果然可以的！",
            "嘿嘿，这结果很不错嘛，继续冲！",
            "完美！这进展相当可以了～"
    };
    private static final String[] REPLY_NEGATIVE = {
            "听起来确实不太顺利，先别急。",
            "哎，这种情况谁遇到都会闹心。",
            "别着急，我们一起看看问题在哪。",
            "辛苦你了，先缓一缓再说？",
            "没事没事，下次就有经验了。"
    };

    // ---- 反问澄清模板 ----
    private static final String[] ASK_BACK = {
            "你说的那个具体是指什么？能举个例子吗？",
            "你想要的方案是 A 还是 B？或者你有其他想法？",
            "你希望我先从哪个角度入手？",
            "我确认一下哈——你的核心诉求是 xxx，对吗？",
            "我有点没 get 到，你是想让我做哪个？",
            "是这样的意思吗？还是说你有别的想法？",
            "方便多说两句吗？我想把上下文搞清楚。",
            "你的目标是什么？我好给你更贴的建议。"
    };

    // ---- 共情模板（分正负情绪）----
    private static final String[] EMPATHY_ANGER = {
            "换我我也炸，这事儿搁谁都气。",
            "懂懂懂，这火气我完全 get 到，先深呼吸。",
            "太离谱了，换谁谁受不了。",
            "我也觉得太过分了，你没毛病！"
    };
    private static final String[] EMPATHY_SAD = {
            "抱抱，听起来真的很难过。",
            "我懂这种感觉，先让自己缓一缓。",
            "别扛着，想聊就聊，不想说就先静静。",
            "辛苦了，这种时候不用逞强的。"
    };
    private static final String[] EMPATHY_HAPPY = {
            "哇！替你开心！是什么好事儿快说！",
            "哈哈哈我也跟着高兴了起来～",
            "太好啦！这真的值得庆祝！",
            "牛啊牛啊，果然你就是最棒的！"
    };
    private static final String[] EMPATHY_GENERAL = {
            "我感受到你现在情绪挺强烈的，先缓缓。",
            "情绪归情绪，事情我们慢慢理。",
            "这种时候想说啥就说啥，我都在。",
            "不急，等你平静点我们再说事儿。"
    };

    // ---- 网络语气翻译词典（正式→网络/口语）----
    // 只替换独立短语或句尾，避免破坏连续动词结构（如「可以从两方面」→不会被改成「能行从两方面」）
    private static final String[][] TONE_NET_SLANG = {
            {"好的，", "好嘞，"}, {"好的。", "好嘞～"},
            {"明白了，", "懂了懂了，"}, {"明白了。", "懂了懂了～"},
            {"我理解，", "我get到了，"},
            {"没问题，", "包在我身上，"}, {"没问题。", "没问题～冲！"},
            {"可以吗？", "能行吗？"}, {"可以的。", "能行～"}, {"可以的，", "没问题，"},
            {"加油！", "冲！"}, {"加油～", "冲冲冲～"},
            {"恭喜！", "芜湖！"}, {"恭喜，", "芜湖，"},
            {"真有趣", "绝绝子"},
            {"真厉害", "yyds"}, {"好厉害", "yyds"},
            {"真难过", "破防了"}, {"真的难过", "彻底破防了"},
            {"真生气", "太上头了"}
    };
    private static final String[] EMOJI_POOL = {"\uD83D\uDE0A", "\uD83D\uDE4C", "\uD83D\uDC4D", "\uD83D\uDCAB", "\u2728", "\uD83D\uDE09", "\uD83E\uDD17"};
    private static final String[] FORMAL_SUFFIXES = {"。感谢理解。", "。如有疑问可随时沟通。", "。以上供参考。", "。希望对你有帮助。"};

    private static final Random RNG = new Random();

    /** 模拟 LLM 思考延迟（150~550ms），配合前端 typing 动效更真实 */
    private static void mockThinkDelay() {
        try {
            Thread.sleep(150 + RNG.nextInt(400));
        } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }

    private static String mockClassify(String input) {
        String[] vagueKeywords = {"那个", "这个", "东西", "搞一下", "就是", "嗯", "一下", "它", "他", "她", "啥", "帮我", "xxx"};
        String[] angryKeywords = {"气死", "烦死", "受不了", "崩溃", "卧槽", "我去", "气", "离谱", "过分", "傻逼", "垃圾"};
        String[] sadKeywords = {"难过", "哭", "伤心", "累", "委屈", "孤独", "绝望", "失败", "不行了", "撑不住"};
        String[] happyKeywords = {"开心", "太好了", "高兴", "棒", "厉害", "成功", "耶", "哈哈", "恭喜", "绝了", "芜湖"};
        boolean angry = false, sad = false, happy = false;
        for (String k : angryKeywords) if (input.contains(k)) { angry = true; break; }
        for (String k : sadKeywords) if (input.contains(k)) { sad = true; break; }
        for (String k : happyKeywords) if (input.contains(k)) { happy = true; break; }
        if (angry || sad || happy) return "emotion";
        int vagueCount = 0;
        for (String k : vagueKeywords) if (input.contains(k)) vagueCount++;
        if (vagueCount >= 2 || input.length() < 5) return "vague";
        return "clear";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mockAnalyzeStyle(List<String> messages) {
        Map<String, Object> result = new LinkedHashMap<>();
        String text = String.join(" ", messages);

        List<String> catchphrases = new ArrayList<>();
        String[] candidates = {
                "然后", "就是说", "其实", "反正", "就是", "那种", "这个", "那个",
                "怎么说呢", "真的", "对吧", "对吧对吧", "哦对了", "总之", "所以说",
                "嘛", "啦", "诶", "嗯", "呃", "那个啥", "我的天"
        };
        for (String c : candidates) {
            int count = countOccurrences(text, c);
            if (count >= 2) catchphrases.add(c);
        }
        result.put("catchphrases", catchphrases.subList(0, Math.min(5, catchphrases.size())));

        String sentenceStyle = "中等长度，陈述句为主";
        int qCount = countOccurrences(text, "？") + countOccurrences(text, "?");
        int eCount = countOccurrences(text, "！") + countOccurrences(text, "!");
        if (qCount >= 2 && eCount >= 2) sentenceStyle = "爱用反问+感叹，情绪饱满";
        else if (qCount >= 1) sentenceStyle = "爱用反问句";
        else if (eCount >= 2) sentenceStyle = "多用感叹句，情绪外放";
        if (text.contains("…") || text.contains("...")) sentenceStyle += "，常用省略号留白";
        result.put("sentenceStyle", sentenceStyle);

        String tone = "随意、口语化";
        boolean formal = text.contains("您") || text.contains("请") || text.contains("谢谢") || text.contains("感谢");
        boolean net = text.contains("卧槽") || text.contains("我去") || text.contains("绝绝子")
                || text.contains("yyds") || text.contains("破防") || text.contains("上头")
                || text.contains("芜湖") || text.contains("冲") || text.contains("拿捏");
        if (formal && !net) tone = "正式、礼貌";
        else if (net) tone = "网络口语化、表达外放";
        else if (text.contains("～")) tone = "温柔可爱、语气柔和";
        else if (text.length() > 150) tone = "细致认真、娓娓道来";
        result.put("tone", tone);

        String vocab = "口语";
        if (formal) vocab = "书面+礼貌用语";
        if (net) vocab = vocab + "+网络流行词";
        result.put("vocabPreference", vocab);

        boolean hasEmoji = text.matches(".*[\uD83C-\uDBFF\uDC00-\uDFFF\u2600-\u27BF].*");
        result.put("emojiUsage", hasEmoji ? "爱用 emoji（表情点缀情绪）" : "none");

        int avgLen = 0;
        for (String m : messages) avgLen += m.length();
        avgLen = avgLen / Math.max(1, messages.size());
        result.put("avgLength", avgLen > 50 ? "long（详细表达）" : avgLen > 20 ? "medium（中等）" : "short（简洁干脆）");

        result.put("samples", new ArrayList<>(messages.subList(0, Math.min(3, messages.size()))));
        return result;
    }

    private static int countOccurrences(String text, String sub) {
        int count = 0, idx = 0;
        while ((idx = text.indexOf(sub, idx)) != -1) {
            count++;
            idx += sub.length();
        }
        return count;
    }

    /** 根据输入情绪/问题倾向选合适的模板 */
    private static String pickReplyTemplate(String input) {
        boolean isQuestion = input.endsWith("？") || input.endsWith("?")
                || input.contains("吗") || input.contains("怎么") || input.contains("什么");
        boolean positive = input.contains("开心") || input.contains("棒") || input.contains("哈哈")
                || input.contains("成功") || input.contains("恭喜") || input.contains("耶");
        boolean negative = input.contains("累") || input.contains("倒霉") || input.contains("差")
                || input.contains("错了") || input.contains("糟") || input.contains("失败");
        if (isQuestion) return pick(REPLY_QUESTION);
        if (positive) return pick(REPLY_POSITIVE);
        if (negative) return pick(REPLY_NEGATIVE);
        return pick(REPLY_GENERAL);
    }

    private static String mockGenerateReply(String input, ProfileStore.Profile profile) {
        mockThinkDelay();
        String reply = pickReplyTemplate(input);
        return applyStyle(reply, profile);
    }

    private static String mockGenerateQuestion(String input, ProfileStore.Profile profile) {
        mockThinkDelay();
        String q = pick(ASK_BACK);
        // 如果输入里提到了"那个""这个""东西"，替换成具体猜测试探
        if (input.contains("那个") || input.contains("这个")) {
            if (RNG.nextDouble() > 0.5) {
                q = "你说的「" + (input.length() > 6 ? input.substring(0, 6) + "…" : input)
                        + "」是具体指哪块？能举个场景吗？";
            }
        }
        return applyStyle(q, profile);
    }

    private static String mockGenerateEmpathy(String input, ProfileStore.Profile profile) {
        boolean angry = containsAny(input, "气死", "烦死", "受不了", "崩溃", "卧槽", "我去", "离谱", "过分", "气");
        boolean sad = containsAny(input, "难过", "哭", "伤心", "累", "委屈", "孤独", "绝望", "失败", "撑不住");
        boolean happy = containsAny(input, "开心", "太好了", "高兴", "棒", "厉害", "成功", "耶", "哈哈", "恭喜", "绝了");
        String tpl;
        if (angry) tpl = pick(EMPATHY_ANGER);
        else if (sad) tpl = pick(EMPATHY_SAD);
        else if (happy) tpl = pick(EMPATHY_HAPPY);
        else tpl = pick(EMPATHY_GENERAL);
        return tpl;
    }

    /** 把画像特征（口头禅/语气/用词/表情/句长）作用到回复上，越学越像用户 */
    private static String applyStyle(String text, ProfileStore.Profile profile) {
        String s = text;

        // 1. 口头禅注入（40~70% 概率）—— 开头或中间自然插入
        if (!profile.catchphrases.isEmpty()) {
            String cp = profile.catchphrases.get(RNG.nextInt(profile.catchphrases.size()));
            double p = 0.4 + 0.1 * Math.min(3, profile.catchphrases.size());
            if (RNG.nextDouble() < p) {
                if (RNG.nextDouble() < 0.7) s = cp + "，" + s;
                else {
                    int comma = s.indexOf("，");
                    if (comma > 0 && comma < s.length() - 2) s = s.substring(0, comma + 1) + cp + "，" + s.substring(comma + 1);
                }
            }
        }

        // 2. 语气：正式/网络/可爱
        if (profile.tone.contains("网络") || profile.tone.contains("外放")) {
            for (String[] pair : TONE_NET_SLANG) {
                if (RNG.nextDouble() < 0.7) s = s.replace(pair[0], pair[1]);
            }
        } else if (profile.tone.contains("正式") || profile.tone.contains("礼貌")) {
            if (!s.endsWith("。") && RNG.nextDouble() < 0.6) s = s + pick(FORMAL_SUFFIXES);
        } else if (profile.tone.contains("温柔") || profile.tone.contains("可爱")) {
            s = s.replace("。", "～ ").replaceAll("[！!]$", "～");
            if (RNG.nextDouble() < 0.4) s = s + "呀";
        }

        // 3. 用词：句长控制
        if (profile.avgLength.startsWith("short")) {
            int comma = s.indexOf("，");
            if (comma > 4 && comma < s.length() - 4 && RNG.nextDouble() < 0.5) s = s.substring(0, comma) + "。";
        } else if (profile.avgLength.startsWith("long")) {
            if (RNG.nextDouble() < 0.5) s = s + " 我再想想还有没有别的思路。";
        }

        // 4. emoji
        if (!profile.emojiUsage.equals("none")) {
            if (RNG.nextDouble() < 0.65) s += " " + EMOJI_POOL[RNG.nextInt(EMOJI_POOL.length)];
        } else if (profile.tone.contains("正式")) {
            // 正式语气不加 emoji
        } else if (RNG.nextDouble() < 0.15) {
            s += " " + EMOJI_POOL[RNG.nextInt(3)]; // 没画像时也偶尔加点，更活泼
        }

        // 5. 句式：反问 就把末尾改成问号/反问一下；感叹 就加"真的！"
        if (profile.sentenceStyle.contains("反问") && !s.endsWith("？")) {
            if (RNG.nextDouble() < 0.35) {
                s = s.replaceAll("[。！]$", "") + "，你觉得呢？";
            }
        }
        if (profile.sentenceStyle.contains("感叹")) {
            if (RNG.nextDouble() < 0.4 && s.endsWith("。")) s = s.substring(0, s.length() - 1) + "！";
        }

        return s;
    }

    private static <T> T pick(T[] arr) { return arr[RNG.nextInt(arr.length)]; }

    private static boolean containsAny(String src, String... keys) {
        for (String k : keys) if (src.contains(k)) return true;
        return false;
    }
}
