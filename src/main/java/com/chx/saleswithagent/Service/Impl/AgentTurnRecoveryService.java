package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Agent.PythonAgentStream;
import com.chx.saleswithagent.Common.TraceContext;
import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Repository.AgentWriteRepository;
import com.chx.saleswithagent.Repository.SupportRepository;
import com.chx.saleswithagent.VO.MessageVO;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.OutputStream;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 客服轮次任务恢复器。
 *
 * <p>解决“用户消息已落库、Agent 执行中进程崩溃/重启，消息永久 AWAITING_REPLY”的问题：
 * <ul>
 *   <li>任务在 {@link SupportRepository#beginTurn} 内与用户消息同事务创建并领取租约；</li>
 *   <li>本服务定时扫描租约过期的 PROCESSING 任务和超时的 PENDING 任务，用新的 fencing token 领取；</li>
 *   <li>普通读/查询轮次复用流式 Agent 通道重放；租约续期由 PythonAgentStream 负责；</li>
 *   <li>已进入写操作阶段（write_started）的轮次不盲目重放：查询 Java {@code agent_write_requests}
 *       真实结果后写入“需人工核对”回复并置 NEEDS_REVIEW，防止重复退款/改单；</li>
 *   <li>同一会话的新消息由 {@code beginTurn} 的行锁 + 活动任务检查直接拒绝，保证不同会话并行、同会话串行。</li>
 * </ul>
 */
@Component
@Slf4j
public class AgentTurnRecoveryService {

    private static final AtomicInteger THREAD_SEQ = new AtomicInteger();

    @Resource
    private SupportRepository supportRepository;
    @Resource
    private PythonAgentStream pythonAgentStream;
    @Resource
    private AgentWriteRepository agentWriteRepository;
    @Resource
    private MeterRegistry meterRegistry;

    @Value("${app.support.task.recovery-enabled:true}")
    private boolean enabled = true;
    @Value("${app.support.task.recovery-batch-size:20}")
    private int batchSize = 20;
    @Value("${app.support.task.pending-grace-seconds:20}")
    private int pendingGraceSeconds = 20;
    @Value("${app.support.task.recovery-max-attempts:5}")
    private int maxAttempts = 5;
    @Value("${app.support.task.recovery-threads:2}")
    private int threads = 2;

    private ExecutorService executor;

    @PostConstruct
    void init() {
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "support-task-recovery-" + THREAD_SEQ.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        executor = Executors.newFixedThreadPool(Math.max(1, Math.min(threads, 8)), factory);
    }

    @PreDestroy
    void shutdown() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    @Scheduled(fixedDelayString = "${app.support.task.recovery-scan-ms:15000}",
            initialDelayString = "${app.support.task.recovery-initial-delay-ms:30000}")
    public void scanAndRecover() {
        if (!enabled) {
            return;
        }
        List<SupportRepository.AgentTurnTask> tasks;
        try {
            tasks = supportRepository.findRecoverableTasks(batchSize, pendingGraceSeconds);
        } catch (Exception e) {
            log.error("客服任务扫描失败", e);
            return;
        }
        for (SupportRepository.AgentTurnTask candidate : tasks) {
            try {
                String token = supportRepository.claimRecoverableTask(candidate.id(), pendingGraceSeconds);
                if (token == null) {
                    continue;
                }
                meterRegistry.counter("support.task.recovery", "outcome", "claimed").increment();
                executor.submit(() -> recoverTask(candidate.id(), token));
            } catch (Exception e) {
                log.error("客服任务领取失败 taskId={}", candidate.id(), e);
                meterRegistry.counter("support.task.recovery", "outcome", "claim_failed").increment();
            }
        }
    }

    /**
     * 执行一次恢复（已持有新租约）；也供故障注入测试同步调用。
     */
    public void recoverTask(long taskId, String leaseToken) {
        SupportRepository.AgentTurnTask task = supportRepository.getTask(taskId);
        if (task == null) {
            return;
        }
        String traceId = "support-recovery-" + taskId;
        MDC.put(TraceContext.MDC_KEY, traceId);
        UserContext.setUserId(task.userId());
        try (TraceContext.Scope ignored = TraceContext.withTraceId(traceId)) {
            if (task.attemptCount() >= maxAttempts) {
                supportRepository.completeTaskTurn((int) task.conversationId(), (int) task.userMessageId(),
                        "客服回复多次恢复失败，请稍后重试或联系人工客服。", null,
                        task.id(), leaseToken, "FAILED", "recovery max attempts exceeded");
                meterRegistry.counter("support.task.recovery", "outcome", "exhausted").increment();
                log.error("客服任务恢复超过最大次数 taskId={} attempts={}", task.id(), task.attemptCount());
                return;
            }
            if (task.writeStarted()) {
                recoverWriteTask(task, leaseToken);
                return;
            }
            MessageVO user = new MessageVO();
            user.setId((int) task.userMessageId());
            user.setRole("user");
            user.setContent(task.content());
            pythonAgentStream.stream((int) task.conversationId(), user, task.userMessageId(), task.content(),
                    task.userId(), task.id(), leaseToken).writeTo(OutputStream.nullOutputStream());
            meterRegistry.counter("support.task.recovery", "outcome", "replayed").increment();
            log.info("客服任务恢复执行完成 taskId={} conversationId={} attempt={}",
                    task.id(), task.conversationId(), task.attemptCount());
        } catch (Exception e) {
            meterRegistry.counter("support.task.recovery", "outcome", "error").increment();
            log.error("客服任务恢复异常 taskId={} attempt={} error={}",
                    task.id(), task.attemptCount(), e.toString(), e);
        } finally {
            UserContext.clear();
            MDC.remove(TraceContext.MDC_KEY);
        }
    }

    /**
     * 写操作恢复安全路径：不重跑 Agent；先查真实幂等执行记录，再写入需人工核对的提示。
     */
    private void recoverWriteTask(SupportRepository.AgentTurnTask task, String leaseToken) {
        String writeActionId = task.writeActionId();
        AgentWriteRepository.AgentWriteRecord record = null;
        if (writeActionId != null && !writeActionId.isBlank()) {
            try {
                record = agentWriteRepository.findRecord(task.userId(), writeActionId);
            } catch (Exception e) {
                log.warn("查询 Agent 写结果失败 taskId={} actionId={} err={}",
                        task.id(), writeActionId, e.toString());
            }
        }
        String content;
        String detail;
        if (record != null && "SUCCEEDED".equals(record.status())) {
            content = "检测到上一条操作已有成功执行回执。为避免重复操作，系统未自动重试，"
                    + "请刷新订单/售后页面核对结果。";
            detail = "write_succeeded:" + record.action();
        } else if (record != null) {
            content = "上一条操作处于处理中或结果不确定状态。系统未自动重试，"
                    + "请刷新订单/售后页面核对结果后再决定是否重新操作。";
            detail = "write_" + record.status() + ":" + record.action();
        } else {
            content = "上一条操作已进入执行阶段但结果暂不确定。系统未自动重试，"
                    + "请刷新订单/售后页面核对结果后再决定是否重新操作。";
            detail = "write_record_missing:" + (task.writeAction() == null ? "unknown" : task.writeAction());
        }
        supportRepository.completeTaskTurn((int) task.conversationId(), (int) task.userMessageId(), content, null,
                task.id(), leaseToken, "NEEDS_REVIEW", detail);
        meterRegistry.counter("support.task.recovery", "outcome", "write_needs_review").increment();
        log.warn("客服写任务恢复需人工核对 taskId={} conversationId={} writeAction={} detail={}",
                task.id(), task.conversationId(), task.writeAction(), detail);
    }
}
