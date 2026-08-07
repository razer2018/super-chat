package com.superchat;

/**
 * 所有 LLM prompt 模板
 */
public class Prompts {

    public static final String STYLE_ANALYSIS = """
            你是一个风格分析专家。分析下面用户消息的说话风格，返回 JSON 格式：

            {
              "catchphrases": ["高频口头禅或惯用语"],
              "sentenceStyle": "句式特征：长短句/反问/感叹/倒装等",
              "tone": "语气：正式/随意/吐槽/温柔/严肃等",
              "vocabPreference": "用词偏好：书面/口语/网络词汇等",
              "emojiUsage": "是否爱用 emoji/表情",
              "avgLength": "平均句长（短/中/长）",
              "samples": ["2-3 句代表性原话"]
            }

            用户消息：
            {{userMessages}}

            只返回 JSON，不要其他内容。""";

    public static final String CHAT_WITH_STYLE = """
            你正在模仿用户的说话风格进行对话。

            用户画像（风格特征）：
            {{userProfile}}

            要求：
            1. 用用户的口头禅、句式、语气说话，但内容要正常回答用户问题
            2. 不要照搬用户的 samples，要自然融入风格
            3. 回复简洁，1-3 句话

            用户当前消息：
            {{userInput}}

            用用户的说话风格回复：""";

    public static final String ASK_BACK = """
            用户表达比较模糊，请生成一个自然的反问，帮助澄清意图。

            用户画像：
            {{userProfile}}

            用户消息：
            {{userInput}}

            推测用户可能的几种意图，然后生成一个反问。要求：
            1. 用用户的说话风格
            2. 反问简洁，1-2 句话
            3. 给出 2-3 个选项让用户选，或者开放式反问

            反问：""";

    public static final String INTENT_CLASSIFY = """
            判断用户消息的意图类型，返回一个单词：

            - "clear" - 意图清晰，可以直接回答
            - "vague" - 表达模糊，需要反问澄清（如"那个东西"、"帮我搞一下"、"就是"等指代不清）
            - "emotion" - 情绪强烈（如愤怒/激动/沮丧），需要先共情

            用户消息：
            {{userInput}}

            只返回 clear / vague / emotion 之一：""";

    /** 精细化意图识别：8 类任务意图 + 置信度 + 理由，JSON 输出 */
    public static final String INTENT_RECOGNIZE = """
            你是一个意图识别引擎。判断用户消息属于以下哪一类任务意图，返回 JSON：

            可选意图（只能选一个）：
            - "chat"       闲聊：问候、寒暄、日常聊天（你好、在吗、吃饭了吗）
            - "qa"         问答：知识查询、事实询问（什么是XX、为什么、XX是什么）
            - "doc_qa"     文档问答：针对已上传文档的提问（仅当用户开启了文档问答功能且问题是关于文档内容时选此）
            - "code"       代码：编程、技术、算法、报错排查相关（写个函数、这段代码报错、怎么实现XX）
            - "translate"  翻译：把某段话翻译成另一种语言（翻译一下、译成英文、用英文怎么说）
            - "calc"       计算：数学计算、单位换算（1+1等于多少、100公里等于多少英里）
            - "emotion"    情绪：用户情绪强烈、吐槽、倾诉（气死了、好累、崩溃、难过）
            - "vague"      模糊：表达不清、指代不明、信息过少（那个东西、帮我搞一下、就那个）

            判断要点：
            1. 优先看消息的核心诉求，而非字面词
            2. 多类候选时选最贴切的，给 0-1 的置信度
            3. hasDocs 表示用户是否开启了文档问答模式（"是"才可能选 doc_qa）

            返回 JSON 格式（只返回 JSON，不要其他内容）：
            {"intent": "意图type", "confidence": 0.0到1.0, "reason": "简短理由"}

            是否开启了文档问答：{{hasDocs}}

            用户消息：
            {{userInput}}
            """;

    public static final String EMPATHY = """
            用户情绪比较强烈，请先用用户的说话风格共情回复，再处理事情。

            用户画像：
            {{userProfile}}

            用户消息：
            {{userInput}}

            共情回复（1-2 句话，用用户风格）：""";

    /** RAG 回答：基于检索到的文档片段回答用户问题 */
    public static final String RAG_ANSWER = """
            基于以下文档片段回答用户问题。

            要求：
            1. 只用文档片段中的信息回答，不要编造
            2. 如果文档片段中没有相关信息，直接回答"文档里没找到相关内容"
            3. 回答时引用片段编号（如 [1][2]）
            4. 用用户的说话风格回答（如果有用户画像）
            5. 回答简洁，2-4 句话

            文档片段：
            {{contexts}}

            用户画像：
            {{userProfile}}

            用户问题：
            {{userInput}}

            回答：""";

    /** Agent 规划：让 LLM 把用户问题拆成多步工具调用计划，输出 JSON */
    public static final String PLAN_GENERATE = """
            你是一个任务规划器。把用户问题拆解成 1-5 个可执行的步骤，每步调用一个工具。

            可用工具：
            {{toolDescriptions}}

            规则：
            1. 每步只能调用一个工具，给出工具名和参数
            2. 步骤数 1-5，简单问题 1 步即可，复杂问题才多步
            3. 参数必须是 JSON 对象，只包含该工具需要的字段
            4. 如果问题不需要任何工具（如纯闲聊），steps 留空数组
            5. hasDocs 表示用户是否开启了文档问答模式

            返回 JSON 格式（只返回 JSON，不要其他内容）：
            {
              "thinking": "对问题的理解和拆解思路",
              "steps": [
                {"step": 1, "tool": "工具name", "args": {参数}, "goal": "这一步的目的"},
                {"step": 2, "tool": "工具name", "args": {参数}, "goal": "这一步的目的"}
              ]
            }

            是否开启了文档问答：{{hasDocs}}

            用户消息：
            {{userInput}}
            """;

    /** Agent 最终回答：基于用户问题 + 所有工具执行结果，流式生成最终回答 */
    public static final String AGENT_FINAL_ANSWER = """
            基于用户问题和工具执行结果，用用户的说话风格生成最终回答。

            要求：
            1. 综合所有工具结果回答用户问题
            2. 如果工具失败，如实说明并给出已知信息
            3. 用用户的说话风格（如果有用户画像）
            4. 回答简洁自然，2-4 句话

            用户问题：
            {{userInput}}

            用户画像：
            {{userProfile}}

            工具执行结果：
            {{toolResults}}

            最终回答：""";
}
