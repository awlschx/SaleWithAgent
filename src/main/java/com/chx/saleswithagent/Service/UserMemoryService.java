package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.DTO.UserMemorySaveRequest;
import com.chx.saleswithagent.VO.UserMemoryVO;

import java.util.List;

public interface UserMemoryService {
    /** 保存一条来自 Python 的语义记忆摘要元数据（按 sourceId 幂等）。 */
    UserMemoryVO saveMemory(long userId, UserMemorySaveRequest request);

    /** 校验 Milvus 召回 id 是否仍属于当前用户且 ACTIVE；返回权威内容。 */
    List<UserMemoryVO> resolveMemories(long userId, List<Long> ids);

    /** Python 内联向量写入成功后回调：标记权威记录的向量同步状态（按用户隔离）。 */
    boolean markVectorSynced(long userId, long memoryId);
}
