package com.superchat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * 基于 JDK 自带 HttpServer 的 Web 界面（零额外 Web 框架依赖）。
 *
 * 提供接口：
 *   GET  /                   → 静态聊天页面（classpath:static/index.html）
 *   POST /api/chat           → 发送消息并获取回复，同时触发风格学习（支持 rag 开关）
 *   GET  /api/profile        → 查询当前用户画像
 *   POST /api/profile/reset  → 重置用户画像
 *   GET  /api/status         → 查询当前模式（demo/real + 模型名）
 *   GET  /api/docs           → 列出已上传文档
 *   POST /api/docs/upload    → 上传文档（multipart/form-data）
 *   POST /api/docs/delete    → 删除文档（JSON {docId}）
 */
public class WebServer {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final int port;
    private final ProfileStore store;
    private final RagStore ragStore;
    private final RagService ragService;
    private final AgentController agentController;
    private final List<String> recentMessages = new ArrayList<>();
    private HttpServer server;

    public WebServer(int port, ProfileStore store) {
        this.port = port;
        this.store = store;
        this.ragStore = new RagStore();
        this.ragService = new RagService(ragStore, store);

        // 初始化 Agent：注册工具 → 构造 Planner + ToolExecutor + AgentController
        ToolExecutor toolExecutor = new ToolExecutor();
        toolExecutor.register(new com.superchat.tool.RagTool(ragStore));
        toolExecutor.register(new com.superchat.tool.ListDocsTool(ragStore));
        toolExecutor.register(new com.superchat.tool.CalculatorTool());
        toolExecutor.register(new com.superchat.tool.TranslateTool());
        toolExecutor.register(new com.superchat.tool.IntentTool());
        Planner planner = new Planner(toolExecutor);
        this.agentController = new AgentController(planner, toolExecutor, store);
    }

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newFixedThreadPool(4));

        server.createContext("/", this::serveStatic);
        server.createContext("/api/status", this::handleStatus);
        server.createContext("/api/chat", this::handleChat);
        server.createContext("/api/profile", this::handleProfile);
        server.createContext("/api/profile/reset", this::handleProfileReset);
        server.createContext("/api/docs", this::handleDocsList);
        server.createContext("/api/docs/upload", this::handleDocsUpload);
        server.createContext("/api/docs/delete", this::handleDocsDelete);

        server.start();
        boolean real = LlmClient.isRealMode();
        String model = Config.get("openai.model", "unknown");
        System.out.println("==================================================");
        System.out.println("  SuperChat Web 界面已启动");
        System.out.println("  当前模式: " + (real ? "🔴 真实 LLM（模型: " + model + "）"
                                                  : "🟢 演示模式（本地规则模拟，未配置 API Key）"));
        System.out.println("  请浏览器打开:  http://localhost:" + port);
        System.out.println("  数据目录: " + Config.getDataDir().toAbsolutePath());
        if (!real) {
            System.out.println();
            System.out.println("  想要体验真实 AI 效果？2 分钟免费拿到 Key：");
            System.out.println("    ① 打开 https://open.bigmodel.cn 注册（GLM-4-Flash 模型完全免费，每天 1000 次）");
            System.out.println("    ② 在「API Keys」页面创建新 Key");
            System.out.println("    ③ 粘贴到项目根目录 config.properties 的 openai.api.key= 后");
            System.out.println("    ④ 重启：mvn exec:java -Dexec.args=\"--web\"");
        }
        System.out.println("  Ctrl+C 退出");
        System.out.println("==================================================");
    }

    public void stop() {
        if (server != null) server.stop(0);
    }

    // ==================== 静态页面 ====================
    private void serveStatic(HttpExchange ex) throws IOException {
        if (ex.getRequestMethod().equalsIgnoreCase("OPTIONS")) {
            writeCorsAndEmpty(ex);
            return;
        }
        String path = ex.getRequestURI().getPath();
        if (path.equals("/") || path.isEmpty()) path = "/index.html";
        InputStream in = getClass().getResourceAsStream("/static" + path);
        if (in == null) {
            writeJson(ex, 404, Map.of("error", "Not Found: " + path));
            return;
        }
        byte[] body = readAll(in);
        String type = "text/html;charset=utf-8";
        if (path.endsWith(".css")) type = "text/css;charset=utf-8";
        else if (path.endsWith(".js")) type = "application/javascript;charset=utf-8";
        ex.getResponseHeaders().add("Content-Type", type);
        addCors(ex);
        ex.sendResponseHeaders(200, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
    }

    // ==================== /api/chat ====================
    @SuppressWarnings("unchecked")
    private void handleChat(HttpExchange ex) throws IOException {
        if (ex.getRequestMethod().equalsIgnoreCase("OPTIONS")) {
            writeCorsAndEmpty(ex);
            return;
        }
        if (!ex.getRequestMethod().equalsIgnoreCase("POST")) {
            writeJson(ex, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        String body = new String(readAll(ex.getRequestBody()), StandardCharsets.UTF_8);
        Map<String, Object> req;
        try {
            req = MAPPER.readValue(body, Map.class);
        } catch (Exception e) {
            writeJson(ex, 400, Map.of("error", "无效 JSON: " + e.getMessage()));
            return;
        }
        String input = (String) req.getOrDefault("input", "");
        if (input == null || input.isBlank()) {
            writeJson(ex, 400, Map.of("error", "input 不能为空"));
            return;
        }
        boolean rag = Boolean.TRUE.equals(req.get("rag"));

        // ============ 切到 SSE 流式响应 ============
        // 响应头：text/event-stream + chunked（sendResponseHeaders 第二参数 0 表示 chunked）
        ex.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().add("Cache-Control", "no-cache");
        ex.getResponseHeaders().add("Connection", "keep-alive");
        addCors(ex);
        ex.sendResponseHeaders(200, 0);

        try (OutputStream os = ex.getResponseBody()) {
            // 写一条 SSE 事件：data: {json}\n\n，并立即 flush
            // 这里用 Map 作为 JSON 载荷，再序列化
            java.util.function.BiConsumer<String, Object> sendEvent = (type, payload) -> {
                try {
                    Map<String, Object> evt = new LinkedHashMap<>();
                    if (payload instanceof Map) evt.putAll((Map<String, Object>) payload);
                    else evt.put("data", payload);
                    // 事件类型最后写入，避免被 payload 里的同名字段覆盖
                    evt.put("type", type);
                    byte[] bytes = ("data: " + MAPPER.writeValueAsString(evt) + "\n\n").getBytes(StandardCharsets.UTF_8);
                    os.write(bytes);
                    os.flush();
                } catch (Exception e) {
                    /* 客户端可能已断开，忽略 */
                }
            };

            String tag;
            List<Map<String, Object>> sources = new ArrayList<>();

            // ============ 意图识别层（在生成回复前先识别任务类型）============
            IntentRecognizer.Result intentResult = IntentRecognizer.recognize(input, rag);
            String strategy = IntentRouter.route(intentResult, rag);
            // 推送意图识别结果给前端（用于展示 chip + 置信度）
            sendEvent.accept("intent", intentResult.toMap());

            if (IntentRouter.STRATEGY_RAG.equals(strategy)) {
                // ============ RAG 流式 ============
                tag = "RAG";
                sendEvent.accept("tag", Map.of("tag", tag));
                RagService.Result ragResult = ragService.answerStream(input, token -> {
                    sendEvent.accept("delta", Map.of("text", token));
                });
                for (RagStore.Hit h : ragResult.hits) {
                    Map<String, Object> s = new LinkedHashMap<>();
                    s.put("doc", h.docName);
                    s.put("score", Math.round(h.score * 1000) / 1000.0);
                    s.put("text", h.chunk.text.length() > 200
                            ? h.chunk.text.substring(0, 200) + "..."
                            : h.chunk.text);
                    sources.add(s);
                }
            } else if (IntentRouter.STRATEGY_EMPATHY.equals(strategy)) {
                // ============ 共情流式 ============
                tag = "共情";
                sendEvent.accept("tag", Map.of("tag", tag));
                ProfileStore.Profile current = store.load();
                LlmClient.generateEmpathyStream(input, current, store, token -> sendEvent.accept("delta", Map.of("text", token)));
            } else if (IntentRouter.STRATEGY_ASKBACK.equals(strategy)) {
                // ============ 反问流式 ============
                tag = "反问";
                sendEvent.accept("tag", Map.of("tag", tag));
                ProfileStore.Profile current = store.load();
                LlmClient.generateAskBackStream(input, current, store, token -> sendEvent.accept("delta", Map.of("text", token)));
            } else if (IntentRouter.STRATEGY_AGENT.equals(strategy)) {
                // ============ Agent 多步推理 + 工具调用 ============
                tag = "Agent";
                sendEvent.accept("tag", Map.of("tag", tag));
                AgentController.Result agentResult = agentController.run(input, rag, sendEvent);
                sources.addAll(agentResult.sources);
            } else {
                // ============ 普通聊天流式（chat / qa / code / translate / calc）============
                tag = "";
                sendEvent.accept("tag", Map.of("tag", tag));
                ProfileStore.Profile current = store.load();
                LlmClient.generateReplyStream(input, current, store, token -> sendEvent.accept("delta", Map.of("text", token)));
            }

            // 记录消息 + 触发风格学习
            recentMessages.add(input);
            Map<String, Object> donePayload = new LinkedHashMap<>();
            donePayload.put("tag", tag);
            donePayload.put("sources", sources);
            donePayload.put("profileUpdated", false);
            donePayload.put("newCatchphrases", 0);

            int count = recentMessages.size();
            if (count >= 3 && count % 3 == 0) {
                List<String> toAnalyze = new ArrayList<>(recentMessages.subList(Math.max(0, count - 5), count));
                var analysis = LlmClient.analyzeStyle(toAnalyze);
                store.merge(analysis);
                int cpCount = 0;
                Object cp = analysis.get("catchphrases");
                if (cp instanceof List<?> list) cpCount = list.size();
                donePayload.put("profileUpdated", true);
                donePayload.put("newCatchphrases", cpCount);
            }
            ProfileStore.Profile after = store.load();
            donePayload.put("profile", profileToMap(after));
            sendEvent.accept("done", donePayload);
        } catch (Exception e) {
            // 流已开始，错误只能通过事件下发
            try (OutputStream os = ex.getResponseBody()) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("type", "error");
                err.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                os.write(("data: " + MAPPER.writeValueAsString(err) + "\n\n").getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (Exception ignored) {}
        }
    }

    // ==================== /api/profile ====================
    private void handleProfile(HttpExchange ex) throws IOException {
        if (ex.getRequestMethod().equalsIgnoreCase("OPTIONS")) {
            writeCorsAndEmpty(ex);
            return;
        }
        if (!ex.getRequestMethod().equalsIgnoreCase("GET")) {
            writeJson(ex, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        ProfileStore.Profile p = store.load();
        Map<String, Object> resp = new LinkedHashMap<>(profileToMap(p));
        resp.put("promptString", store.toPromptString(p));
        writeJson(ex, 200, resp);
    }

    // ==================== /api/profile/reset ====================
    private void handleProfileReset(HttpExchange ex) throws IOException {
        if (ex.getRequestMethod().equalsIgnoreCase("OPTIONS")) {
            writeCorsAndEmpty(ex);
            return;
        }
        if (!ex.getRequestMethod().equalsIgnoreCase("POST")) {
            writeJson(ex, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        store.reset();
        recentMessages.clear();
        ProfileStore.Profile p = store.load();
        writeJson(ex, 200, Map.of("ok", true, "profile", profileToMap(p)));
    }

    // ==================== /api/status ====================
    private void handleStatus(HttpExchange ex) throws IOException {
        if (ex.getRequestMethod().equalsIgnoreCase("OPTIONS")) {
            writeCorsAndEmpty(ex);
            return;
        }
        if (!ex.getRequestMethod().equalsIgnoreCase("GET")) {
            writeJson(ex, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        boolean real = LlmClient.isRealMode();
        String model = Config.get("openai.model", "unknown");
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("mode", real ? "real" : "demo");
        resp.put("modeLabel", real ? "🔴 真实 LLM 模式（模型: " + model + "）" : "🟢 演示模式（本地规则模拟）");
        resp.put("realLlm", real);
        resp.put("model", model);
        resp.put("howto", real ? null : "到 https://open.bigmodel.cn 免费注册（GLM-4-Flash 模型完全免费，每天 1000 次），创建 API Key 填入 config.properties 后重启即可切换真实 LLM 模式。");
        writeJson(ex, 200, resp);
    }

    // ==================== /api/docs (列表) ====================
    private void handleDocsList(HttpExchange ex) throws IOException {
        if (ex.getRequestMethod().equalsIgnoreCase("OPTIONS")) {
            writeCorsAndEmpty(ex);
            return;
        }
        if (!ex.getRequestMethod().equalsIgnoreCase("GET")) {
            writeJson(ex, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        List<Map<String, Object>> docs = new ArrayList<>();
        for (RagStore.DocMeta m : ragStore.listDocuments()) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("id", m.id);
            d.put("name", m.name);
            d.put("size", m.size);
            d.put("chunkCount", m.chunkCount);
            d.put("uploadedAt", m.uploadedAt);
            docs.add(d);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("docs", docs);
        resp.put("totalChunks", ragStore.totalChunks());
        writeJson(ex, 200, resp);
    }

    // ==================== /api/docs/upload ====================
    private void handleDocsUpload(HttpExchange ex) throws IOException {
        if (ex.getRequestMethod().equalsIgnoreCase("OPTIONS")) {
            writeCorsAndEmpty(ex);
            return;
        }
        if (!ex.getRequestMethod().equalsIgnoreCase("POST")) {
            writeJson(ex, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        try {
            byte[] body = readAll(ex.getRequestBody());
            String ct = ex.getRequestHeaders().getFirst("Content-Type");
            if (ct == null || !ct.contains("multipart/form-data")) {
                writeJson(ex, 400, Map.of("error", "需要 multipart/form-data 请求"));
                return;
            }
            // 提取 boundary（可能带引号）
            String boundary = null;
            for (String p : ct.split(";")) {
                p = p.trim();
                if (p.startsWith("boundary=")) {
                    boundary = p.substring("boundary=".length()).trim();
                    if (boundary.startsWith("\"") && boundary.endsWith("\"") && boundary.length() >= 2) {
                        boundary = boundary.substring(1, boundary.length() - 1);
                    }
                }
            }
            if (boundary == null) {
                writeJson(ex, 400, Map.of("error", "缺少 boundary"));
                return;
            }
            // 用原始字节解析 multipart（避免 docx/pdf 等二进制文件被 UTF-8 字符串中转破坏）
            String fileName = null;
            byte[] fileContent = null;
            byte[] delimiter = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
            byte[] headerEnd = "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);
            byte[] crlf = "\r\n".getBytes(StandardCharsets.ISO_8859_1);

            int pos = 0;
            while (pos < body.length) {
                int delimPos = indexOf(body, delimiter, pos);
                if (delimPos < 0) break;
                int partStart = delimPos + delimiter.length;
                // 跳过分隔符后的 CRLF（或 -- 结尾）
                if (partStart + 2 <= body.length
                        && body[partStart] == '-' && body[partStart + 1] == '-') {
                    break; // 遇到结束分隔符 --boundary--
                }
                if (startsWith(body, partStart, crlf)) partStart += 2;
                // 找下一个分隔符
                int nextDelim = indexOf(body, delimiter, partStart);
                if (nextDelim < 0) break;
                int partEnd = nextDelim;
                // 去掉 part 尾部的 CRLF
                if (partEnd - 2 >= partStart && startsWith(body, partEnd - 2, crlf)) {
                    partEnd -= 2;
                }
                // 在 part 里找 header 结束（\r\n\r\n）
                int hePos = indexOf(body, headerEnd, partStart);
                if (hePos < 0) { pos = nextDelim; continue; }
                int contentStart = hePos + headerEnd.length;
                // headers 在 content 之前，用 ISO-8859-1 解码保证字节无损（便于定位 ASCII 关键字）
                String headers = new String(body, partStart, hePos - partStart, StandardCharsets.ISO_8859_1);
                if (headers.contains("filename=")) {
                    // 优先处理 RFC 5987 的 filename*=UTF-8''<urlencoded> 形式
                    int fnStar = headers.indexOf("filename*=UTF-8''");
                    if (fnStar >= 0) {
                        int s = fnStar + "filename*=UTF-8''".length();
                        int e = headers.indexOf("\r\n", s);
                        if (e < 0) e = headers.length();
                        String encoded = headers.substring(s, e).trim();
                        try {
                            fileName = java.net.URLDecoder.decode(encoded, StandardCharsets.UTF_8);
                        } catch (Exception ignored) {
                            fileName = encoded;
                        }
                    } else {
                        int fnStart = headers.indexOf("filename=\"");
                        if (fnStart >= 0) {
                            fnStart += "filename=\"".length();
                            int fnEnd = headers.indexOf("\"", fnStart);
                            if (fnEnd > fnStart) fileName = headers.substring(fnStart, fnEnd);
                        }
                    }
                    // 浏览器在 multipart 里通常直接用 UTF-8 字节发送中文文件名，
                    // 但上面用 ISO-8859-1 解码会得到乱码；这里把字符串按 ISO-8859-1
                    // 编码回字节、再用 UTF-8 解码，恢复中文。
                    if (fileName != null) fileName = decodeUtf8FromLatin1(fileName);
                    if (fileName != null && contentStart < partEnd) {
                        int len = partEnd - contentStart;
                        fileContent = new byte[len];
                        System.arraycopy(body, contentStart, fileContent, 0, len);
                    }
                    break;
                }
                pos = nextDelim;
            }

            if (fileName == null || fileContent == null) {
                writeJson(ex, 400, Map.of("error", "未找到文件内容"));
                return;
            }
            // 上传：解析→分块→向量化→入库（可能耗时几秒到几十秒）
            RagStore.DocMeta meta = ragStore.addDocument(fileName, fileContent);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("ok", true);
            resp.put("doc", Map.of(
                    "id", meta.id, "name", meta.name,
                    "size", meta.size, "chunkCount", meta.chunkCount,
                    "uploadedAt", meta.uploadedAt));
            writeJson(ex, 200, resp);
        } catch (Exception e) {
            e.printStackTrace();
            writeJson(ex, 500, Map.of("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    // 在 bytes 里从 from 开始查找 pattern，返回起始位置，找不到返回 -1
    private static int indexOf(byte[] bytes, byte[] pattern, int from) {
        if (from < 0) from = 0;
        int max = bytes.length - pattern.length;
        outer:
        for (int i = from; i <= max; i++) {
            for (int j = 0; j < pattern.length; j++) {
                if (bytes[i + j] != pattern[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
    // bytes 从 offset 开始是否以 prefix 开头
    private static boolean startsWith(byte[] bytes, int offset, byte[] prefix) {
        if (offset + prefix.length > bytes.length) return false;
        for (int j = 0; j < prefix.length; j++) {
            if (bytes[offset + j] != prefix[j]) return false;
        }
        return true;
    }
    // 把按 ISO-8859-1 误解码的字符串还原为 UTF-8；非合法 UTF-8 字节时原样返回，避免抛错
    private static String decodeUtf8FromLatin1(String s) {
        if (s == null || s.isEmpty()) return s;
        try {
            byte[] bytes = s.getBytes(StandardCharsets.ISO_8859_1);
            String decoded = new String(bytes, StandardCharsets.UTF_8);
            // 合法 UTF-8 解码后不会包含 replacement char；若出现说明原字节并非 UTF-8，保留原值
            if (decoded.indexOf('\uFFFD') >= 0) return s;
            return decoded;
        } catch (Exception e) {
            return s;
        }
    }

    // ==================== /api/docs/delete ====================
    @SuppressWarnings("unchecked")
    private void handleDocsDelete(HttpExchange ex) throws IOException {
        if (ex.getRequestMethod().equalsIgnoreCase("OPTIONS")) {
            writeCorsAndEmpty(ex);
            return;
        }
        if (!ex.getRequestMethod().equalsIgnoreCase("POST")) {
            writeJson(ex, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        try {
            Map<String, Object> req = MAPPER.readValue(readAll(ex.getRequestBody()), Map.class);
            String docId = (String) req.get("docId");
            if (docId == null || docId.isBlank()) {
                writeJson(ex, 400, Map.of("error", "docId 不能为空"));
                return;
            }
            boolean ok = ragStore.deleteDocument(docId);
            writeJson(ex, 200, Map.of("ok", ok, "totalChunks", ragStore.totalChunks()));
        } catch (Exception e) {
            writeJson(ex, 500, Map.of("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    // ==================== 工具方法 ====================
    private static Map<String, Object> profileToMap(ProfileStore.Profile p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("catchphrases", p.catchphrases);
        m.put("sentenceStyle", p.sentenceStyle);
        m.put("tone", p.tone);
        m.put("vocabPreference", p.vocabPreference);
        m.put("emojiUsage", p.emojiUsage);
        m.put("avgLength", p.avgLength);
        m.put("samples", p.samples);
        m.put("messageCount", p.messageCount);
        m.put("updatedAt", p.updatedAt);
        return m;
    }

    private static void addCors(HttpExchange ex) {
        var h = ex.getResponseHeaders();
        h.add("Access-Control-Allow-Origin", "*");
        h.add("Access-Control-Allow-Methods", "GET,POST,OPTIONS");
        h.add("Access-Control-Allow-Headers", "Content-Type");
    }

    private static void writeCorsAndEmpty(HttpExchange ex) throws IOException {
        addCors(ex);
        ex.sendResponseHeaders(204, -1);
    }

    private static void writeJson(HttpExchange ex, int status, Object obj) throws IOException {
        byte[] body = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(obj);
        ex.getResponseHeaders().add("Content-Type", "application/json;charset=utf-8");
        addCors(ex);
        ex.sendResponseHeaders(status, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) baos.write(buf, 0, n);
        in.close();
        return baos.toByteArray();
    }
}
