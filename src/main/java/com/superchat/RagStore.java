package com.superchat;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * RAG 文档与向量索引存储。
 *
 * 存储布局（~/.super-chat/）：
 *   docs/                     ← 上传的原始文件
 *     {docId}.txt
 *   index.json                ← 所有文档的分块 + 向量索引（持久化）
 *
 * 内存结构：
 *   docId → DocMeta{ id, name, size, chunkCount, uploadedAt }
 *   docId → List<Chunk{ id, docId, text, vector }>
 */
public class RagStore {

    private static final Path ROOT = Config.getDataDir();
    private static final Path DOCS_DIR = ROOT.resolve("docs");
    private static final File INDEX_FILE = ROOT.resolve("rag-index.json").toFile();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 文档元数据 */
    public static class DocMeta {
        public String id;
        public String name;
        public long size;
        public int chunkCount;
        public String uploadedAt;

        public DocMeta() {}
        public DocMeta(String id, String name, long size, int chunkCount, String uploadedAt) {
            this.id = id; this.name = name; this.size = size;
            this.chunkCount = chunkCount; this.uploadedAt = uploadedAt;
        }
    }

    /** 文本块 + 向量 */
    public static class Chunk {
        public String id;
        public String docId;
        public String text;
        public float[] vector;

        public Chunk() {}
        public Chunk(String id, String docId, String text, float[] vector) {
            this.id = id; this.docId = docId; this.text = text; this.vector = vector;
        }
    }

    /** 检索结果 */
    public static class Hit {
        public Chunk chunk;
        public double score;
        public String docName;
        public Hit(Chunk c, double s, String name) { chunk = c; score = s; docName = name; }
    }

    /** 持久化的索引结构 */
    public static class IndexFile {
        public List<DocMeta> docs = new ArrayList<>();
        public List<Chunk> chunks = new ArrayList<>();
    }

    private final Map<String, DocMeta> docs = new ConcurrentHashMap<>();
    private final Map<String, List<Chunk>> chunksByDoc = new ConcurrentHashMap<>();

    public RagStore() {
        DOCS_DIR.toFile().mkdirs();
        loadIndex();
    }

    // ==================== 上传 ====================
    /**
     * 接收上传的文档：解析 → 分块 → 调 embedding API 向量化 → 入库。
     * 返回文档元数据。失败时抛异常（由调用方处理）。
     */
    public synchronized DocMeta addDocument(String fileName, byte[] content) throws Exception {
        // 确保目录存在（防御：构造函数的 mkdirs 偶发在 Windows 启动期失效）
        DOCS_DIR.toFile().mkdirs();

        // 1. 解析文本
        String text = DocumentParser.parse(fileName, new java.io.ByteArrayInputStream(content));
        if (text == null || text.isBlank()) {
            throw new RuntimeException("文档内容为空或解析失败");
        }

        // 2. 分块
        List<String> chunkTexts = DocumentParser.chunk(text);
        if (chunkTexts.isEmpty()) {
            throw new RuntimeException("文档分块结果为空");
        }

        // 3. 向量化（调 embedding API）
        System.out.println("[RAG] 开始向量化 " + chunkTexts.size() + " 个块...");
        List<float[]> vectors = EmbeddingClient.embedBatch(chunkTexts);
        System.out.println("[RAG] 向量化完成");

        // 4. 生成 docId，存原始文件（可选，失败不阻断——索引数据才是核心）
        String docId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String ext = fileName.contains(".") ? fileName.substring(fileName.lastIndexOf('.')) : "";
        Path savedFile = DOCS_DIR.resolve(docId + ext);
        try {
            Files.write(savedFile, content);
        } catch (Exception e) {
            // Windows 上可能被杀毒软件/Defender 拦截，原始文件保存失败不影响 RAG 功能
            System.err.println("[RAG] 保存原始文件失败（不影响索引）: " + e.getMessage());
        }

        DocMeta meta = new DocMeta(docId, fileName, content.length, chunkTexts.size(), new Date().toString());
        docs.put(docId, meta);

        List<Chunk> chunks = new ArrayList<>();
        for (int i = 0; i < chunkTexts.size(); i++) {
            Chunk c = new Chunk(docId + "_" + i, docId, chunkTexts.get(i), vectors.get(i));
            chunks.add(c);
        }
        chunksByDoc.put(docId, chunks);

        saveIndex();
        System.out.println("[RAG] 文档已入库: " + fileName + " (" + chunkTexts.size() + " 块)");
        return meta;
    }

