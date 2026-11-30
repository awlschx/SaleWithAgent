package com.chx.saleswithagent.DTO;

import lombok.Data;

import java.math.BigDecimal;

@Data
public class Slot {
        private String category;      // 类目：数码/服饰
        private BigDecimal priceMin;  // 最低价
        private BigDecimal priceMax;  // 最高价（"300 以内"）
        private String scene;         // 场景：跑步/通勤/送礼
        private String color;         // 颜色
        private String brand;         // 品牌
        private String sort;          // 排序偏好：销量/价格/好评
        private Boolean inStock;      // 是否只要现货

}
