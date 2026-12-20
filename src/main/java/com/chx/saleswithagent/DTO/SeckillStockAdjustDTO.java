package com.chx.saleswithagent.DTO;

import lombok.Data;

/** 管理端调整活动商品库存请求 */
@Data
public class SeckillStockAdjustDTO {

    /** 管理操作幂等号（唯一审计键） */
    private String requestId;
    /** 带符号调整量：正数从商品库存划入活动池，负数只能从活动池可抢库存退回商品库存 */
    private Integer delta;
    private String remark;
}
