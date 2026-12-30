package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 只读卸载预检结果。版本标识只用于并发比较，执行前仍须复核授权、归属和占用。
 *
 * @param revision 全部发布通过检查后的版本摘要，阻断时为空
 * @param blockReason 检查未通过时可展示的原因，通过时为空
 */
@Schema(description = "执行面卸载条件核对结果")
public record ComponentUninstallCheck(
        @Schema(description = "已核对的发布及关联资源版本摘要，阻断时为空") String revision,
        @Schema(description = "未通过预检的原因，允许继续时为空") String blockReason) {

    /**
     * 为有序目标和资源版本生成可比较的摘要，避免把底层元数据逐项带入确认请求。
     *
     * @param snapshot 按固定顺序序列化的非敏感元数据
     * @return 版本摘要
     */
    public static String digest(String snapshot) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(snapshot.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("无法计算组件卸载版本", failure);
        }
    }
}
