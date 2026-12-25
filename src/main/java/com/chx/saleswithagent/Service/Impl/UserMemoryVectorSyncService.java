package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Agent.AgentService.SemanticMemoryClient;
import com.chx.saleswithagent.Repository.UserMemoryRepository;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 语义记忆向量同步重试器。
 *
 * <p>MySQL user_memory 是权威；Python 后台摘要写入是 best-effort。元数据落库后若：
 * 进程崩溃、embedding 超时、Milvus 不可用、Java 回调丢失，记录会停留在 PENDING/FAILED。
 * 本任务周期性扫描（带原子领取 + SYNCING 过期回收 + 指数退避）并调用 Python 修正向量，
 * 成功后标记 SYNCED；不会因为一次 LLM/向量失败永久丢失用户长期记忆。
 */
@Component
@Slf4j
public class UserMemoryVectorSyncService {

    @Resource
    private UserMemoryRepository memoryRepository;
    @Resource
    private SemanticMemoryClient semanticMemoryClient;
    @Resource
    private MeterRegistry meterRegistry;

    @Value("${app.memory.vector-sync.enabled:true}")
    private boolean enabled = true;
    @Value("${app.memory.vector-sync.batch-size:20}")
    private int batchSize = 20;

    @Scheduled(fixedDelayString = "${app.memory.vector-sync.scan-ms:15000}",
            initialDelayString = "${app.memory.vector-sync.initial-delay-ms:30000}")
    public void scheduledSync() {
        if (!enabled) {
            return;
        }
        try {
            int count = syncOnce();
            if (count > 0) {
                log.info("语义记忆向量重试本轮处理 {} 条", count);
            }
        } catch (Exception e) {
            log.error("语义记忆向量重试扫描失败", e);
        }
    }

    /** 同步执行一次（测试/管理排障可调用），返回本轮成功补齐数量。 */
    public int syncOnce() {
        List<UserMemoryRepository.VectorSyncCandidate> candidates =
                memoryRepository.findVectorSyncCandidates(batchSize);
        int synced = 0;
        for (UserMemoryRepository.VectorSyncCandidate candidate : candidates) {
            if (!memoryRepository.claimVectorSync(candidate.id())) {
                continue;
            }
            SemanticMemoryClient.VectorSyncResult result = semanticMemoryClient.syncMemoryVector(
                    candidate.id(), candidate.userId(), candidate.memoryType(),
                    candidate.content(), candidate.sourceId());
            if (result.ok()) {
                memoryRepository.markVectorSynced(candidate.userId(), candidate.id());
                synced++;
                meterRegistry.counter("profile.semantic.memory.vector_retry", "outcome", "synced").increment();
                log.info("语义记忆向量补齐成功 memoryId={} userId={}", candidate.id(), candidate.userId());
            } else {
                int nextAttempt = candidate.attempts() + 1;
                int delay = backoffSeconds(nextAttempt);
                memoryRepository.markVectorFailed(candidate.id(), result.error(), delay);
                meterRegistry.counter("profile.semantic.memory.vector_retry", "outcome", "failed").increment();
                log.warn("语义记忆向量补齐失败，稍后重试 memoryId={} attempt={} delay={}s error={}",
                        candidate.id(), nextAttempt, delay, result.error());
            }
        }
        return synced;
    }

    /** 5s、10s、20s… 上限 300s */
    private int backoffSeconds(int attempt) {
        return Math.min(300, 5 * (1 << Math.min(Math.max(attempt - 1, 0), 6)));
    }
}
