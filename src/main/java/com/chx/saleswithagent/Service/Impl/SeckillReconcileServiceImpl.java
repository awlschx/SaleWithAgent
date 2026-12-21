package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.SeckillResolveDiffDTO;
import com.chx.saleswithagent.Repository.SeckillAdminRepository;
import com.chx.saleswithagent.Repository.SeckillReconcileRepository;
import com.chx.saleswithagent.Repository.SeckillRedisRepository;
import com.chx.saleswithagent.Service.SeckillReconcileService;
import com.chx.saleswithagent.VO.SeckillReconcileDiffVO;
import com.chx.saleswithagent.VO.SeckillReconcileResultVO;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 秒杀对账服务实现。
 *
 * 校验模型（未结束活动，单活动商品）：
 *   carve_stock = SUM(ledger.carve_delta)             // 活动库存总账，CARVE_IN/OUT、RELEASE_PRODUCT、END_RETURN 都已入账
 *   carve_stock = redisPool + pendingOrders + paidOrders + inflightRedis
 *   => redisPool 期望值 = carve_stock - pending - paid - inflight
 *
 * 任一项不一致或 state 不一致/缺失，就落 OPEN 差异并冻结活动。last-mismatch 在事务内延迟
 * 复查一次，降低与 afterCommit Redis 投影的短窗口误报。
 */
@Service
@Slf4j
public class SeckillReconcileServiceImpl implements SeckillReconcileService {

    private static final String DIFF_STATE = "STATE_MISMATCH";
    private static final String DIFF_CARVE = "CARVE_LEDGER_MISMATCH";
    private static final String DIFF_POOL = "POOL_MISMATCH";
    private static final String DIFF_NEGATIVE = "NEGATIVE_STOCK";

    @Resource
    private SeckillAdminRepository adminRepository;

    @Resource
    private SeckillReconcileRepository reconcileRepository;

    @Resource
    private SeckillRedisRepository seckillRedisRepository;

    @Resource
    private ObjectMapper objectMapper;

    @Resource
    private MeterRegistry meterRegistry;

