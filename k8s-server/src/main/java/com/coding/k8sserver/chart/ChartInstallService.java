package com.coding.k8sserver.chart;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.*;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import com.coding.k8sserver.helm.HelmValuesFile;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * chart 应用编排（spec §4）。只做"事实与边界"：
 * 拉取 → 渲染 → 静态检查 → 执行 → 用 helm get manifest 复核实际落盘内容。
 * 目录、权限、租户归属判定都在 platform-api。
 */
@Slf4j
@Service
public class ChartInstallService {

    private final HelmRunner helm;
    private final ChartFetcher fetcher;
    private final ClusterScopeIndex scopes;
    private final KubernetesClientFactory clients;

    public ChartInstallService(HelmRunner helm, ChartFetcher fetcher,
                               ClusterScopeIndex scopes, KubernetesClientFactory clients) {
        this.helm = helm;
        this.fetcher = fetcher;
        this.scopes = scopes;
        this.clients = clients;
    }

    /** 读取 Helm Chart 元数据和配置。 */
    public ChartInspectResultDTO inspect(ChartInspectRequestDTO req) {
        ChartFetcher.FetchedChart chart = fetcher.fetch(toRef(req.getChart()));
        // 本次操作持有下载的 Chart 文件，即使安装或预览失败也要释放。
        try {
            ChartInspectResultDTO out = new ChartInspectResultDTO();
            out.setDigest(chart.digest());
            HelmResult values = helm.showValues(chart.tgz());
            out.setDefaultValues(values.ok() ? values.output() : "");
            return out;
        } finally {
            deleteQuietly(chart.tgz());
        }
    }

    /** 预览 Helm Chart 部署内容。 */
    public ChartPreviewResultDTO preview(ChartPreviewRequestDTO req) {
        String kubeconfig = clients.adminKubeconfig(req.getClusterId());
        ChartFetcher.FetchedChart chart = fetcher.fetch(toRef(req.getChart()));
        Path values = null;
        // 下载成功后就持有 Chart 文件，写 values 失败时也要回收下载文件。
        try {
            values = writeValues(req.getValues());
            HelmResult rendered = helm.render(kubeconfig, chart.tgz(), values, req.getNamespace());
            if (!rendered.ok()) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "渲染失败：" + rendered.output());
            }
            List<Violation> violations = ManifestInspector.inspect(
                    rendered.output(), req.getNamespace(), req.isStrict(), scopes.forCluster(req.getClusterId()));
            ChartPreviewResultDTO out = new ChartPreviewResultDTO();
            out.setManifest(rendered.output());
            out.setViolations(toDtos(violations));
            out.setObjects(ChartObjects.scan(rendered.output()));
            return out;
        } finally {
            HelmValuesFile.delete(values);
            deleteQuietly(chart.tgz());
        }
    }

    /** 执行 Helm Chart 部署。 */
    public ChartApplyResultDTO apply(ChartApplyRequestDTO req) {
        String kubeconfig = clients.adminKubeconfig(req.getClusterId());
        ChartFetcher.FetchedChart chart = fetcher.fetch(toRef(req.getChart()));
        Path values = null;
        // 下载成功后就持有 Chart 文件，写 values 失败时也要回收下载文件。
        try {
            values = writeValues(req.getValues());
            HelmResult rendered = helm.render(kubeconfig, chart.tgz(), values, req.getNamespace(),
                    req.isUpgrade());
            if (!rendered.ok()) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "渲染失败：" + rendered.output());
            }
            ScopeResolver resolver = scopes.forCluster(req.getClusterId());
            List<Violation> pre = ManifestInspector.inspect(
                    rendered.output(), req.getNamespace(), req.isStrict(), resolver);
            Violation blocking = pre.stream().filter(Violation::blocking).findFirst().orElse(null);
            if (blocking != null) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        blocking.type() + "：" + blocking.message());
            }
            HelmRunner.InstallOptions options = req.isStrict()
                    ? new HelmRunner.InstallOptions(true, true, req.getLabels())
                    : new HelmRunner.InstallOptions(false, false, req.getLabels());
            HelmResult applied = helm.apply(kubeconfig, chart.tgz(), values,
                    req.getReleaseName(), req.getNamespace(), options);

            ChartApplyResultDTO out = new ChartApplyResultDTO();
            out.setSuccess(applied.ok());
            out.setMessage(applied.output());
            out.setLogTail(applied.output());
            if (applied.ok()) {
                // 第三道闸：以实际落盘的 manifest 为准
                HelmResult actual = helm.manifest(kubeconfig, req.getReleaseName(), req.getNamespace());
                List<Violation> post = actual.ok()
                        ? ManifestInspector.inspect(actual.output(), req.getNamespace(), req.isStrict(), resolver)
                        : List.of();
                out.setViolations(toDtos(post));
            }
            return out;
        } finally {
            HelmValuesFile.delete(values);
            deleteQuietly(chart.tgz());
        }
    }

    /** 卸载 Helm Release。 */
    public boolean uninstall(ChartUninstallRequestDTO req) {
        String kubeconfig = clients.adminKubeconfig(req.getClusterId());
        return helm.uninstall(kubeconfig, req.getReleaseName(), req.getNamespace()).ok();
    }

    private ChartFetcher.ChartRef toRef(ChartRefDTO dto) {
        if (dto == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少 chart 引用");
        }
        return new ChartFetcher.ChartRef(dto.getSource(), dto.getRef(), dto.getChartName(),
                dto.getVersion(), dto.getDigest(), dto.getUsername(), dto.getPassword());
    }

    private static Path writeValues(String values) {
        try {
            return HelmValuesFile.write("values-", values == null || values.isBlank() ? "{}\n" : values);
        } catch (IOException e) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "写入 values 失败：" + e.getMessage());
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException | SecurityException failure) {
            // 清理失败不能覆盖检查或安装结果，异常正文可能包含本地临时路径。
            log.warn("清理临时 Chart 包失败，异常类型 {}", failure.getClass().getSimpleName());
        }
    }

    private static List<ChartViolationDTO> toDtos(List<Violation> violations) {
        List<ChartViolationDTO> out = new ArrayList<>();
        for (Violation v : violations) {
            ChartViolationDTO dto = new ChartViolationDTO();
            dto.setSeverity(v.severity());
            dto.setType(v.type());
            dto.setObject(v.object());
            dto.setMessage(v.message());
            out.add(dto);
        }
        return out;
    }
}
