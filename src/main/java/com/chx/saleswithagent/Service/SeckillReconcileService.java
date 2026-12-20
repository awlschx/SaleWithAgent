package com.chx.saleswithagent.Service;

import com.chx.saleswithagent.DTO.SeckillResolveDiffDTO;
import com.chx.saleswithagent.VO.SeckillReconcileDiffVO;
import com.chx.saleswithagent.VO.SeckillReconcileResultVO;

import java.util.List;

/**
 * 秒杀对账服务。
 *
 * 对账只发现差异并落 seckill_reconcile_diff 证据，同时冻结活动并告警人工处理；
 * 不自动修改库存/订单/资格（防止把真实少卖/超卖掩盖掉）。
 */
public interface SeckillReconcileService {

    /** 对单个活动做一致性校验，发现差异时记录差异并冻结活动，返回本次结果 */
    SeckillReconcileResultVO reconcileActivity(long activityId);

    /** 查询对账差异（status 为空/ALL 表示不过滤，其他值按状态过滤） */
    List<SeckillReconcileDiffVO> listDiffs(String status, int limit);

    /** 人工标记差异已处理（不自动解冻；解冻由管理接口单独确认） */
    SeckillReconcileDiffVO resolveDiff(long diffId, SeckillResolveDiffDTO dto, Long operatorId);
}
