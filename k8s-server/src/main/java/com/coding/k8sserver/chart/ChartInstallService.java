package com.coding.k8sserver.chart;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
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
        // 读取默认配置前先校验下载包，返回的摘要和默认值来自同一份文件。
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
        // 预览使用请求指定版本的 Chart，若附带摘要则下载时一并核对。
        ChartFetcher.FetchedChart chart = fetcher.fetch(toRef(req.getChart()));
        Path values = null;
        // 下载成功后就持有 Chart 文件，写 values 失败时也要回收下载文件。
        try {
            values = writeValues(req.getValues());
            HelmResult rendered = helm.render(kubeconfig, chart.tgz(), values, req.getNamespace());
            if (!rendered.ok()) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "渲染失败，请检查 chart 和 values 配置");
            }
            // 按目标集群识别资源作用域，预览将违规项和渲染结果一并返回。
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
        // 安装前重新拉取并校验本次指定的 Chart，预检和安装共用这一份文件。
        ChartFetcher.FetchedChart chart = fetcher.fetch(toRef(req.getChart()));
        Path values = null;
        // 下载成功后就持有 Chart 文件，写 values 失败时也要回收下载文件。
        try {
            values = writeValues(req.getValues());
            // 按安装或升级模式渲染，预检使用与本次申请一致的命名空间和参数。
            HelmResult rendered = helm.render(kubeconfig, chart.tgz(), values, req.getNamespace(),
                    req.isUpgrade());
            if (!rendered.ok()) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "渲染失败，请检查 chart 和 values 配置");
            }
            ScopeResolver resolver = scopes.forCluster(req.getClusterId());
            // 结合目标集群的资源作用域检查清单，遇到阻断项就不调用 Helm 安装。
            List<Violation> pre = ManifestInspector.inspect(
                    rendered.output(), req.getNamespace(), req.isStrict(), resolver);
            Violation blocking = pre.stream().filter(Violation::blocking).findFirst().orElse(null);
            if (blocking != null) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        blocking.type() + "：" + blocking.message());
            }
            // 严格模式下同时跳过 CRD 安装和 Helm 钩子。
            HelmRunner.InstallOptions options = req.isStrict()
                    ? new HelmRunner.InstallOptions(true, true, req.getLabels())
                    : new HelmRunner.InstallOptions(false, false, req.getLabels());
            HelmResult applied = helm.apply(kubeconfig, chart.tgz(), values,
                    req.getReleaseName(), req.getNamespace(), options);

            ChartApplyResultDTO out = new ChartApplyResultDTO();
            out.setSuccess(applied.ok());
            // 失败输出可能带有模板内容，同一安全提示同时用于操作摘要和明细。
            String message = applied.ok() ? applied.output() : applied.failureMessage("Chart 安装失败");
            out.setMessage(message);
            out.setLogTail(message);
            if (applied.ok()) {
                // 安装成功后读取 Helm 记录的发布清单，按预检时的规则复核。
                HelmResult actual = helm.manifest(kubeconfig, req.getReleaseName(), req.getNamespace());
                // 实际清单读取失败时没有复核明细，保留前面记录的 Helm 执行结果。
                List<Violation> post = actual.ok()
                        ? ManifestInspector.inspect(actual.output(), req.getNamespace(), req.isStrict(), resolver)
                        : List.of();
                // 安装后发现的违规项只随结果返回，不在这里回滚发布。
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
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "写入临时 values 文件失败，请检查服务端存储空间及写入权限", e);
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
