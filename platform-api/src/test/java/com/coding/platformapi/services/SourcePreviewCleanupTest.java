package com.coding.platformapi.services;

import com.coding.data.mapper.system.PlatformPipelineRunMapper;
import com.coding.platformapi.models.PipelineFilePatchDTO;
import com.coding.platformapi.outbound.OutboundProxy;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.InitCommand;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 从源码预览入口验证分支降级、临时目录清理和诊断日志的脱敏。 */
@ExtendWith(OutputCaptureExtension.class)
class SourcePreviewCleanupTest {
    /** 单节点凭据及历史查询失败不影响其他节点，不可把仓库地址、凭据或 SQL 写入日志。 */
    @Test
    void sourceWarningsExcludeRepositoryAndFailureDetails(CapturedOutput output) {
        CredentialService credentials = mock(CredentialService.class);
        PlatformPipelineRunMapper runs = mock(PlatformPipelineRunMapper.class);
        when(credentials.resolveForPipeline("conn", "GIT", "t1"))
                .thenThrow(new IllegalStateException("private-credential"));
        when(runs.listRecentSucceeded(eq("p1"), anyInt())).thenThrow(new IllegalStateException("private-sql"));
        SourcePreviewService service = new SourcePreviewService(credentials, runs, new OutboundProxy("", 0, ""),
                30000, 200);
        String canvas = """
                {"nodes":[
                  {"id":"bad","type":"git","config":{"repo":"https://example.test/private-repo","connectionId":"conn"}},
                  {"id":"pinned","type":"git","config":{"repo":"https://example.test/other"}}
                ],"edges":[]}
                """;
        String pin = "a".repeat(40);
        assertThat(service.resolve("p1", canvas, "t1", Map.of("bad", pin, "pinned", pin), false))
                .satisfiesExactly(failed -> assertThat(failed.error()).contains("连接不可用"),
                        success -> assertThat(success.sha()).isEqualTo(pin));
        assertThat(output.getAll()).contains("解析 git 节点源码失败", "取最近成功运行失败")
                .doesNotContain("private-repo", "private-credential", "private-sql");
    }

    /** 一个文件无法删除时，继续处理同一仓库的其余文件，只记录一次清理摘要。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cleanupKeepsThePreviewResultAndHidesLocalPaths(boolean walkFailure, @TempDir Path root,
                                                        CapturedOutput output) throws Exception {
        SourcePreviewService service = new SourcePreviewService(mock(CredentialService.class),
                mock(PlatformPipelineRunMapper.class), new OutboundProxy("", 0, ""), 30000, 200);
        Git git = mock(Git.class);
        InitCommand init = mock(InitCommand.class);
        when(init.setDirectory(root.toFile())).thenReturn(init);
        when(init.call()).thenReturn(git);
        when(git.fetch()).thenThrow(new IllegalStateException("private-fetch"));
        doThrow(new IllegalStateException("private-repo")).when(git).close();
        Path file = root.resolve("private-source");
        try (MockedStatic<Git> repository = Mockito.mockStatic(Git.class);
             MockedStatic<Files> files = Mockito.mockStatic(Files.class)) {
            repository.when(Git::init).thenReturn(init);
            files.when(() -> Files.createTempDirectory("pipe-preview-")).thenReturn(root);
            if (walkFailure) {
                files.when(() -> Files.walk(root)).thenThrow(new IOException("private-path"));
            } else {
                files.when(() -> Files.walk(root)).thenReturn(Stream.of(root, file));
                files.when(() -> Files.deleteIfExists(file)).thenThrow(new IOException("private-source"));
                files.when(() -> Files.deleteIfExists(root)).thenThrow(new IOException("private-root"));
            }

            PipelineFilePatchDTO result = service.patch("https://example.test/repo", "", "a".repeat(40),
                    "b".repeat(40), "file.txt", "t1");

            assertThat(result.error()).contains("取不到提交信息");
            files.verify(() -> Files.walk(root));
            if (!walkFailure) {
                files.verify(() -> Files.deleteIfExists(root));
                assertThat(output.getAll()).containsOnlyOnce("清理源码预览临时文件失败");
            }
        }
        assertThat(output.getAll()).contains("IllegalStateException", "IOException")
                .doesNotContain("private-repo", "private-path", "private-source", "private-fetch", "private-root");
    }
}
