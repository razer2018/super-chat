package com.superchat;

import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;

/**
 * SuperChat 主入口。
 *
 * 用法：
 *   mvn exec:java                    → CLI 模式（交互式命令行）
 *   mvn exec:java -Dexec.args="--web"            → Web 模式（默认端口 8080）
 *   mvn exec:java -Dexec.args="--web --port=9090" → Web 模式，自定义端口
 *   mvn exec:java -Dexec.args="--reset"          → 重置画像并退出
 */
public class App {
    private static final ProfileStore store = new ProfileStore();
    private static final List<String> recentMessages = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        boolean webMode = false;
        int port = 8080;

        for (String arg : args) {
            if (arg.equals("--reset")) {
                store.reset();
                return;
            }
            if (arg.equals("--web")) {
                webMode = true;
                continue;
            }
            if (arg.startsWith("--port=")) {
                try {
                    port = Integer.parseInt(arg.substring("--port=".length()));
                } catch (NumberFormatException ignored) {
                    System.err.println("  [警告] 无效端口参数: " + arg + "，使用默认 8080");
                }
            }
        }

        if (webMode) {
            WebServer webServer = new WebServer(port, store);
            webServer.start();
            Runtime.getRuntime().addShutdownHook(new Thread(webServer::stop));
            Thread.currentThread().join();
            return;
        }

        System.out.println("==================================================");
        System.out.println("  SuperChat 智能对话 Demo (Java 版)");
        System.out.println("  特色：模仿你的说话习惯 + 主动反问澄清");
        System.out.println("==================================================");
        System.out.println("  当前模式: " + (LlmClient.isRealMode() ? "🔴 真实 LLM" : "🟢 Mock 模式（规则模拟）"));
        System.out.println("  画像文件: ~/.super-chat/profile.json");
        System.out.println();
        System.out.println("  指令：");
        System.out.println("    /profile  查看当前用户画像");
        System.out.println("    /reset    重置画像");
        System.out.println("    /exit     退出");
        System.out.println("==================================================");
        System.out.println();

        ProfileStore.Profile profile = store.load();
        if (profile.messageCount > 0) {
            System.out.println("  (已学习你的风格，共 " + profile.messageCount + " 轮对话)");
            if (!profile.catchphrases.isEmpty()) {
                System.out.println("  检测到的口头禅: " + String.join(", ", profile.catchphrases));
            }
            System.out.println();
        } else {
            System.out.println("  (还没有风格数据，多聊几句我会开始模仿你)");
            System.out.println();
        }

        Scanner scanner = new Scanner(System.in);
        while (true) {
            System.out.print("你 > ");
            if (!scanner.hasNextLine()) break;
            String text = scanner.nextLine().trim();
            if (text.isEmpty()) continue;

            // 处理指令
            if (text.equals("/exit")) {
                System.out.println("再见！");
                break;
            }
            if (text.equals("/reset")) {
                store.reset();
                continue;
            }
            if (text.equals("/profile")) {
                ProfileStore.Profile p = store.load();
                System.out.println("\n--- 当前用户画像 ---");
                System.out.println(store.toPromptString(p));
                System.out.println("--------------------\n");
                continue;
            }

            recentMessages.add(text);

            try {
                // 1. 路由：判断意图
                String route = Router.route(text);
                ProfileStore.Profile current = store.load();

                // 2. 根据路由生成回复
                String reply;
                String tag;
                switch (route) {
                    case "askback" -> {
                        reply = LlmClient.generateAskBack(text, current, store);
                        tag = "反问";
                    }
                    case "empathy" -> {
                        reply = LlmClient.generateEmpathy(text, current, store);
                        tag = "共情";
                    }
                    default -> {
                        reply = LlmClient.generateReply(text, current, store);
                        tag = "";
                    }
                }

                if (tag.isEmpty()) {
                    System.out.println("\nAI > " + reply + "\n");
                } else {
                    System.out.println("\nAI (" + tag + ") > " + reply + "\n");
                }

                // 3. 风格分析：每 3 条消息分析一次
                int count = recentMessages.size();
                if (count >= 3 && count % 3 == 0) {
                    final List<String> toAnalyze = new ArrayList<>(recentMessages.subList(Math.max(0, count - 5), count));
                    try {
                        var analysis = LlmClient.analyzeStyle(toAnalyze);
                        store.merge(analysis);
                        int cpCount = 0;
                        Object cp = analysis.get("catchphrases");
                        if (cp instanceof List<?> list) cpCount = list.size();
                        System.out.println("  (已更新风格画像：" + cpCount + " 个口头禅)\n");
                    } catch (Exception e) {
                        System.err.println("  [风格分析失败] " + e.getMessage());
                    }
                }
            } catch (Exception e) {
                System.out.println("\n  [错误] " + e.getMessage() + "\n");
            }
        }
        scanner.close();
    }
}
