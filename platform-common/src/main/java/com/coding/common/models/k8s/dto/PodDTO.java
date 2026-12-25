package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.k8s.BaseResources;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.util.List;

/**
 * Pod DTO（只读列表 + 删除；Pod 不支持平台侧创建/更新）
 */
@Schema(description = "Pod 的配置与运行状态")
@Data
@EqualsAndHashCode(callSuper = true)
public class PodDTO extends BaseResources {
    @Schema(description = "Pod 唯一标识")
    private String uid;
    /** 仅单 Pod 详情按引用读取，不在列表中展开。 */
    @Schema(description = "Pod 引用的资源申领，仅详情查询展开")
    private List<DraView.Claim> resourceClaims;

    /** Running / Pending / Succeeded / Failed / Unknown */
    @Schema(description = "运行阶段（Running / Pending / Succeeded / Failed / Unknown）")
    private String phase;

    @Schema(description = "节点名称")
    private String nodeName;

    @Schema(description = "Pod IP 地址")
    private String podIp;

    /** ServiceAccount 名称（spec.serviceAccountName，缺省 default） */
    @Schema(description = "ServiceAccount 名称（spec.serviceAccountName，缺省 default）")
    private String serviceAccountName;

    @Schema(description = "宿主机 IP 地址")
    private String hostIp;

    /** 容器重启次数合计 */
    @Schema(description = "容器重启次数合计")
    private Integer restarts;

    /** 容器名列表 */
    @Schema(description = "容器名列表")
    private List<String> containers;

    /** 容器详情（spec + status 合并，供详情页展示；常规容器在前、初始化容器在后） */
    @Schema(description = "容器详情（spec + status 合并，供详情页展示；常规容器在前、初始化容器在后）")
    private List<PodContainerDTO> containerDetails;

    /** 状态原因（非就绪/失败时的说明，来自 pod.status.conditions + 容器 waiting/terminated；健康时为空） */
    @Schema(description = "状态原因（非就绪/失败时的说明，来自 pod.status.conditions + 容器 waiting/terminated；健康时为空）")
    private String statusReason;

    /** 创建时间（仅查询返回，ISO-8601 字符串） */
    @Schema(description = "创建时间（仅查询返回，ISO-8601 字符串）")
    private String creationTime;

    /** 返回该资源在平台 API 中的路径。 */
    @Override
    public String getApiPath() {
        return "/pods";
    }

}
