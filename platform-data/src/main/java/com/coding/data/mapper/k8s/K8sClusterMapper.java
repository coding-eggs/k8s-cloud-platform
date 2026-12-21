package com.coding.data.mapper.k8s;

import com.coding.data.models.k8s.K8sCluster;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface K8sClusterMapper {
    int deleteByPrimaryKey(String clusterId);

    int insert(K8sCluster record);

    int insertSelective(K8sCluster record);

    K8sCluster selectByPrimaryKey(@Param("clusterId") String clusterId);

    K8sCluster selectConnectionState(@Param("clusterId") String clusterId);

    K8sCluster lockProbedVersions(@Param("clusterId") String clusterId);

    int saveProbedVersions(@Param("clusterId") String clusterId, @Param("revision") long revision,
                           @Param("snapshot") String snapshot);

    int updateByPrimaryKeySelective(K8sCluster record);

    int updateByPrimaryKey(K8sCluster record);

    /** 调度策略只读开关，避免读取 kubeconfig。集群不存在或已删除时返回 null。 */
    Boolean selectAllowTenantControlPlaneScheduling(@Param("clusterId") String clusterId);

    List<K8sCluster> listAll();

    /** 仅读取管理集群标识，不加载其他集群凭据。 */
    @org.apache.ibatis.annotations.Select("select cluster_id from k8s_cluster where cluster_role='MANAGEMENT' and deleted_at is null and enabled=1")
    String activeManagementId();

    /** 某画像的集群数量（创建/编辑时保证 MANAGEMENT 全局唯一） */
    int countByRole(@Param("clusterRole") String clusterRole);

    boolean hasOverlappingMetricName(@Param("clusterId") String clusterId, @Param("clusterName") String clusterName,
                                     @Param("windowStart") java.util.Date windowStart);

    /** 集群生命周期和首次准入登记共用的锁。仅限事务内使用。 */
    @org.apache.ibatis.annotations.Select("select cluster_id from k8s_cluster where cluster_id=#{id} for update")
    String lockLifecycle(@Param("id") String id);

    @org.apache.ibatis.annotations.Select("""
        select cluster_id from k8s_cluster
        where cluster_id in (#{management},#{target}) and deleted_at is null and enabled=1
          and (cluster_id != #{management} or cluster_role='MANAGEMENT')
          and (cluster_id != #{target} or allow_tenant_control_plane_scheduling=0)
        order by cluster_id for update
        """)
    List<String> lockAdmissionClusters(@Param("management") String management, @Param("target") String target);
}
