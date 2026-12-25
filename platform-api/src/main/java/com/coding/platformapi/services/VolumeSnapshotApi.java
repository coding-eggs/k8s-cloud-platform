package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.VolumeSnapshotClassOptionsDTO;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/** 快照 API 可以由不同 CSI 共用。读取只要求对应资源，创建和恢复要求三种资源齐全。 */
enum VolumeSnapshotApi {
    SNAPSHOT("volumesnapshots", "VolumeSnapshot"),
    CLASS("volumesnapshotclasses", "VolumeSnapshotClass"),
    CONTENT("volumesnapshotcontents", "VolumeSnapshotContent");

    private static final String NO_API = "当前集群未提供卷快照 API（snapshot.storage.k8s.io/v1），"
            + "请安装卷快照 CRD 和 snapshot-controller，可使用集群组件中的 NFS CSI 驱动。";
    private final String resource;
    private final String kind;

    VolumeSnapshotApi(String resource, String kind) {
        this.resource = resource;
        this.kind = kind;
    }

    /** 发现结果为 null 表示状态未确认，空列表则由 require 按缺少快照 API 处理。 */
    boolean served(List<String> resources) {
        if (resources == null) {
            throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED,
                    "暂时无法确认卷快照 API 状态，请刷新重试");
        }
        return resources.contains(resource);
    }

    void require(List<String> resources) {
        if (!served(resources)) {
            throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED,
                    resources.isEmpty() ? NO_API : missing(kind));
        }
    }

    /** 旧版快照类探测只返回 crdInstalled，滚动升级期间沿用原有判断。 */
    static String writeIssue(VolumeSnapshotClassOptionsDTO options) {
        List<String> resources = options.getServedResources();
        if (resources == null) {
            return options.isCrdInstalled() ? null : NO_API;
        }
        if (resources.isEmpty()) {
            return NO_API;
        }
        String missing = Arrays.stream(values())
                .filter(api -> !api.served(resources) || (api == CLASS && !options.isCrdInstalled()))
                .map(api -> api.kind).collect(Collectors.joining("、"));
        return missing.isEmpty() ? null : missing(missing);
    }

    private static String missing(String kinds) {
        return "当前集群未提供 " + kinds + " 的 v1 API，请检查卷快照 CRD 是否已安装并启用 v1 版本。";
    }

    static void requireWrite(VolumeSnapshotClassOptionsDTO options) {
        String issue = writeIssue(options);
        if (issue != null) {
            throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED, issue);
        }
    }
}
