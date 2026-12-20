package com.chx.saleswithagent.VO;

import lombok.Data;

/** 单活动对账结果 */
@Data
public class SeckillReconcileResultVO {

    private long activityId;
    private int newDiffCount;
    private long openDiffCount;
    private boolean frozen;
}
