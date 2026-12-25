package com.coding.common.models.pipeline;

/**
 * 关联流水线节点生成的镜像地址和摘要。
 *
 * @param nodeName 构建节点名称
 * @param image 镜像引用
 * @param digest 镜像摘要
 */
public record PipelineImageArtifact(String nodeName, String image, String digest) {
    /** 将节点输出整理为镜像制品信息。 */
    public static PipelineImageArtifact from(String nodeName, String image, String digest) {
        if (image == null || digest == null) {
            return null;
        }
        image = image.strip();
        digest = digest.strip();
        int tag = image.lastIndexOf(':');
        if (tag <= image.lastIndexOf('/') || tag < 1 || tag == image.length() - 1
                || image.contains("@") || image.matches(".*\\s.*") || !digest.matches("sha256:[a-f0-9]{64}")) {
            return null;
        }
        return new PipelineImageArtifact(nodeName, image, digest);
    }
}
