package com.coding.k8sserver.helm;

import com.coding.k8sserver.app.AppRenderService;
import com.coding.k8sserver.chart.ChartInstallService;
import com.coding.k8sserver.components.install.ComponentReleaseInstaller;
import com.coding.k8sserver.middleware.NacosChartInstaller;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;

/** 组件安装和应用渲染在返回文件路径之前失败，也必须删除本次创建的文件。 */
class HelmValuesFileTest {

    @ParameterizedTest
    @ValueSource(classes = {AppRenderService.class, ComponentReleaseInstaller.class,
            ChartInstallService.class, NacosChartInstaller.class})
    void failedWriteRemovesPartialFile(Class<?> owner, @TempDir Path directory) throws Exception {
        boolean serializes = owner == AppRenderService.class || owner == ComponentReleaseInstaller.class;
        Method write = owner.getDeclaredMethod("writeValues", serializes ? Map.class : String.class);
        write.setAccessible(true);
        Path partial = Files.writeString(directory.resolve("partial.yaml"), "partial");
        IOException failure = new IOException("write denied");
        try (MockedStatic<Files> files = mockStatic(Files.class)) {
            files.when(() -> Files.createTempFile(anyString(), eq(".yaml"))).thenReturn(partial);
            files.when(() -> Files.writeString(eq(partial), any(CharSequence.class))).thenThrow(failure);
            files.when(() -> Files.writeString(eq(partial), any(CharSequence.class), eq(StandardCharsets.UTF_8)))
                    .thenThrow(failure);
            files.when(() -> Files.deleteIfExists(partial)).thenCallRealMethod();
            if (serializes) {
                assertThatThrownBy(() -> write.invoke(null, Map.of("name", "demo"))).hasRootCause(failure);
            } else {
                assertThatThrownBy(() -> write.invoke(null, "name: demo")).isInstanceOf(InvocationTargetException.class);
            }
        }
        assertThat(partial).doesNotExist();
    }
}
