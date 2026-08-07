package com.superchat;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * RAG 检索增强生成：把用户问题向量化 → 检索 top-K 文档块 → 拼进 prompt → 调 LLM 回答。
 */
public class RagService {

    private final RagStore ragStore;
    private final ProfileStore profileStore;
    /** top-K 检索，默认取最相关的 3 块 */
    private static final int TOP_K = 3;
    /** 相似度阈值：低于此分数不采纳（避免拉无关片段） */
    private static final double MIN_SCORE = 0.3;

    public RagService(RagStore ragStore, ProfileStore profileStore) {
        this.ragStore = ragStore;
        this.profileStore = profileStore;
    }

    /**
     * RAG 回答：检索 + 生成。
     * 返回 {reply, hits, hasDoc} 给前端展示来源。
     */
    public Result answer(String question) throws Exception {
        // 1. 无文档时直接走普通回答
        if (ragStore.totalChunks() == 0) {
            return new Result("（暂无文档，先上传文档再问）", new ArrayList<>(), false);
        }

        // 2. 问题向量化
        float[] qVec = EmbeddingClient.embed(question);

        // 3. 检索 top-K
        List<RagStore.Hit> hits = ragStore.search(qVec, TOP_K);
        // 过滤低分命中
        List<RagStore.Hit> valid = new ArrayList<>();
        for (RagStore.Hit h : hits) {
            if (h.score >= MIN_SCORE) valid.add(h);
        }
        if (valid.isEmpty()) {
            return new Result("文档里没找到相关内容。", hits, true);
        }

        // 4. 拼 contexts
        StringBuilder ctx = new StringBuilder();
        for (int i = 0; i < valid.size(); i++) {
            RagStore.Hit h = valid.get(i);
            ctx.append("[").append(i + 1).append("] 来源：").append(h.docName).append("\n");
            ctx.append(h.chunk.text).append("\n\n");
        }

        // 5. 拼 RAG prompt（含用户画像，让回答也带用户风格）
        ProfileStore.Profile p = profileStore.load();
        String userProfile = profileStore.toPromptString(p);
        String prompt = Prompts.RAG_ANSWER
                .replace("{{contexts}}", ctx.toString())
                .replace("{{userProfile}}", userProfile)
                .replace("{{userInput}}", question);

        // 6. 调 LLM
        String reply = LlmClient.callLLM(prompt, Config.get("openai.model", "glm-4-flash"));

        // 7. 把命中片段也返回，前端展示来源
        List<RagStore.Hit> allHits = new ArrayList<>(valid);
        return new Result(reply, allHits, true);
    }

    /**
     * RAG 流式回答：先检索（非流式，拿到 hits），再把 prompt 流式送给 LLM，
     * 每个 token 通过 onToken 回调推送。
     * 返回检索结果（hits），供调用方在流开始前/后发送来源信息。
     */
    public Result answerStream(String question, Consumer<String> onToken) throws Exception {
        if (ragStore.totalChunks() == 0) {
            onToken.accept("（暂无文档，先上传文档再问）");
            return new Result("", new ArrayList<>(), false);
        }

        float[] qVec = EmbeddingClient.embed(question);
        List<RagStore.Hit> hits = ragStore.search(qVec, TOP_K);
        List<RagStore.Hit> valid = new ArrayList<>();
        for (RagStore.Hit h : hits) {
            if (h.score >= MIN_SCORE) valid.add(h);
        }
        if (valid.isEmpty()) {
            onToken.accept("文档里没找到相关内容。");
            return new Result("", hits, true);
        }

        StringBuilder ctx = new StringBuilder();
        for (int i = 0; i < valid.size(); i++) {
            RagStore.Hit h = valid.get(i);
            ctx.append("[").append(i + 1).append("] 来源：").append(h.docName).append("\n");
            ctx.append(h.chunk.text).append("\n\n");
        }

        ProfileStore.Profile p = profileStore.load();
        String userProfile = profileStore.toPromptString(p);
        String prompt = Prompts.RAG_ANSWER
                .replace("{{contexts}}", ctx.toString())
                .replace("{{userProfile}}", userProfile)
                .replace("{{userInput}}", question);

        // 流式生成
        LlmClient.callLLMStream(prompt, Config.get("openai.model", "glm-4-flash"), onToken);

        return new Result("", new ArrayList<>(valid), true);
    }

    /** RAG 回答结果 */
    public static class Result {
        public String reply;
        public List<RagStore.Hit> hits;
        public boolean hasDoc;
        public Result(String reply, List<RagStore.Hit> hits, boolean hasDoc) {
            this.reply = reply; this.hits = hits; this.hasDoc = hasDoc;
        }
    }
}
