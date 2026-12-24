package com.coding.data.mapper.system;

import com.coding.data.models.system.WorkerRegistration;
import org.springframework.stereotype.Repository;
import java.util.List;

@Repository
public interface WorkerExpansionMapper {
    void addJob(WorkerRegistration job);

    void addHost(WorkerRegistration worker);

    List<WorkerRegistration> history(String clusterId);

    List<WorkerRegistration> workers(String jobId);

    WorkerRegistration lockJob(String jobId);

    List<String> due(long before);

    void updateHost(WorkerRegistration worker);

    void checked(WorkerRegistration job);
}
