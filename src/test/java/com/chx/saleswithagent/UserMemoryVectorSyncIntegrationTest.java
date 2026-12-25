package com.chx.saleswithagent;

import com.chx.saleswithagent.DTO.UserMemorySaveRequest;
import com.chx.saleswithagent.Repository.UserMemoryRepository;
import com.chx.saleswithagent.Service.UserMemoryService;
import com.chx.saleswithagent.VO.UserMemoryVO;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P2 语义记忆向量同步的 MySQL 状态机：PENDING → SYNCING → FAILED/退避 → SYNCING → SYNCED。 */
@SpringBootTest
@Transactional
class UserMemoryVectorSyncIntegrationTest {

    private static final long USER_ID = 900001L;

    @Resource
    private UserMemoryService memoryService;
    @Resource
    private UserMemoryRepository memoryRepository;
    @Resource
    private JdbcTemplate jdbc;

    @Test
    void pendingMemoryCanBeClaimedRetriedAndMarkedSynced() {
        String source = "vector-retry-" + System.nanoTime();
        UserMemorySaveRequest request = new UserMemorySaveRequest();
        request.setMemoryType("conversation_summary");
        request.setContent("用户偏好中度烘焙咖啡豆，用于长期推荐。");
        request.setSourceId(source);
        UserMemoryVO memory = memoryService.saveMemory(USER_ID, request);
        assertNotNull(memory.getId());
        assertEquals("PENDING", memory.getVectorStatus());

        assertTrue(memoryRepository.claimVectorSync(memory.getId()));
        assertFalse(memoryRepository.claimVectorSync(memory.getId()), "同一行不能被并发重复领取");
        memoryRepository.markVectorFailed(memory.getId(), "milvus down", 60);
        assertEquals("FAILED", jdbc.queryForObject(
                "SELECT vector_status FROM user_memory WHERE id = ?", String.class, memory.getId()));
        assertTrue(memoryRepository.findVectorSyncCandidates(100).stream()
                .noneMatch(c -> c.id() == memory.getId()), "退避时间内不应被扫描");

        jdbc.update("UPDATE user_memory SET vector_next_retry_at = DATE_SUB(NOW(3), INTERVAL 1 SECOND) " +
                "WHERE id = ?", memory.getId());
        assertTrue(memoryRepository.claimVectorSync(memory.getId()));
        assertTrue(memoryService.markVectorSynced(USER_ID, memory.getId()));
        assertEquals("SYNCED", jdbc.queryForObject(
                "SELECT vector_status FROM user_memory WHERE id = ?", String.class, memory.getId()));
        assertTrue(memoryService.markVectorSynced(USER_ID, memory.getId()), "回调/重试标记成功后应幂等");
        assertFalse(memoryService.resolveMemories(USER_ID, java.util.List.of(memory.getId())).isEmpty());
    }
}
