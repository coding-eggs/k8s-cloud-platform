package com.coding.platformapi.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;

import java.util.LinkedHashMap;
import java.util.Map;

/** 安装表单回填、Chart 路径和操作消息共用的无状态转换。 */
public final class InstallSupport {

    private InstallSupport() {
    }

    /** 从表单、历史和默认值中按顺序选取首个非空文本，保留原始空白。 */
    public static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    /** 只接受快照中的文本字段，数值、布尔值和对象不隐式转成文本。 */
    public static String asString(Object value) {
        return value instanceof String s ? s : null;
    }

    /** 地址会进入快照并回显，禁止在账号段、查询串或片段中夹带认证信息。报错只标明字段。 */
    public static void requireSafeAddress(String field, String address) {
        if (address != null && (address.contains("@") || address.contains("?") || address.contains("#"))) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    field + " 地址不能包含账号口令、查询参数或片段");
        }
    }

    static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** 兼容数值和整数字符串两种快照格式，解析失败时走表单的缺省逻辑。 */
    static Integer asInt(Object value) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                // 数值格式不合法时按缺失值处理，不把它当成零。
                return null;
            }
        }
        return null;
    }

    /** 按输入优先级取首个非空值，保留零和显式关闭的开关。 */
    @SafeVarargs
    static <T> T firstNonNull(T... values) {
        for (T value : values) {
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    /** 按点路径读嵌套 Map（读不到返回 null） */
    public static Object readPath(Map<String, Object> root, String path) {
        Object cursor = root;
        for (String part : path.split("\\.")) {
            if (!(cursor instanceof Map<?, ?> map)) {
                return null;
            }
            cursor = map.get(part);
        }
        return cursor;
    }

    /** 沿 Chart 的点路径写入值，缺少中间配置时创建有序映射。 */
    @SuppressWarnings("unchecked")
    static void putPath(Map<String, Object> root, String path, Object value) {
        String[] parts = path.split("\\.");
        Map<String, Object> cursor = root;
        for (int i = 0; i < parts.length - 1; i++) {
            Object next = cursor.get(parts[i]);
            if (!(next instanceof Map<?, ?>)) {
                next = new LinkedHashMap<String, Object>();
                cursor.put(parts[i], next);
            }
            cursor = (Map<String, Object>) next;
        }
        cursor.put(parts[parts.length - 1], value);
    }

    /** 保留已有消息，新提示按执行结果展示的顺序追加。 */
    public static String joinNotes(String base, String note) {
        if (note == null) {
            return base;
        }
        return base == null || base.isBlank() ? note : base + "；" + note;
    }

    /** 限制操作摘要长度，空消息原样保留。 */
    public static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
