package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.SeckillActivityCreateDTO;
import com.chx.saleswithagent.DTO.SeckillActivityProductCreateDTO;
import com.chx.saleswithagent.DTO.SeckillStockAdjustDTO;
import com.chx.saleswithagent.Repository.SeckillAdminRepository;
import com.chx.saleswithagent.Repository.SeckillReconcileRepository;
import com.chx.saleswithagent.Repository.SeckillRedisRepository;
import com.chx.saleswithagent.Repository.SeckillReleaseRepository;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Service.SeckillAdminService;
import com.chx.saleswithagent.Service.SeckillReleaseService;
import com.chx.saleswithagent.VO.SeckillActivityAdminVO;
import com.chx.saleswithagent.VO.SeckillActivityProductAdminVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 秒杀管理接口实现。
 *
 * 幂等：
 * - 所有管理操作都要求 requestId，seckill_admin_audit.uk_seckill_admin_request 唯一；
 * - 已存在同 requestId 的同动作请求直接返回当前活动视图；
 * - 活动创建/库存调整在 DB 事务内同时写业务数据、CARVE_IN/CARVE_OUT 台账和审计；
 * - Redis 侧初始化/冻结/库存调整都使用 Lua 原子完成；不可用时失败关闭。
 *
 * 跨系统一致性：
 * - 创建活动：DB 划出库存与审计写入后，在事务内调用初始化 Lua；失败回滚 DB；
 * - 冻结：先写 Redis frozen=1 再提交 DB（失败只会多冻结，方向安全）；
 * - 解冻：先提交 DB，再 afterCommit 写 Redis frozen=0（Redis 失败只会继续冻结，方向安全）；
 *   重复的 requestId 重放会再次同步 Redis，修复投影失败。
 */
@Service
@Slf4j
public class SeckillAdminServiceImpl implements SeckillAdminService {

    private static final int ACTIVITY_ENDED = 2;
    private static final String ACTION_CREATE = "CREATE";
    private static final String ACTION_FREEZE = "FREEZE";
    private static final String ACTION_UNFREEZE = "UNFREEZE";
    private static final String ACTION_ADJUST_IN = "ADJUST_IN";
    private static final String ACTION_ADJUST_OUT = "ADJUST_OUT";
    private static final String ACTION_END = "END";

    @Resource
    private SeckillAdminRepository adminRepository;

    @Resource
    private SeckillReleaseRepository releaseRepository;

    @Resource
    private SeckillReconcileRepository reconcileRepository;

    @Resource
    private SeckillReleaseService seckillReleaseService;

    @Resource
    private SeckillRedisRepository seckillRedisRepository;

    @Resource
    private ObjectMapper objectMapper;

