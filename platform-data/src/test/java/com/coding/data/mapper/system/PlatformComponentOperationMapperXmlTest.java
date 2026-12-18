package com.coding.data.mapper.system;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class PlatformComponentOperationMapperXmlTest {

    @Test
    void staleSweepAlsoCoversPendingOperations() throws Exception {
        try (var in = getClass().getResourceAsStream("/mapper/system/PlatformComponentOperationMapper.xml")) {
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
