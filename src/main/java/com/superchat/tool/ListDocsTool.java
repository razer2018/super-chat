package com.superchat.tool;

import com.superchat.RagStore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 列出已上传文档工具：让 Planner 在规划前先看库里有哪些文档，
 * 再决定是否调用 RagTool 检索。
 *
 * 参数：无
 * 返回：[{name, size, chunkCount}, ...]
 */
public class ListDocsTool implements Tool {

    private final RagStore ragStore;

    public ListDocsTool(RagStore ragStore) {
        this.ragStore = ragStore;
    }

    @Override
    public String name() { return "list_docs"; }

    @Override
    public String description() {
        return "列出用户已上传的所有文档。无参数。"
                + "在调用 rag 工具前可先用此工具查看文档库概况。返回文档名、大小、分块数。";
    }

    @Override
    public Object execute(Map<String, Object> args) throws Exception {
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
        Map<String, Object> ret = new LinkedHashMap<>();
        ret.put("ok", true);
        ret.put("docs", docs);
        ret.put("totalDocs", docs.size());
        ret.put("totalChunks", ragStore.totalChunks());
        return ret;
    }
}
