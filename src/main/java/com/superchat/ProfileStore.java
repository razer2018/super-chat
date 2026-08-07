package com.superchat;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/**
 * 用户画像存储：本地 JSON 文件
 */
public class ProfileStore {
    private static final Path DIR = Config.getDataDir();
    private static final File FILE = DIR.resolve("profile.json").toFile();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static class Profile {
        public List<String> catchphrases = new ArrayList<>();
        public String sentenceStyle = "";
        public String tone = "";
        public String vocabPreference = "";
        public String emojiUsage = "none";
        public String avgLength = "medium";
        public List<String> samples = new ArrayList<>();
        public int messageCount = 0;
        public String updatedAt = null;

        @JsonIgnore
        public boolean isEmpty() {
            return catchphrases.isEmpty() && sentenceStyle.isEmpty() && tone.isEmpty();
        }

        public Profile copy() {
            Profile p = new Profile();
            p.catchphrases = new ArrayList<>(catchphrases);
            p.sentenceStyle = sentenceStyle;
            p.tone = tone;
            p.vocabPreference = vocabPreference;
            p.emojiUsage = emojiUsage;
            p.avgLength = avgLength;
            p.samples = new ArrayList<>(samples);
            p.messageCount = messageCount;
            p.updatedAt = updatedAt;
            return p;
        }
    }

    /** 内存缓存：先更新内存，再异步刷盘。Windows 下偶发"文件拒绝访问"时，内存状态保持正确。 */
    private volatile Profile cache;

    public ProfileStore() {
        if (!FILE.getParentFile().exists()) {
            FILE.getParentFile().mkdirs();
        }
        this.cache = readFromDisk();
    }

    private Profile readFromDisk() {
        if (!FILE.exists()) return new Profile();
        try {
            return MAPPER.readValue(FILE, Profile.class);
        } catch (Exception e) {
            return new Profile();
        }
    }

    /** 原子写盘（先写临时文件再 rename，避免写一半进程崩掉导致 JSON 损坏） */
    private void writeToDisk(Profile profile) {
        File tmp = new File(FILE.getAbsolutePath() + ".tmp");
        try {
            MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp, profile);
            if (FILE.exists() && !FILE.delete()) {
                // Windows 下有时删不掉（句柄没释放），直接覆盖写
                MAPPER.writerWithDefaultPrettyPrinter().writeValue(FILE, profile);
            } else if (!tmp.renameTo(FILE)) {
                // rename 失败就复制
                MAPPER.writerWithDefaultPrettyPrinter().writeValue(FILE, profile);
                tmp.delete();
            }
        } catch (Exception e) {
            System.err.println("[提示] 画像落盘失败（Windows文件占用？已更新内存状态）: " + e.getMessage());
        }
    }

    public Profile load() {
        return cache.copy();
    }

    public void save(Profile profile) {
        profile.updatedAt = new Date().toString();
        profile.messageCount++;
        this.cache = profile.copy();
        writeToDisk(cache);
    }

    public void reset() {
        Profile empty = new Profile();
        empty.updatedAt = new Date().toString();
        this.cache = empty;
        writeToDisk(empty);
        System.out.println("用户画像已重置\n");
    }

    /** 增量合并新分析结果 */
    public Profile merge(Map<String, Object> newAnalysis) {
        Profile current = load();
        Profile merged = new Profile();
        merged.catchphrases = new ArrayList<>(current.catchphrases);
        merged.sentenceStyle = current.sentenceStyle;
        merged.tone = current.tone;
        merged.vocabPreference = current.vocabPreference;
        merged.emojiUsage = current.emojiUsage;
        merged.avgLength = current.avgLength;
        merged.samples = new ArrayList<>(current.samples);
        merged.messageCount = current.messageCount;
        merged.updatedAt = current.updatedAt;

        Object cp = newAnalysis.get("catchphrases");
        if (cp instanceof List<?> list) {
            Set<String> set = new LinkedHashSet<>(merged.catchphrases);
            for (Object o : list) set.add(String.valueOf(o));
            merged.catchphrases = new ArrayList<>(set).subList(0, Math.min(5, set.size()));
        }

        for (String key : new String[]{"sentenceStyle", "tone", "vocabPreference", "emojiUsage", "avgLength"}) {
            Object v = newAnalysis.get(key);
            if (v != null && !String.valueOf(v).isEmpty()) {
                try {
                    var field = Profile.class.getField(key);
                    field.set(merged, String.valueOf(v));
                } catch (Exception ignored) {}
            }
        }

        Object samples = newAnalysis.get("samples");
        if (samples instanceof List<?> list) {
            List<String> newSamples = new ArrayList<>();
            for (Object o : list) newSamples.add(String.valueOf(o));
            newSamples.addAll(merged.samples);
            merged.samples = newSamples.subList(0, Math.min(5, newSamples.size()));
        }

        save(merged);
        return merged;
    }

    /** 格式化为 prompt 字符串 */
    public String toPromptString(Profile p) {
        Profile profile = (p != null) ? p : load();
        List<String> lines = new ArrayList<>();
        if (!profile.catchphrases.isEmpty()) lines.add("- 口头禅: " + String.join(", ", profile.catchphrases));
        if (!profile.sentenceStyle.isEmpty()) lines.add("- 句式: " + profile.sentenceStyle);
        if (!profile.tone.isEmpty()) lines.add("- 语气: " + profile.tone);
        if (!profile.vocabPreference.isEmpty()) lines.add("- 用词: " + profile.vocabPreference);
        if (!profile.emojiUsage.equals("none")) lines.add("- 表情: " + profile.emojiUsage);
        if (!profile.avgLength.isEmpty()) lines.add("- 句长: " + profile.avgLength);
        if (!profile.samples.isEmpty()) lines.add("- 代表句: " + String.join(" | ", profile.samples));
        return lines.isEmpty() ? "（暂无风格数据，正常对话即可）" : String.join("\n", lines);
    }
}