    // ==================== 检索 ====================
    /**
     * 用问题向量在所有文档块里找 top-K 最相关的。
     * 返回按相似度降序排列的命中列表。
     */
    public List<Hit> search(float[] queryVec, int topK) {
        List<Hit> hits = new ArrayList<>();
        if (queryVec == null || queryVec.length == 0) return hits;

        for (Map.Entry<String, List<Chunk>> e : chunksByDoc.entrySet()) {
            String docId = e.getKey();
            String docName = docs.containsKey(docId) ? docs.get(docId).name : docId;
            for (Chunk c : e.getValue()) {
                double score = EmbeddingClient.cosine(queryVec, c.vector);
                hits.add(new Hit(c, score, docName));
            }
        }
        hits.sort((a, b) -> Double.compare(b.score, a.score));
        return hits.subList(0, Math.min(topK, hits.size()));
    }

    // ==================== 列表/删除 ====================
    public List<DocMeta> listDocuments() {
        List<DocMeta> list = new ArrayList<>(docs.values());
        list.sort((a, b) -> {
            if (b.uploadedAt == null) return 1;
            if (a.uploadedAt == null) return -1;
            return b.uploadedAt.compareTo(a.uploadedAt);
        });
        return list;
    }

    public synchronized boolean deleteDocument(String docId) {
        if (!docs.containsKey(docId)) return false;
        docs.remove(docId);
        chunksByDoc.remove(docId);
        // 删除原始文件
        for (File f : DOCS_DIR.toFile().listFiles((d, n) -> n.startsWith(docId))) {
            f.delete();
        }
        saveIndex();
        System.out.println("[RAG] 文档已删除: " + docId);
        return true;
    }

    public int totalChunks() {
        return chunksByDoc.values().stream().mapToInt(List::size).sum();
    }

    // ==================== 持久化 ====================
    private void loadIndex() {
        if (!INDEX_FILE.exists()) return;
        try {
            IndexFile idx = MAPPER.readValue(INDEX_FILE, IndexFile.class);
            for (DocMeta m : idx.docs) {
                docs.put(m.id, m);
            }
            for (Chunk c : idx.chunks) {
                chunksByDoc.computeIfAbsent(c.docId, k -> new ArrayList<>()).add(c);
            }
            System.out.println("[RAG] 已加载索引: " + docs.size() + " 个文档, " + totalChunks() + " 个块");
        } catch (Exception e) {
            System.err.println("[RAG] 加载索引失败（将重建）: " + e.getMessage());
        }
    }

    private void saveIndex() {
        try {
            IndexFile idx = new IndexFile();
            idx.docs = new ArrayList<>(docs.values());
            for (List<Chunk> list : chunksByDoc.values()) idx.chunks.addAll(list);
            File tmp = new File(INDEX_FILE.getAbsolutePath() + ".tmp");
            MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp, idx);
            if (INDEX_FILE.exists() && !INDEX_FILE.delete()) {
                MAPPER.writerWithDefaultPrettyPrinter().writeValue(INDEX_FILE, idx);
            } else if (!tmp.renameTo(INDEX_FILE)) {
                MAPPER.writerWithDefaultPrettyPrinter().writeValue(INDEX_FILE, idx);
                tmp.delete();
            }
        } catch (Exception e) {
            System.err.println("[RAG] 保存索引失败: " + e.getMessage());
        }
    }
}
