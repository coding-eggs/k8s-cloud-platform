package com.coding.data.mapper.system;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证超时清理范围是否包含等待中的组件操作。 */
class PlatformComponentOperationMapperXmlTest {

    @Test
    void staleSweepAlsoCoversPendingOperations() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/mapper/system/PlatformComponentOperationMapper.xml")) {
            assertThat(in).isNotNull();
            String xml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            int start = xml.indexOf("<select id=\"selectStaleRunning\"");
            assertThat(start).isNotNegative();
            int end = xml.indexOf("</select>", start);
            assertThat(end).isGreaterThan(start);
            assertThat(xml.substring(start, end)).contains("'PENDING', 'RUNNING'");
        }
    }
}
