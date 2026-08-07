package com.superchat.tool;

import com.superchat.EmbeddingClient;
import com.superchat.RagStore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RAG 文档检索工具：把用户问题向量化 → 在已上传文档里检索 top-K 相关片段。
 * 复用现有 EmbeddingClient + RagStore，不重写检索逻辑。
 *
 * 参数：{query: "用户问题"}
 * 返回：[{doc, score, text}, ...]
 */
public class RagTool implements Tool {

    private static final int TOP_K = 3;
    private static final double MIN_SCORE = 0.3;

    private final RagStore ragStore;

    public RagTool(RagStore ragStore) {
        this.ragStore = ragStore;
    }

    @Override
    public String name() { return "rag"; }

    @Override
    public String description() {
        return "在用户已上传的文档中检索与问题相关的片段。参数: {query: 问题文本}。"
                + "当用户问及文档内容、或需要从文档中查找信息时使用。返回 top-K 命中片段（含文档名、相似度、文本）。";
    }

    @Override
    public Object execute(Map<String, Object> args) throws Exception {
        String query = (String) args.get("query");
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("参数 query 不能为空");
        }
        if (ragStore.totalChunks() == 0) {
            return Map.of("ok", false, "error", "暂无已上传文档", "hits", List.of());
        }

        // 1. 问题向量化
        float[] qVec = EmbeddingClient.embed(query);

        // 2. 检索 top-K
        List<RagStore.Hit> hits = ragStore.search(qVec, TOP_K);

        // 3. 过滤低分 + 转成可序列化结构
        List<Map<String, Object>> result = new ArrayList<>();
        for (RagStore.Hit h : hits) {
            if (h.score < MIN_SCORE) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("doc", h.docName);
            m.put("score", Math.round(h.score * 1000) / 1000.0);
            // 文本截断到 300 字，避免 prompt 过长
            String text = h.chunk.text;
            m.put("text", text.length() > 300 ? text.substring(0, 300) + "..." : text);
            result.add(m);
        }

        Map<String, Object> ret = new LinkedHashMap<>();
        ret.put("ok", true);
        ret.put("query", query);
        ret.put("hits", result);
        ret.put("total", result.size());
        return ret;
    }
}
