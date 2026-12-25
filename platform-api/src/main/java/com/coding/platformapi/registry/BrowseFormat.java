package com.coding.platformapi.registry;

/**
 * 浏览结果里 {@code details} 列的展示格式化。两档共用。
 *
 * <p>抽出来不是为了抽象，是为了**同一个界面上只有一套写法** —— 列名两档是一样的
 * （推送时间 / 大小 / digest），各写一份迟早会漂。
 */
public final class BrowseFormat {

    private BrowseFormat() {
    }

    /** 字节数转人类可读。{@code <= 0} 给 {@code —}（不造一个假的 0 B）。 */
    public static String formatSize(long bytes) {
        if (bytes <= 0) {
            return "—";
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024) {
            return String.format("%.1f KB", kb);
        }
        return String.format("%.1f MB", kb / 1024.0);
    }

    /**
     * 一个 tag 行（响应映射的中间形态，便于单测）。
     *
     * @param name 镜像标签名
     * @param pushedAt 镜像推送时间
     * @param size 镜像大小
     * @param digest 镜像摘要
     */
    public record TagInfo(String name, String pushedAt, long size, String digest) {
        /** 用标签名称和摘要构造镜像引用。 */
        public String reference() {
            return tagReference(name, digest);
        }
    }

    static String tagReference(String tag, String digest) {
        return digest != null && digest.matches("sha256:[0-9a-f]{64}")
                && tag.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}") ? tag + "@" + digest : tag;
    }
}
