package com.coding.data.mapper.auth;

import com.coding.data.models.auth.NamespaceRequest;
import org.apache.ibatis.annotations.Param;
import java.util.List;

public interface NamespaceRequestMapper {
    record RecoveryRow(String id, String tenantId, String tenantName, String clusterId, String clusterName,
                       String namespace, Long expiresAt, String lifecycle, String lifecycleError, Long lifecycleAttemptAt, boolean requested) {}

    List<RecoveryRow> recoveryQueue();

    record ClusterChoice(String clusterId, String clusterName) {}

    List<ClusterChoice> clusterChoices();

    List<com.coding.data.models.auth.PlatformTenantNamespace> soon(@Param("tenant") String tenant);

    int deliver(@Param("allocation") String allocation, @Param("until") long until, @Param("days") int days, @Param("user") String user);

    String lockEnabledCluster(String id);

    String openInProgress(@Param("clusterId") String clusterId, @Param("namespace") String namespace);

    int insert(NamespaceRequest row);

    List<NamespaceRequest> mine(@Param("tenantId") String tenantId, @Param("actor") String actor);

    List<NamespaceRequest> list(String tenantId);

    List<NamespaceRequest> reviewQueue(@Param("pendingOnly") boolean pendingOnly);

    String submitted(String id);

    NamespaceRequest findForComparison(String id);

    NamespaceRequest lock(String id);

    int reviewed(NamespaceRequest row);
}
