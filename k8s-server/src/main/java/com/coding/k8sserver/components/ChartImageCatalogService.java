package com.coding.k8sserver.components;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.image.ImageCatalog;
import com.coding.common.models.image.ImageReference;
import com.coding.common.models.k8s.dto.ImageListItemDTO;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.k8sserver.helm.ChartBundle;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 内置 chart 的镜像清单：遍历 {@code charts/**\/chart/values.yaml}，把每个镜像与它在平台 Harbor 的
 * 对应地址一起列出来。
 *
 * <p>普通组件与 {@link ChartImageOverlay} 共用 {@link ImageCatalog}。GPU Operator 使用与同步脚本
 * 共用的精确镜像清单，包含按节点操作系统选择的驱动标签。Harbor 组件自身排除。
 */
@Slf4j
@Component
public class ChartImageCatalogService {

    private static final YAMLMapper YAML = YAMLMapper.builder().build();

    private final ChartBundle charts;

    public ChartImageCatalogService(ChartBundle charts) {
        this.charts = charts;
    }

    /** 收集组件引用的上游镜像。 */
    private static Set<String> upstreamImages(Path file, String chart) throws IOException {
        if (chart.startsWith("components/tekton-operator/") && chart.endsWith("/chart/values.yaml")) {
            // 平台关闭两个 pruner。其余组件由 Operator 下发，运行时镜像与 Helm 和同步脚本共用一份清单。
            Map<String, String> runtime = YAML.readValue(Files.readString(file.resolveSibling("harbor-images.json")),
                    new TypeReference<Map<String, String>>() { });
            Set<String> images = new LinkedHashSet<>(ChartImagePins.images(file.getParent()));
            images.addAll(runtime.values());
            return images;
        }
        if (chart.startsWith("components/gpu-operator/")) {
            // GPUCluster 的 repository 是前缀，driver.version 还会在运行时追加 OS。
            // 整卡清单已包含随附 NFD 的完整版本，避免对子 chart 再列一次无标签仓库。
            if (!chart.endsWith("/chart/values.yaml")) {
                return Set.of();
            }
            Path manifest = file.getParent().resolveSibling("harbor-images.json");
            Map<String, Map<String, String>> groups = YAML.readValue(Files.readString(manifest),
                    new TypeReference<Map<String, Map<String, String>>>() { });
            Set<String> images = new LinkedHashSet<>();
            groups.values().forEach(group -> images.addAll(group.keySet()));
            return images;
        }
        String content = Files.readString(file);
        if (content.isBlank()) {
            return Set.of();
        }
        Map<String, Object> values = YAML.readValue(content, new TypeReference<Map<String, Object>>() { });
        Set<String> images = new LinkedHashSet<>(ImageCatalog.collect(values));
        if (chart.startsWith("components/longhorn/")) {
            images.add(LonghornPlan.PROBE_IMAGE);
        }
        images.addAll(ChartImagePins.images(file.getParent()));
        return images;
    }

    /** 汇总组件 Chart 使用的镜像清单。 */
    public List<ImageListItemDTO> list(String host, String project) {
        Path root = charts.root();
        if (!Files.isDirectory(root)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "内置 chart 目录不存在，请检查服务端配置");
        }
        List<ImageListItemDTO> out = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            files.filter(p -> "values.yaml".equals(p.getFileName().toString()))
                    .filter(p -> p.toString().replace('\\', '/').contains("/chart/"))
                    .sorted()
                    .forEach(file -> {
                        String chart = root.relativize(file).toString().replace('\\', '/');
                        if (chart.contains("/harbor/")) {
                            return;   // Harbor 的镜像永远走官方
                        }
                        try {
                            for (String image : upstreamImages(file, chart)) {
                                String mirrored = host == null || host.isBlank()
                                        ? image
                                        : ImageReference.parse(image).mirror(host, project);
                                out.add(new ImageListItemDTO(chart, image, mirrored));
                            }
                        } catch (Exception failure) {
                            // 只记录内置清单相对位置。配置、镜像地址及解析器原始错误均可能含凭据。
                            log.warn("读取 Chart 镜像清单失败，已跳过 {}，异常类型 {}",
                                    chart, failure.getClass().getSimpleName());
                        }
                    });
        } catch (IOException e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "遍历内置 chart 失败，请检查目录及读取权限", e);
        }
        return out;
    }
}
