package com.coding.common.models.pipeline;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CoderResult;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Git 节点完成 checkout 后采集的实际提交。附加信息解析失败时仍然归档运行。
 *
 * @param sha 提交哈希
 * @param message 提交说明
 */
public record PipelineGitCommit(String sha, String message) {

    public static final String RESULT_NAME = "git-commit";
    private static final int HEADER_BYTES = 41; // %H%n
    private static final int MESSAGE_BYTES = 2048;
    // 多读一个字节判断截断。Base64 最多 2788 字节，给 Tekton 的结果封装留余量。
    public static final int CAPTURE_BYTES = HEADER_BYTES + MESSAGE_BYTES + 1;

    /** 从流水线结果提取提交信息。 */
    public static PipelineGitCommit fromResult(String encoded) {
        if (encoded == null || encoded.length() > 4 * ((CAPTURE_BYTES + 2) / 3)) {
            return null;
        }
        byte[] data;
        try {
            data = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
        if (data.length < HEADER_BYTES || data.length > CAPTURE_BYTES || data[40] != '\n') {
            return null;
        }
        String sha = new String(data, 0, 40, StandardCharsets.US_ASCII);
        if (!sha.matches("[0-9a-f]{40}")) {
            return null;
        }

        boolean truncated = data.length == CAPTURE_BYTES;
        // 省略号占 3 字节。截断时不声明输入结束，解码器会保留末尾半个字符，避免乱码。
        int size = truncated ? MESSAGE_BYTES - 3 : data.length - HEADER_BYTES;
        ByteBuffer bytes = ByteBuffer.wrap(data, HEADER_BYTES, size);
        CharBuffer chars = CharBuffer.allocate(size);
        CoderResult status = StandardCharsets.UTF_8.newDecoder().decode(bytes, chars, !truncated);
        if (status.isError()) {
            return null;
        }
        String message = chars.flip().toString().replace("\r\n", "\n").replace('\r', '\n')
                .replaceAll("[\\p{Cc}&&[^\\n\\t]]", "").strip();
        return new PipelineGitCommit(sha, truncated ? message + "…" : message);
    }
}
