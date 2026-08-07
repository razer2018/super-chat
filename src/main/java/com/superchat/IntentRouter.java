package com.superchat;

/**
 * 意图路由器：基于 IntentRecognizer 的识别结果，决定走哪条回复分支。
 *
 * 返回处理策略：
 *   "rag"     - 走 RAG 文档检索回答（doc_qa）
 *   "empathy" - 先共情再回复（emotion）
 *   "askback" - 反问澄清（vague）
 *   "reply"   - 普通对话回复（chat / qa / code / translate / calc 等）
 *
 * 替代旧的 Router.route()，但保留 Router 兼容旧调用。
 */
public class IntentRouter {

    /** 处理策略常量 */
    public static final String STRATEGY_RAG     = "rag";
    public static final String STRATEGY_EMPATHY = "empathy";
    public static final String STRATEGY_ASKBACK = "askback";
    public static final String STRATEGY_REPLY   = "reply";
    public static final String STRATEGY_AGENT   = "agent";

    /**
     * 根据识别结果决定处理策略。
     * @param result 意图识别结果
     * @param ragOn 用户是否开启了文档问答开关
     * @return 处理策略字符串
     */
    public static String route(IntentRecognizer.Result result, boolean ragOn) {
        switch (result.intent) {
            case DOC_QA:
                // 文档问答：只有用户开了 RAG 才走检索，否则降级为 Agent（可能需要其他工具）
                return ragOn ? STRATEGY_RAG : STRATEGY_AGENT;
            case EMOTION:
                return STRATEGY_EMPATHY;
            case VAGUE:
                return STRATEGY_ASKBACK;
            case QA:
            case CODE:
            case TRANSLATE:
            case CALC:
                // 需要工具的复杂意图走 Agent（多步推理 + 工具调用）
                return STRATEGY_AGENT;
            default:
                // CHAT 等简单意图走普通回复
                return STRATEGY_REPLY;
        }
    }
}
