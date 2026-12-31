package com.coding.platformapi.services;

import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.platformapi.models.AppExecutionLogView;
import org.springframework.stereotype.Service;

import java.util.List;

/** 发布过程日志的读：先过应用归属校验。 */
@Service
public class AppExecutionLogService {

    private final PlatformApplicationMapper apps;
    private final AppExecutionJournal journal;

    public AppExecutionLogService(PlatformApplicationMapper apps, AppExecutionJournal journal) {
        this.apps = apps;
        this.journal = journal;
    }

    /**
     * 读取应用执行过程的日志记录。
     *
     * @param appId 应用标识
     * @param releaseNo 要查询的发布号，未指定时返回空列表
     * @param tenantId 租户标识
     */
    public List<AppExecutionLogView> list(String appId, Integer releaseNo, String tenantId) {
        AppGuard.require(apps, appId, tenantId);
        // 未指定发布号时返回空列表，不自动选择最新发布。应用访问校验仍然执行。
        if (releaseNo == null) {
            return List.of();
        }
        return journal.list(appId, releaseNo).stream()
                .map(l -> new AppExecutionLogView(l.getId(), l.getStage(), l.getLevel(), l.getMessage(), l.getCreatedAt()))
                .toList();
    }
}