    @Override
    @Transactional
    public SeckillActivityAdminVO createActivity(SeckillActivityCreateDTO dto, Long operatorId) {
        requireOperator(operatorId);
        if (dto == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "创建活动参数不能为空");
        }
        String requestId = requireRequestId(dto.getRequestId());
        String name = requireText(dto.getName(), "活动名称", 64);
        if (dto.getStartAt() == null || dto.getEndAt() == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "活动开始/结束时间不能为空");
        }
        // 统一截断到毫秒：MySQL DATETIME(3) 与 Redis 毫秒时间戳必须使用同一个值，否则对账会误报
        LocalDateTime startAt = dto.getStartAt().truncatedTo(ChronoUnit.MILLIS);
        LocalDateTime endAt = dto.getEndAt().truncatedTo(ChronoUnit.MILLIS);
        LocalDateTime now = LocalDateTime.now();
        if (!endAt.isAfter(startAt)) {
            throw new BizException(ErrorCode.COMMON_ERROR, "活动结束时间必须晚于开始时间");
        }
        if (!endAt.isAfter(now)) {
            throw new BizException(ErrorCode.COMMON_ERROR, "活动结束时间必须晚于当前时间");
        }
        List<ProductRequest> products = validateAndSortProducts(dto.getProducts());

        SeckillAdminRepository.AuditRow existing = adminRepository.findAuditByRequestId(requestId);
        if (existing != null) {
            if (!ACTION_CREATE.equals(existing.action())) {
                throw new BizException(ErrorCode.COMMON_ERROR, "请求号已用于其他管理操作");
            }
            return getActivity(existing.activityId());
        }

        int status = now.isBefore(startAt) ? 0 : 1;
        long activityId = adminRepository.insertActivity(name, startAt, endAt, status, 0);
        Map<Long, Integer> initialStocks = new LinkedHashMap<>();
        for (ProductRequest request : products) {
            SeckillAdminRepository.ProductStockRow product =
                    adminRepository.lockProduct(request.productId());
            if (product == null) {
                throw new BizException(ErrorCode.COMMON_ERROR, "商品不存在: " + request.productId());
            }
            if (product.stock() < request.stock()) {
                throw new BizException(ErrorCode.STOCK_NOT_ENOUGH,
                        "商品「" + product.name() + "」库存不足");
            }
            requireRow(adminRepository.deductProductStock(request.productId(), request.stock()),
                    "商品库存扣减失败: " + request.productId());
            adminRepository.insertActivityProduct(activityId, request.productId(),
                    request.seckillPrice(), request.stock(), request.perUserLimit());
            releaseRepository.insertLedger(activityId, request.productId(), null,
                    "CARVE_IN", -request.stock(), request.stock(),
                    "ACT:" + activityId + ":PROD:" + request.productId() + ":CARVE_IN",
                    "创建活动从商品库存划出 " + request.stock() + " 件");
            initialStocks.put(request.productId(), request.stock());
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", requestId);
        payload.put("name", name);
        payload.put("startAt", startAt.toString());
        payload.put("endAt", endAt.toString());
        List<Map<String, Object>> productPayloads = new ArrayList<>();
        for (ProductRequest request : products) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("productId", request.productId());
            item.put("seckillPrice", request.seckillPrice().toPlainString());
            item.put("stock", request.stock());
            item.put("perUserLimit", request.perUserLimit());
            productPayloads.add(item);
        }
        payload.put("products", productPayloads);
        adminRepository.insertAudit(activityId, ACTION_CREATE, operatorId, requestId, toJson(payload));

        String redisResult = seckillRedisRepository.initializeActivity(
                activityId, status, 0,
                toEpochMs(startAt), toEpochMs(endAt), initialStocks);
        if (!"OK".equals(redisResult)) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀活动 Redis 预热失败: " + redisResult);
        }
        log.info("秒杀活动创建成功 activityId={} operatorId={} requestId={} products={}",
                activityId, operatorId, requestId, products.size());
        return getActivity(activityId);
    }

    @Override
    @Transactional
    public SeckillActivityAdminVO freezeActivity(long activityId, String requestId, Long operatorId) {
        return changeFrozen(activityId, requestId, operatorId, true);
    }

    @Override
    @Transactional
    public SeckillActivityAdminVO unfreezeActivity(long activityId, String requestId, Long operatorId) {
        return changeFrozen(activityId, requestId, operatorId, false);
    }

    private SeckillActivityAdminVO changeFrozen(long activityId,
                                                String requestId,
                                                Long operatorId,
                                                boolean freeze) {
        requireOperator(operatorId);
        String safeRequestId = requireRequestId(requestId);
        String action = freeze ? ACTION_FREEZE : ACTION_UNFREEZE;
        // 强制门禁：存在 OPEN 对账差异时禁止解冻（包括重复 requestId 重放，不能借重放绕过）
        if (!freeze && reconcileRepository.countOpenDiffs(activityId) > 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "存在未处理的对账差异，禁止解冻活动");
        }

        SeckillAdminRepository.AuditRow existing = adminRepository.findAuditByRequestId(safeRequestId);
        if (existing != null) {
            if (existing.activityId() != activityId || !action.equals(existing.action())) {
                throw new BizException(ErrorCode.COMMON_ERROR, "请求号已用于其他管理操作");
            }
            // 重放时顺带修复 Redis frozen 投影（例如上次解冻 afterCommit 失败）
            syncFrozenBestEffort(activityId, freeze);
            return getActivity(activityId);
        }

        SeckillAdminRepository.ActivityAdminRow activity = adminRepository.lockActivity(activityId);
        if (activity == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀活动不存在");
        }
        LocalDateTime now = LocalDateTime.now();
        if (activity.status() == ACTIVITY_ENDED
                || (activity.endAt() != null && !now.isBefore(activity.endAt()))) {
            throw new BizException(ErrorCode.COMMON_ERROR, "活动已结束，不能" + (freeze ? "冻结" : "解冻"));
        }

        if (freeze) {
            if (activity.frozen() != 1) {
                requireRow(adminRepository.updateFrozen(activityId, 1), "活动冻结状态更新失败");
            }
            String redisResult = seckillRedisRepository.setFrozen(activityId, true);
            if (!"OK".equals(redisResult)) {
                throw new BizException(ErrorCode.COMMON_ERROR, "冻结同步 Redis 失败: " + redisResult);
            }
        } else {
            if (activity.frozen() != 0) {
                requireRow(adminRepository.updateFrozen(activityId, 0), "活动解冻状态更新失败");
            }
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", safeRequestId);
        payload.put("activityId", activityId);
        payload.put("action", action);
        adminRepository.insertAudit(activityId, action, operatorId, safeRequestId, toJson(payload));

        if (!freeze) {
            afterCommit(() -> syncFrozenBestEffort(activityId, false));
        }
        log.info("秒杀活动{}成功 activityId={} operatorId={} requestId={}",
                freeze ? "冻结" : "解冻", activityId, operatorId, safeRequestId);
        return getActivity(activityId);
    }

    @Override
    @Transactional
    public SeckillActivityAdminVO endActivity(long activityId, String requestId, Long operatorId) {
        requireOperator(operatorId);
        if (activityId <= 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "参数不合法");
        }
        String safeRequestId = requireRequestId(requestId);
        SeckillAdminRepository.AuditRow existing = adminRepository.findAuditByRequestId(safeRequestId);
        if (existing != null) {
            if (existing.activityId() != activityId || !ACTION_END.equals(existing.action())) {
                throw new BizException(ErrorCode.COMMON_ERROR, "请求号已用于其他管理操作");
            }
            return getActivity(activityId);
        }
        SeckillAdminRepository.ActivityAdminRow activity = adminRepository.lockActivity(activityId);
        if (activity == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀活动不存在");
        }
        if (activity.status() != ACTIVITY_ENDED) {
            // 复用统一活动结束释放：回收 Redis 活动池、退回商品库存、关闭待支付订单、写台账
            seckillReleaseService.endActivityManually(activityId);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", safeRequestId);
        payload.put("activityId", activityId);
        payload.put("action", ACTION_END);
        payload.put("alreadyEnded", activity.status() == ACTIVITY_ENDED);
        adminRepository.insertAudit(activityId, ACTION_END, operatorId, safeRequestId, toJson(payload));
        log.info("管理员手动结束秒杀活动成功 activityId={} operatorId={} requestId={} alreadyEnded={}",
                activityId, operatorId, safeRequestId, activity.status() == ACTIVITY_ENDED);
        return getActivity(activityId);
    }

    @Override
    @Transactional
    public SeckillActivityAdminVO adjustStock(long activityId,
                                              long productId,
                                              SeckillStockAdjustDTO dto,
                                              Long operatorId) {
        requireOperator(operatorId);
        if (dto == null || dto.getDelta() == null || dto.getDelta() == 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "库存调整量不能为空且不能为 0");
        }
        if (activityId <= 0 || productId <= 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "参数不合法");
        }
        String requestId = requireRequestId(dto.getRequestId());
        String remark = normalizeRemark(dto.getRemark());
        int delta = dto.getDelta();
        if (delta == Integer.MIN_VALUE) {
            throw new BizException(ErrorCode.COMMON_ERROR, "库存调整量过大");
        }
        long quantityLong = Math.abs((long) delta);
        if (quantityLong > Integer.MAX_VALUE) {
            throw new BizException(ErrorCode.COMMON_ERROR, "库存调整量过大");
        }
        int quantity = (int) quantityLong;
        String action = delta > 0 ? ACTION_ADJUST_IN : ACTION_ADJUST_OUT;

        SeckillAdminRepository.AuditRow existing = adminRepository.findAuditByRequestId(requestId);
        if (existing != null) {
            if (existing.activityId() != activityId || !action.equals(existing.action())) {
                throw new BizException(ErrorCode.COMMON_ERROR, "请求号已用于其他管理操作");
            }
            return getActivity(activityId);
        }

        SeckillAdminRepository.ActivityAdminRow activity = adminRepository.lockActivity(activityId);
        if (activity == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀活动不存在");
        }
        LocalDateTime now = LocalDateTime.now();
        if (activity.status() == ACTIVITY_ENDED
                || (activity.endAt() != null && !now.isBefore(activity.endAt()))) {
            throw new BizException(ErrorCode.COMMON_ERROR, "活动已结束，不能调整库存");
        }
        SeckillAdminRepository.ActivityProductAdminRow activityProduct =
                adminRepository.lockActivityProduct(activityId, productId);
        if (activityProduct == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀活动商品不存在");
        }
        if (delta > 0) {
            SeckillAdminRepository.ProductStockRow product = adminRepository.lockProduct(productId);
            if (product == null) {
                throw new BizException(ErrorCode.COMMON_ERROR, "商品不存在");
            }
            if (product.stock() < quantity) {
                throw new BizException(ErrorCode.STOCK_NOT_ENOUGH,
                        "商品「" + product.name() + "」库存不足");
            }
        } else if (activityProduct.carveStock() < quantity) {
            throw new BizException(ErrorCode.COMMON_ERROR, "活动库存不足，无法调减");
        }

        String redisResult;
        try {
            redisResult = seckillRedisRepository.adjustStock(activityId, productId, delta, requestId);
        } catch (Exception e) {
            log.error("秒杀库存调整同步 Redis 失败 activityId={} productId={} requestId={}",
                    activityId, productId, requestId, e);
            throw new BizException(ErrorCode.COMMON_ERROR, "Redis 库存调整失败，请稍后重试");
        }
        boolean redisAccepted = "OK".equals(redisResult)
                || "ALREADY".equals(redisResult)
                || (redisResult != null && redisResult.startsWith("OK|"));
        if (!redisAccepted) {
            if ("INSUFFICIENT".equals(redisResult)) {
                throw new BizException(ErrorCode.COMMON_ERROR, "活动可抢库存不足，不能调减");
            } else if ("ENDED".equals(redisResult)) {
                throw new BizException(ErrorCode.COMMON_ERROR, "活动已结束，不能调整库存");
            } else if ("CONFLICT".equals(redisResult)) {
                throw new BizException(ErrorCode.COMMON_ERROR, "请求号对应的库存调整量冲突");
            } else {
                throw new BizException(ErrorCode.COMMON_ERROR, "Redis 库存调整返回异常: " + redisResult);
            }
        }

        if (delta > 0) {
            requireRow(adminRepository.deductProductStock(productId, quantity),
                    "商品库存扣减失败");
            requireRow(adminRepository.addCarveStock(activityId, productId, quantity),
                    "活动库存台账更新失败");
            releaseRepository.insertLedger(activityId, productId, null,
                    "CARVE_IN", -quantity, quantity,
                    "ADJUST:" + requestId + ":IN", "管理增加活动库存 " + remark);
        } else {
            requireRow(adminRepository.addProductStock(productId, quantity),
                    "商品库存退回失败");
            requireRow(adminRepository.subtractCarveStock(activityId, productId, quantity),
                    "活动库存台账扣减失败");
            releaseRepository.insertLedger(activityId, productId, null,
                    "CARVE_OUT", quantity, -quantity,
                    "ADJUST:" + requestId + ":OUT", "管理减少活动库存退回商品库存 " + remark);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("requestId", requestId);
        payload.put("activityId", activityId);
        payload.put("productId", productId);
        payload.put("delta", delta);
        payload.put("remark", remark);
        adminRepository.insertAudit(activityId, action, operatorId, requestId, toJson(payload));
        log.info("秒杀库存调整成功 activityId={} productId={} delta={} operatorId={} requestId={}",
                activityId, productId, delta, operatorId, requestId);
        return getActivity(activityId);
    }

    @Override
    public SeckillActivityAdminVO getActivity(long activityId) {
        return buildActivityVO(activityId, true);
    }

    @Override
    public PageResult<SeckillActivityAdminVO> listActivities(int page, int size, String status, String keyword) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(50, Math.max(1, size));
        Integer statusFilter = parseStatusFilter(status);
        String safeKeyword = keyword == null ? null : keyword.trim();
        if (safeKeyword != null && safeKeyword.length() > 64) {
            throw new BizException(ErrorCode.COMMON_ERROR, "活动名称关键词长度不能超过 64");
        }
        if (safeKeyword != null && safeKeyword.isEmpty()) {
            safeKeyword = null;
        }
        long total = adminRepository.countActivities(statusFilter, safeKeyword);
        List<SeckillActivityAdminVO> items = new ArrayList<>();
        if (total > 0) {
            int offset = (safePage - 1) * safeSize;
            for (Long activityId : adminRepository.findActivityIds(statusFilter, safeKeyword, offset, safeSize)) {
                items.add(buildActivityVO(activityId, false));
            }
        }
        return PageResult.of(items, total, safePage, safeSize);
    }

    private Integer parseStatusFilter(String status) {
        if (status == null || status.isBlank() || "all".equalsIgnoreCase(status.trim())
                || "全部".equals(status.trim())) {
            return null;
        }
        return switch (status.trim()) {
            case "0" -> 0;
            case "1" -> 1;
            case "2" -> 2;
            default -> throw new BizException(ErrorCode.COMMON_ERROR, "活动状态筛选仅支持 0/1/2/all");
        };
    }

    private SeckillActivityAdminVO buildActivityVO(long activityId, boolean includePoolStock) {
        SeckillAdminRepository.ActivityAdminRow activity = adminRepository.findActivity(activityId);
        if (activity == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "秒杀活动不存在");
        }
        SeckillActivityAdminVO vo = new SeckillActivityAdminVO();
        vo.setId(activity.id());
        vo.setName(activity.name());
        vo.setStatus(activity.status());
        vo.setFrozen(activity.frozen());
        vo.setStartAt(activity.startAt());
        vo.setEndAt(activity.endAt());
        vo.setOpenDiffCount(reconcileRepository.countOpenDiffs(activityId));

        List<SeckillActivityProductAdminVO> products = new ArrayList<>();
        for (SeckillAdminRepository.ActivityProductAdminRow row
                : adminRepository.findActivityProducts(activityId)) {
            SeckillActivityProductAdminVO item = new SeckillActivityProductAdminVO();
            item.setProductId(row.productId());
            item.setProductName(row.productName());
            item.setProductSpec(row.productSpec());
            item.setProductStock(row.productStock());
            item.setSeckillPrice(row.seckillPrice());
            item.setCarveStock(row.carveStock());
            item.setPerUserLimit(row.perUserLimit());
            if (includePoolStock) {
                item.setRedisPoolStock(readPoolStockBestEffort(activityId, row.productId()));
            }
            products.add(item);
        }
        vo.setProducts(products);
        return vo;
    }

    @Override
    @Transactional
    public boolean activateDueActivity(long activityId) {
        SeckillAdminRepository.ActivityAdminRow activity = adminRepository.lockActivity(activityId);
        if (activity == null || activity.status() != 0) {
            return false;
        }
        LocalDateTime now = LocalDateTime.now();
        if (activity.startAt() == null || activity.endAt() == null
                || now.isBefore(activity.startAt()) || !now.isBefore(activity.endAt())) {
            return false;
        }
        requireRow(adminRepository.updateStatus(activityId, 1), "活动状态更新失败");
        String redisResult = seckillRedisRepository.setActivityStatus(activityId, 1);
        if (!"OK".equals(redisResult)) {
            throw new BizException(ErrorCode.COMMON_ERROR, "活动开始状态同步 Redis 失败: " + redisResult);
        }
        log.info("秒杀活动进入进行中 activityId={}", activityId);
        return true;
    }

    private Integer readPoolStockBestEffort(long activityId, long productId) {
        try {
            String raw = seckillRedisRepository.getPoolStock(activityId, productId);
            return raw == null ? null : Integer.valueOf(raw);
        } catch (Exception e) {
            log.debug("读取秒杀 Redis 库存失败 activityId={} productId={}: {}",
                    activityId, productId, e.toString());
            return null;
        }
    }

    private void syncFrozenBestEffort(long activityId, boolean freeze) {
        try {
            String result = seckillRedisRepository.setFrozen(activityId, freeze);
            if (!"OK".equals(result)) {
                log.warn("秒杀活动冻结投影同步返回异常 activityId={} freeze={} result={}",
                        activityId, freeze, result);
            }
        } catch (Exception e) {
            log.warn("秒杀活动冻结投影同步失败 activityId={} freeze={}", activityId, freeze, e);
        }
    }

    private List<ProductRequest> validateAndSortProducts(List<SeckillActivityProductCreateDTO> products) {
        if (products == null || products.isEmpty()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "活动商品不能为空");
        }
        if (products.size() > 100) {
            throw new BizException(ErrorCode.COMMON_ERROR, "活动商品数量不能超过 100");
        }
        Set<Long> seen = new HashSet<>();
        List<ProductRequest> result = new ArrayList<>();
        for (SeckillActivityProductCreateDTO product : products) {
            if (product == null || product.getProductId() == null || product.getProductId() <= 0) {
                throw new BizException(ErrorCode.COMMON_ERROR, "商品 id 不合法");
            }
            if (!seen.add(product.getProductId())) {
                throw new BizException(ErrorCode.COMMON_ERROR, "活动商品重复: " + product.getProductId());
            }
            if (product.getStock() == null || product.getStock() <= 0) {
                throw new BizException(ErrorCode.COMMON_ERROR, "活动库存必须为正数");
            }
            if (product.getSeckillPrice() == null || product.getSeckillPrice().signum() < 0) {
                throw new BizException(ErrorCode.COMMON_ERROR, "秒杀价不能为空且不能为负数");
            }
            int perUserLimit = product.getPerUserLimit() == null ? 1 : product.getPerUserLimit();
            if (perUserLimit <= 0) {
                throw new BizException(ErrorCode.COMMON_ERROR, "每人限购数必须为正数");
            }
            result.add(new ProductRequest(product.getProductId(), product.getSeckillPrice(),
                    product.getStock(), perUserLimit));
        }
        result.sort(Comparator.comparingLong(ProductRequest::productId));
        return result;
    }

    private String requireRequestId(String requestId) {
        return requireText(requestId, "requestId", 64);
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

    private String normalizeRemark(String remark) {
        if (remark == null) {
            return "";
        }
        String trimmed = remark.trim();
        if (trimmed.length() > 180) {
            throw new BizException(ErrorCode.COMMON_ERROR, "remark 长度不能超过 180");
        }
        return trimmed;
    }

    private void requireOperator(Long operatorId) {
        if (operatorId == null || operatorId <= 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "管理员身份无效");
        }
    }

    private void requireRow(int rows, String message) {
        if (rows != 1) {
            throw new BizException(ErrorCode.COMMON_ERROR, message);
        }
    }

    private long toEpochMs(LocalDateTime time) {
        return time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new BizException(ErrorCode.COMMON_ERROR, "审计数据序列化失败");
        }
    }

    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private record ProductRequest(long productId,
                                  BigDecimal seckillPrice,
                                  int stock,
                                  int perUserLimit) {
    }
}
