package com.chx.saleswithagent.DTO;

import lombok.Data;

@Data
public class AfterSaleItemDTO {
    /** order_items.id */
    private Long orderItemId;
    private Integer quantity;
}
