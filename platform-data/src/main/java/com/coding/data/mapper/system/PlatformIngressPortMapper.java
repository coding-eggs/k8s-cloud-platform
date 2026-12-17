package com.coding.data.mapper.system;

import com.coding.data.models.system.GpuAdmissionMember;
import com.coding.data.models.system.PlatformIngressPort;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.Date;
import java.util.List;

/** 应用网关端口池分配（表 platform_ingress_port）。 */
@Repository
public interface PlatformIngressPortMapper {

    List<GpuAdmissionMember> activeGpuAdmissions();

    List<String> lockGpuMembers();

    int moveGpuIngress(@Param("oldId") long oldId, @Param("newId") long newId, @Param("port") int port,
                       @Param("state") String state);

    int completeGpuMove(@Param("target") String target, @Param("id") long id, @Param("port") int port);

    List<GpuAdmissionMember> gpuIngressCandidates(@Param("management") String management,
            @Param("namespace") String namespace, @Param("service") String service);

    PlatformIngressPort lockGpuIngress(@Param("id") long id);

    int insertGpuMember(@Param("target") String target, @Param("id") long id, @Param("ips") String ips);

    int updateGpuSources(@Param("target") String target, @Param("id") long id, @Param("ips") String ips);

    int deleteGpuMember(@Param("target") String target, @Param("id") long id);

    int countLegacyGpuAdmissions();

    /** 某集群的全部行（含 RELEASED，冷却期判定要用） */
    List<PlatformIngressPort> selectByCluster(@Param("clusterId") String clusterId);

    PlatformIngressPort selectActiveByService(@Param("appId") String appId, @Param("serviceKey") String serviceKey);

    List<PlatformIngressPort> selectActiveByNamespace(@Param("clusterId") String clusterId,
                                                      @Param("namespace") String namespace);

    List<PlatformIngressPort> selectActiveByApp(@Param("appId") String appId);

    /** 端口被别人抢先时抛 DuplicateKeyException（uk_ingress_port） */
    int insert(PlatformIngressPort record);

    /**
     * 复用一条 RELEASED 行：条件 status=RELEASED 且 released_at &lt; cooldownCutoff；
     * 返回 0 = 期间被别人复用了（调用方换下一个端口）。
     */
    int reactivate(PlatformIngressPort record);

    /** 发布时更新协议，仅更新仍由该服务持有的端口。 */
    int updateProtocol(PlatformIngressPort record);

    int releaseService(@Param("appId") String appId, @Param("serviceKey") String serviceKey, @Param("now") Date now);

    int releaseApp(@Param("appId") String appId, @Param("now") Date now);

    int claimGpuSync(@Param("target") String target, @Param("owner") String owner);
    int releaseGpuSync(@Param("target") String target, @Param("owner") String owner);

    int markGpuPolicy(@Param("id") long id, @Param("valid") boolean valid);
    int revokeGpuMember(@Param("target") String target, @Param("id") long id);
    boolean gpuPolicyCurrent(@Param("target") String target, @Param("id") long id,
                             @Param("port") int port, @Param("seconds") int seconds);

    @org.apache.ibatis.annotations.Select("""
        select namespace_name from platform_gpu_quota_policy
        where cluster_id=#{target} and revision>0
          and json_search(desired_json,'one','ADMISSION',null,'$.rows[*].mode') is not null
        order by namespace_name limit 10
        """)
    List<String> gpuAdmissionNamespaces(@Param("target") String target);

    @org.apache.ibatis.annotations.Update("""
        update platform_gpu_admission_member set sync_state='PENDING'
        where target_id=#{target} and ingress_id=#{id} and node_port=#{port} and sync_owner=#{owner}
          and revoking=0 and sync_state='ACTIVE' and sync_until > current_timestamp(3)
        """)
    int beginGpuRepair(@Param("target") String target, @Param("id") long id, @Param("port") int port, @Param("owner") String owner);
}
