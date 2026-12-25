package com.coding.common.models.pipeline;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证提交信息截断时的字符与长度边界。 */
class PipelineGitCommitTest {
    private static final String HEADER = "b".repeat(40) + "\n";

    private static String capture(String content) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        return Base64.getEncoder().encodeToString(Arrays.copyOf(bytes, Math.min(bytes.length, PipelineGitCommit.CAPTURE_BYTES)));
    }

    @Test
    void boundedResultNeverSplitsUnicodeOrCutsTheLastCharacterOfAnExactFit() {
        String exact = "🚀".repeat(512);
        assertThat(PipelineGitCommit.fromResult(capture(HEADER + exact)).message()).isEqualTo(exact);
        for (String prefix : new String[] {"", "x", "xx", "xxx"}) {
            String encoded = capture(HEADER + prefix + exact + "尾");
            assertThat(encoded).hasSize(2788);
            PipelineGitCommit commit = PipelineGitCommit.fromResult(encoded);
            assertThat(commit.message()).endsWith("…").doesNotContain("\uFFFD");
            assertThat(commit.message().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(2048);
        }
    }

    @Test
    void malformedResultsAreIgnoredAndControlCodesRemoved() {
        assertThat(PipelineGitCommit.fromResult(null)).isNull();
        assertThat(PipelineGitCommit.fromResult("%%")).isNull();
        assertThat(PipelineGitCommit.fromResult(capture("short"))).isNull();
        assertThat(PipelineGitCommit.fromResult(capture("x" + HEADER))).isNull();
        assertThat(PipelineGitCommit.fromResult(capture(HEADER.replace('b', 'z')))).isNull();
        assertThat(PipelineGitCommit.fromResult("a".repeat(2800))).isNull();
        assertThat(PipelineGitCommit.fromResult(capture(HEADER + "标题\r\n\r\n内容\u0000\t正文\n")).message())
                .isEqualTo("标题\n\n内容\t正文");
    }
}
