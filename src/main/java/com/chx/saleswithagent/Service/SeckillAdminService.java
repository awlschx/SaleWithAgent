package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.DTO.SeckillActivityCreateDTO;
import com.chx.saleswithagent.DTO.SeckillStockAdjustDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.VO.SeckillActivityAdminVO;

/**
 * 秒杀管理接口服务：
 * - 创建活动并从 products.stock 划出库存、预热 Redis state/stock；
 * - 冻结/解冻（DB + Redis state.frozen 同步）；
 * - 调整活动库存（增加受商品库存限制，减少只能从活动可抢库存退回商品库存）；
 * - 查询活动当前 DB/Redis 状态。
 */
public interface SeckillAdminService {

    SeckillActivityAdminVO createActivity(SeckillActivityCreateDTO dto, Long operatorId);

    SeckillActivityAdminVO freezeActivity(long activityId, String requestId, Long operatorId);

    SeckillActivityAdminVO unfreezeActivity(long activityId, String requestId, Long operatorId);

    /** 管理员手动提前结束活动（跳过 end_at，但仍走统一结束释放/台账/Redis 回收） */
    SeckillActivityAdminVO endActivity(long activityId, String requestId, Long operatorId);

    SeckillActivityAdminVO adjustStock(long activityId,
                                       long productId,
                                       SeckillStockAdjustDTO dto,
                                       Long operatorId);

    SeckillActivityAdminVO getActivity(long activityId);

    /** 管理端活动列表：状态/名称筛选，分页；列表不读取 Redis 活动池库存，详情按需读取 */
    PageResult<SeckillActivityAdminVO> listActivities(int page, int size, String status, String keyword);

    /** 生命周期任务：到开始时间且仍为未开始的活动，DB 置 1 并同步 Redis state.status=1 */
    boolean activateDueActivity(long activityId);
}
