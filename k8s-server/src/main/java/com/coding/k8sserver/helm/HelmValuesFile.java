package com.coding.k8sserver.helm;

import com.coding.common.exception.FailureDiagnostics;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** 管理 Helm 参数文件。写入完成之前由创建方负责清理，返回之后由调用方负责。 */
@Slf4j
public final class HelmValuesFile {
    private HelmValuesFile() {
    }

    /**
     * 只在参数序列化成功后创建临时文件。
     *
     * @param prefix 当前业务的文件名前缀
     * @param content 已序列化的 YAML 或 JSON
     * @return 调用方应在 finally 中清理的文件
     * @throws IOException 文件创建或写入失败
     */
    public static Path write(String prefix, String content) throws IOException {
        Path file = Files.createTempFile(prefix, ".yaml");
        try {
            return Files.writeString(file, content);
        } catch (IOException | RuntimeException failure) {
            // 调用方还没取得路径，必须在这里清理写了一部分的内容。
            delete(file);
            throw failure;
        }
    }

    /** 清理异常不覆盖本次写入、安装或渲染的原始结果。 */
    public static void delete(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException | RuntimeException failure) {
            log.warn("清理 Helm 临时参数文件失败", FailureDiagnostics.diagnostic(failure));
        }
    }
}
