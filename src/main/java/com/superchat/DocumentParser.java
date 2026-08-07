package com.superchat;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 文档解析：从 txt/md/pdf/docx 提取纯文本。
 *
 * 依赖：
 *   - PDFBox 3.x（PDF）
 *   - POI ooxml 5.x（docx）
 * txt/md 直接 UTF-8 读取，零依赖。
 */
public class DocumentParser {

    /** 根据扩展名分发到对应解析器 */
    public static String parse(Path file) throws Exception {
        String name = file.getFileName().toString().toLowerCase();
        try (InputStream in = Files.newInputStream(file)) {
            return parse(name, in);
        }
    }

    /** 根据文件名后缀解析，输入流版本（用于上传时直接解析） */
    public static String parse(String fileName, InputStream in) throws Exception {
        String name = fileName.toLowerCase();
        if (name.endsWith(".txt") || name.endsWith(".md")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        if (name.endsWith(".pdf")) {
            return parsePdf(in.readAllBytes());
        }
        if (name.endsWith(".docx")) {
            return parseDocx(in);
        }
        // 兜底：当文本读
        return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }

    private static String parsePdf(byte[] bytes) throws Exception {
        try (PDDocument doc = Loader.loadPDF(bytes)) {
            PDFTextStripper stripper = new PDFTextStripper();
            String text = stripper.getText(doc);
            return text == null ? "" : text.trim();
        }
    }

    private static String parseDocx(InputStream in) throws Exception {
        // 先读入内存再包一层，方便出错时重放/排查（POI 的 ZIP 解析会消费原流）
        byte[] bytes = in.readAllBytes();
        try (ByteArrayInputStream bais = new ByteArrayInputStream(bytes);
             XWPFDocument doc = new XWPFDocument(bais)) {
            List<String> lines = new ArrayList<>();
            for (XWPFParagraph p : doc.getParagraphs()) {
                String t = p.getText();
                if (t != null && !t.isBlank()) lines.add(t);
            }
            // 也提取表格内容
            for (var table : doc.getTables()) {
                for (var row : table.getRows()) {
                    StringBuilder sb = new StringBuilder();
                    for (var cell : row.getTableCells()) {
                        String t = cell.getText();
                        if (t != null) sb.append(t).append(" | ");
                    }
                    if (sb.length() > 0) lines.add(sb.toString());
                }
            }
            return String.join("\n", lines);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            // 把底层 ZIP 异常翻译成用户可读的错误
            if (msg.contains("invalid code lengths set")
                    || msg.contains("invalid stored block lengths")
                    || msg.contains("invalid block type")
                    || msg.toLowerCase().contains("zip")
                    || e instanceof java.util.zip.ZipException) {
                throw new RuntimeException("docx 文件解析失败：文件可能已损坏或不是合法的 Word 文档（ZIP 解压错误: " + msg + "）", e);
            }
            throw new RuntimeException("docx 解析失败: " + msg, e);
        }
    }

    /**
     * 把长文本切成带重叠的块，便于 embedding 检索。
     *
     * 策略：
     *   1. 先按双换行（段落）切
     *   2. 累计到目标块大小（默认 400 字）封块
     *   3. 单段超长按句号二次切分
     *   4. 相邻块保留 overlap（默认 80 字）保证上下文连续
     */
    public static List<String> chunk(String text, int chunkSize, int overlap) {
        List<String> chunks = new ArrayList<>();
        if (text == null || text.isBlank()) return chunks;

        // 段落切分
        String[] paras = text.split("\n\s*\n");
        List<String> sentences = new ArrayList<>();
        for (String p : paras) {
            String t = p.trim();
            if (t.isEmpty()) continue;
            // 段落太长再按句号/问号/感叹号切
            if (t.length() > chunkSize) {
                for (String s : t.split("(?<=[。！？!?\\.])\\s*")) {
                    if (!s.isBlank()) sentences.add(s.trim());
                }
            } else {
                sentences.add(t);
            }
        }

        // 累计成块
        StringBuilder buf = new StringBuilder();
        for (String s : sentences) {
            if (buf.length() + s.length() + 1 > chunkSize && buf.length() > 0) {
                chunks.add(buf.toString());
                // 保留尾部 overlap 作为下一块开头
                String tail = buf.substring(Math.max(0, buf.length() - overlap));
                buf = new StringBuilder(tail);
            }
            if (buf.length() > 0) buf.append("\n");
            buf.append(s);
        }
        if (buf.length() > 0) chunks.add(buf.toString());
        return chunks;
    }

    /** 默认分块参数：400 字一块，80 字重叠 */
    public static List<String> chunk(String text) {
        return chunk(text, 400, 80);
    }
}
