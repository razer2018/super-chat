package com.superchat;

import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;

/**
 * 配置加载：从 config.properties 读取
 */
public class Config {
    private static final Properties props = new Properties();

    static {
        Path[] candidates = {
                Paths.get("config.properties"),
                Paths.get(System.getProperty("user.dir"), "config.properties")
        };
        for (Path p : candidates) {
            if (Files.exists(p)) {
                try (InputStream in = new FileInputStream(p.toFile())) {
                    props.load(in);
                    break;
                } catch (Exception e) {
                    System.err.println("加载配置失败: " + e.getMessage());
                }
            }
        }
    }

    public static String get(String key, String def) {
        return props.getProperty(key, def);
    }

    public static boolean hasApiKey() {
        String key = get("openai.api.key", "").trim();
        return !key.isEmpty();
    }

    /**
     * 数据目录（用户画像 + RAG 索引 + 上传文档）。
     * 优先读 config.properties 的 data.dir；
     * 未配置时回退到 ~/.super-chat（兼容旧版行为）。
     *
     * 支持绝对路径和相对路径（相对当前工作目录 user.dir 解析）。
     */
    public static Path getDataDir() {
        String configured = get("data.dir", "").trim();
        if (configured.isEmpty()) {
            return Paths.get(System.getProperty("user.home"), ".super-chat");
        }
        Path p = Paths.get(configured);
        return p.isAbsolute() ? p : Paths.get(System.getProperty("user.dir")).resolve(p);
    }
}

