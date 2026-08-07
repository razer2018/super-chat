package com.superchat;

/**
 * 意图路由器：决定走哪条分支
 * 返回 "reply" / "askback" / "empathy"
 */
public class Router {
    public static String route(String input) throws Exception {
        String intent = LlmClient.classifyIntent(input);
        return switch (intent) {
            case "vague" -> "askback";
            case "emotion" -> "empathy";
            default -> "reply";
        };
    }
}
