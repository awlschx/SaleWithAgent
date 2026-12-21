package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;

/** 用户端秒杀活动商品展示 */
@Data
public class SeckillActivityProductVO {
    private long productId;
    private String productName;
    private String spec;
    private String category;
    private Integer hue;
    private String avatar;
    private BigDecimal seckillPrice;
    private BigDecimal originalPrice;
    /** Redis 活动池实时可抢库存；Redis 不可用时为 null */
    private Integer poolStock;
    private int perUserLimit;
}
