package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;

/** 管理端活动商品视图 */
@Data
public class SeckillActivityProductAdminVO {

    private long productId;
    private BigDecimal seckillPrice;
    private int carveStock;
    private int perUserLimit;
    /** Redis 活动池实时可抢库存；Redis 不支持读取时为 null */
    private Integer redisPoolStock;
}
