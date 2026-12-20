package com.chx.saleswithagent.DTO;

import lombok.Data;

import java.math.BigDecimal;

/** 创建秒杀活动时的活动商品项 */
@Data
public class SeckillActivityProductCreateDTO {

    private Long productId;
    private BigDecimal seckillPrice;
    /** 从 products.stock 划入活动池的数量 */
    private Integer stock;
    private Integer perUserLimit;
}
