package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;

/** 管理端活动商品视图 */
@Data
public class SeckillActivityProductAdminVO {

    private long productId;
    /** 商品基础信息（列表/详情只读展示，不参与业务判断） */
    private String productName;
    private String productSpec;
    /** products.stock 当前商品库存 */
    private Integer productStock;
    private BigDecimal seckillPrice;
    private int carveStock;
    private int perUserLimit;
    /** Redis 活动池实时可抢库存；Redis 不支持读取或列表页未读取时为 null */
    private Integer redisPoolStock;
}
