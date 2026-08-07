package com.superchat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 调用智谱 embedding-2 API（OpenAI 兼容格式），把文本转成向量。
 *
 * embedding-2 模型：免费，每天 1000 次额度，向量维度 2048。
 * 端点：{base.url}/embeddings
 */
public class EmbeddingClient {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();

    /**
     * 把一段文本转成向量（float 数组）。
     * 智谱 embedding-2 单次输入上限约 512 token，超长文本应先分块再调用。
     */
    public static float[] embed(String text) throws Exception {
        if (text == null || text.isBlank()) {
            return new float[0];
        }
        String apiKey = Config.get("openai.api.key", "");
        String baseUrl = Config.get("openai.base.url", "https://open.bigmodel.cn/api/paas/v4");
        String model = Config.get("openai.embedding.model", "embedding-2");

        Map<String, Object> body = Map.of(
                "model", model,
                "input", text
        );

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/embeddings"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                .timeout(Duration.ofSeconds(60))
                .build();

        HttpResponse<String> res = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) {
            String err = res.body();
            if (err != null && err.length() > 300) err = err.substring(0, 300) + "...";
            throw new RuntimeException("Embedding 调用失败 HTTP " + res.statusCode() + ": " + err);
        }

        JsonNode json = MAPPER.readTree(res.body());
        JsonNode arr = json.path("data").get(0).path("embedding");
        float[] vec = new float[arr.size()];
        for (int i = 0; i < arr.size(); i++) {
            vec[i] = (float) arr.get(i).asDouble();
        }
        return vec;
    }

    /**
     * 批量 embedding：对一组文本分别调用（智谱单次 input 限长，逐条最稳）。
     * 失败的块会跳过并打印警告，不中断整体流程。
     */
    public static List<float[]> embedBatch(List<String> texts) throws Exception {
        List<float[]> result = new ArrayList<>(texts.size());
        for (int i = 0; i < texts.size(); i++) {
            try {
                result.add(embed(texts.get(i)));
            } catch (Exception e) {
                System.err.println("[RAG] 第 " + (i + 1) + " 块 embedding 失败，跳过: " + e.getMessage());
                result.add(new float[0]);
            }
        }
        return result;
    }

    /** 余弦相似度（两个向量越相似越接近 1） */
    public static double cosine(float[] a, float[] b) {
        if (a.length == 0 || b.length == 0 || a.length != b.length) return 0.0;
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        if (na == 0 || nb == 0) return 0.0;
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }
}
