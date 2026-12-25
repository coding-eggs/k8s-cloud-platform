package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.mapper.system.PlatformPipelineRunLogMapper;
import com.coding.data.mapper.system.PlatformPipelineRunMapper;
import com.coding.data.models.system.PlatformPipelineRun;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 写入流水线重试记录并清理运行历史及关联日志。 */
@Service
@RequiredArgsConstructor
public class PipelineRunRecordWriter {
    private final PlatformPipelineRunMapper runs;
    private final PlatformPipelineRunLogMapper logs;

    /** 父记录的行锁由删除和重试共用，子记录提交后才允许删除父记录。 */
    @Transactional
    public void insertRetry(String parentName, PlatformPipelineRun child) {
        PlatformPipelineRun parent = runs.lockForArchive(parentName);
        // 按运行名锁定后再核对父记录 ID，避免把重试关联到同名的另一条记录。
        if (parent == null || !child.getParentRunId().equals(parent.getId())) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST, "重试来源已删除：" + parentName);
        }
        runs.insert(child);
    }

    /** 清理流水线运行记录与关联日志。 */
    @Transactional
    public boolean deleteHistory(String id) {
        logs.deleteByRunId(id);
        return runs.deleteById(id) == 1;
    }
}