    @Value("${app.seckill.reconcile-recheck-delay-ms:200}")
    private long recheckDelayMs;

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SeckillReconcileResultVO reconcileActivity(long activityId) {
        SeckillAdminRepository.ActivityAdminRow activity = adminRepository.lockActivity(activityId);
        if (activity == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀活动不存在");
        }
        List<SeckillAdminRepository.ActivityProductAdminRow> products =
                adminRepository.findActivityProducts(activityId);
        List<DiffCandidate> candidates = computeCandidates(activity, products);
        if (!candidates.isEmpty() && recheckDelayMs > 0) {
            try {
                Thread.sleep(recheckDelayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            candidates = computeCandidates(activity, products);
        }

        List<Long> openDiffIds = new ArrayList<>();
        int newDiffCount = 0;
        if (!candidates.isEmpty()) {
            meterRegistry.counter("seckill.reconcile.diff", "type", "DETECTED").increment(candidates.size());
        }
        for (DiffCandidate candidate : candidates) {
            Long existingId = reconcileRepository.findOpenDiffId(
                    activityId, candidate.productId(), candidate.diffType());
            if (existingId != null) {
                openDiffIds.add(existingId);
                continue;
            }
            long diffId = reconcileRepository.insertDiff(activityId, candidate.productId(),
                    candidate.diffType(), candidate.expectedJson(), candidate.actualJson());
            openDiffIds.add(diffId);
            newDiffCount++;
        }

        boolean frozen = activity.frozen() == 1;
        if (!openDiffIds.isEmpty() && activity.status() != 2) {
            if (!frozen) {
                requireRow(adminRepository.updateFrozen(activityId, 1), "对账冻结活动失败");
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("activityId", activityId);
                payload.put("diffIds", openDiffIds);
                payload.put("diffTypes", candidates.stream().map(DiffCandidate::diffType).distinct().toList());
                long anchorDiffId = openDiffIds.get(0);
                String auditRequestId = "RECONCILE:" + activityId + ":" + anchorDiffId;
                if (adminRepository.findAuditByRequestId(auditRequestId) == null) {
                    adminRepository.insertAudit(activityId, "RECONCILE_FREEZE", 0L,
                            auditRequestId, toJson(payload));
                }
                frozen = true;
                meterRegistry.counter("seckill.reconcile.freeze").increment();
            }
            // 差异证据和 DB 冻结必须先落库；Redis state 同步失败不能掩盖差异，只记录并在下一轮重试
            try {
                String redisResult = seckillRedisRepository.setFrozen(activityId, true);
                if (!"OK".equals(redisResult)) {
                    log.error("对账冻结同步 Redis state 失败（DB 已冻结，下一轮重试）activityId={} result={}",
                            activityId, redisResult);
                }
            } catch (Exception e) {
                log.error("对账冻结同步 Redis state 异常（DB 已冻结，下一轮重试）activityId={}",
                        activityId, e);
            }
            log.error("秒杀对账发现差异，已冻结活动并告警 activityId={} diffCount={} diffIds={}",
                    activityId, candidates.size(), openDiffIds);
        }

        SeckillReconcileResultVO result = new SeckillReconcileResultVO();
        result.setActivityId(activityId);
        result.setNewDiffCount(newDiffCount);
        result.setOpenDiffCount(reconcileRepository.countOpenDiffs(activityId));
        result.setFrozen(frozen);
        return result;
    }

    private List<DiffCandidate> computeCandidates(SeckillAdminRepository.ActivityAdminRow activity,
                                                   List<SeckillAdminRepository.ActivityProductAdminRow> products) {
        List<DiffCandidate> candidates = new ArrayList<>();

        Map<String, String> state = seckillRedisRepository.getActivityState(activity.id());
        Map<String, Object> expectedState = new LinkedHashMap<>();
        expectedState.put("status", String.valueOf(activity.status()));
        expectedState.put("frozen", String.valueOf(activity.frozen()));
        expectedState.put("startAtMs", String.valueOf(toEpochMs(activity.startAt())));
        expectedState.put("endAtMs", String.valueOf(toEpochMs(activity.endAt())));
        boolean stateMismatch = state.isEmpty()
                || !expectedState.get("status").equals(state.get("status"))
                || !expectedState.get("frozen").equals(state.get("frozen"))
                || !expectedState.get("startAtMs").equals(state.get("startAtMs"))
                || !expectedState.get("endAtMs").equals(state.get("endAtMs"));
        if (stateMismatch) {
            Map<String, Object> actualState = new LinkedHashMap<>();
            actualState.put("status", state.get("status"));
            actualState.put("frozen", state.get("frozen"));
            actualState.put("startAtMs", state.get("startAtMs"));
            actualState.put("endAtMs", state.get("endAtMs"));
            candidates.add(new DiffCandidate(0L, DIFF_STATE,
                    toJson(expectedState), toJson(actualState)));
        }

        for (SeckillAdminRepository.ActivityProductAdminRow product : products) {
            long productId = product.productId();
            String stockRaw = seckillRedisRepository.getPoolStock(activity.id(), productId);
            Long redisPool = parseLongOrNull(stockRaw);
            long pendingOrders = reconcileRepository.countPendingOrders(activity.id(), productId);
            long paidOrders = reconcileRepository.countPaidOrders(activity.id(), productId);
            long inflight = seckillRedisRepository.inflightCard(activity.id(), productId);
            long ledgerCarveSum = reconcileRepository.sumCarveDelta(activity.id(), productId);
            long carveStock = product.carveStock();
            long expectedPool = carveStock - pendingOrders - paidOrders - inflight;

            if (carveStock != ledgerCarveSum) {
                Map<String, Object> expected = new LinkedHashMap<>();
                expected.put("carveStock", ledgerCarveSum);
                expected.put("note", "carve_stock 应等于台账 carve_delta 汇总");
                Map<String, Object> actual = new LinkedHashMap<>();
                actual.put("carveStock", carveStock);
                actual.put("ledgerCarveSum", ledgerCarveSum);
                candidates.add(new DiffCandidate(productId, DIFF_CARVE,
                        toJson(expected), toJson(actual)));
            }

            if (redisPool == null || redisPool != expectedPool) {
                Map<String, Object> expected = new LinkedHashMap<>();
                expected.put("redisPoolStock", expectedPool);
                expected.put("carveStock", carveStock);
                expected.put("pendingOrders", pendingOrders);
                expected.put("paidOrders", paidOrders);
                expected.put("inflight", inflight);
                Map<String, Object> actual = new LinkedHashMap<>();
                actual.put("redisPoolStock", stockRaw);
                actual.put("parsedRedisPoolStock", redisPool);
                candidates.add(new DiffCandidate(productId, DIFF_POOL,
                        toJson(expected), toJson(actual)));
            }

            if (carveStock < 0 || (redisPool != null && redisPool < 0)) {
                Map<String, Object> expected = new LinkedHashMap<>();
                expected.put("nonNegative", true);
                Map<String, Object> actual = new LinkedHashMap<>();
                actual.put("carveStock", carveStock);
                actual.put("redisPoolStock", redisPool);
                candidates.add(new DiffCandidate(productId, DIFF_NEGATIVE,
                        toJson(expected), toJson(actual)));
            }
        }
        return candidates;
    }

    @Override
    public List<SeckillReconcileDiffVO> listDiffs(String status, int limit) {
        List<SeckillReconcileDiffVO> result = new ArrayList<>();
        for (SeckillReconcileRepository.DiffRow row : reconcileRepository.listDiffs(status, limit)) {
            result.add(toVO(row));
        }
        return result;
    }

    @Override
    @Transactional
    public SeckillReconcileDiffVO resolveDiff(long diffId, SeckillResolveDiffDTO dto, Long operatorId) {
        if (operatorId == null || operatorId <= 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "管理员身份无效");
        }
        if (dto == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "参数不能为空");
        }
        String requestId = requireText(dto.getRequestId(), "requestId", 64);
        String remark = dto.getRemark() == null ? "" : dto.getRemark().trim();
        if (remark.length() > 180) {
            throw new BizException(ErrorCode.COMMON_ERROR, "remark 长度不能超过 180");
        }
        SeckillReconcileRepository.DiffRow diff = reconcileRepository.findDiffForUpdate(diffId);
        if (diff == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "对账差异不存在");
        }
        SeckillAdminRepository.AuditRow existing = adminRepository.findAuditByRequestId(requestId);
        if (existing != null) {
            if (existing.activityId() != diff.activityId() || !"RESOLVE_DIFF".equals(existing.action())) {
                throw new BizException(ErrorCode.COMMON_ERROR, "请求号已用于其他管理操作");
            }
            return toVO(diff);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", requestId);
        payload.put("diffId", diffId);
        payload.put("remark", remark);
        adminRepository.insertAudit(diff.activityId(), "RESOLVE_DIFF", operatorId, requestId, toJson(payload));

        if ("OPEN".equals(diff.status())) {
            int rows = reconcileRepository.markDiffFixed(diffId, operatorId);
            if (rows == 1) {
                diff = reconcileRepository.findDiffForUpdate(diffId);
            }
        }
        log.info("对账差异标记已处理 diffId={} activityId={} operatorId={} requestId={}",
                diffId, diff.activityId(), operatorId, requestId);
        return toVO(diff);
    }

