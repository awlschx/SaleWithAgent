package com.chx.saleswithagent;

import com.chx.saleswithagent.Agent.AgentService.SemanticMemoryClient;
import com.chx.saleswithagent.Repository.UserMemoryRepository;
import com.chx.saleswithagent.Service.Impl.UserMemoryVectorSyncService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** P2 语义记忆向量同步可靠重试：失败写 FAILED+退避，后续成功标记 SYNCED；租约由原子 claim 控制。 */
class UserMemoryVectorSyncTest {

    @Test
    void failedVectorSyncIsRetriedAndMarkedSynced() {
        UserMemoryRepository repo = mock(UserMemoryRepository.class);
        SemanticMemoryClient client = mock(SemanticMemoryClient.class);
        UserMemoryVectorSyncService service = new UserMemoryVectorSyncService();
        ReflectionTestUtils.setField(service, "memoryRepository", repo);
        ReflectionTestUtils.setField(service, "semanticMemoryClient", client);
        ReflectionTestUtils.setField(service, "meterRegistry", new SimpleMeterRegistry());
        ReflectionTestUtils.setField(service, "batchSize", 20);
        ReflectionTestUtils.setField(service, "enabled", true);

        var candidate = new UserMemoryRepository.VectorSyncCandidate(
                11L, 9001L, "conversation_summary", "用户偏好中度烘焙咖啡豆", "conversation:7:turn:1", 0);
        when(repo.findVectorSyncCandidates(20)).thenReturn(List.of(candidate));
        when(repo.claimVectorSync(11L)).thenReturn(true);
        when(client.syncMemoryVector(11L, 9001L, "conversation_summary",
                "用户偏好中度烘焙咖啡豆", "conversation:7:turn:1"))
                .thenReturn(new SemanticMemoryClient.VectorSyncResult(false, "python vector-sync error=ConnectException"));

        assertEquals(0, service.syncOnce());
        verify(repo).markVectorFailed(eq(11L), eq("python vector-sync error=ConnectException"), anyInt());

        // 下一次重试成功：标记 SYNCED（幂等 upsert 由 Python 侧保证）
        when(client.syncMemoryVector(11L, 9001L, "conversation_summary",
                "用户偏好中度烘焙咖啡豆", "conversation:7:turn:1"))
                .thenReturn(new SemanticMemoryClient.VectorSyncResult(true, null));
        assertEquals(1, service.syncOnce());
        verify(repo).markVectorSynced(9001L, 11L);
    }
}
