package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;

/*
*内部收藏商品项：从 ProductsVO 裁剪，只保留客服回答需要的字段
 */
@Data
public class FavoriteProductVO {
    private Integer id;
    private String name;
    private String category;
    private BigDecimal price;
    private BigDecimal originalPrice;
    private Integer stock;
    private Integer sales;
}