    private SeckillReconcileDiffVO toVO(SeckillReconcileRepository.DiffRow row) {
        SeckillReconcileDiffVO vo = new SeckillReconcileDiffVO();
        vo.setId(row.id());
        vo.setActivityId(row.activityId());
        vo.setProductId(row.productId());
        vo.setDiffType(row.diffType());
        vo.setExpectedJson(row.expectedJson());
        vo.setActualJson(row.actualJson());
        vo.setStatus(row.status());
        vo.setCreatedAt(row.createdAt());
        vo.setResolvedBy(row.resolvedBy());
        vo.setResolvedAt(row.resolvedAt());
        return vo;
    }

    private Long parseLongOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private long toEpochMs(LocalDateTime time) {
        return time == null ? 0L : time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private String requireText(String value, String fieldName, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new BizException(ErrorCode.COMMON_ERROR, fieldName + "不能为空");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new BizException(ErrorCode.COMMON_ERROR, fieldName + "长度不能超过 " + maxLength);
        }
        return trimmed;
    }

    private void requireRow(int rows, String message) {
        if (rows != 1) {
            throw new BizException(ErrorCode.COMMON_ERROR, message);
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new BizException(ErrorCode.COMMON_ERROR, "对账数据序列化失败");
        }
    }

    private record DiffCandidate(long productId,
                                 String diffType,
                                 String expectedJson,
                                 String actualJson) {
    }
}
