package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

@Data
public class OrdersVO {
    private Long id;
    private String orderNo;
    private String status;
    /** 0=普通订单，1=秒杀订单 */
    private Integer orderType;
    /** 待支付截止时间，非待支付单为 null */
    private LocalDateTime payExpireAt;
    /** 支付成功时间 */
    private LocalDateTime paidAt;
    private BigDecimal itemAmount;
    private BigDecimal shipFee;
    private BigDecimal discount;
    private BigDecimal payAmount;
    private AddressVO addressSnapshot;
    private Long userCouponId;
    private LocalDateTime createdAt;
    private LocalDateTime shipTime;
    private LocalDateTime receiveTime;
    /** 当前/最近有效售后单状态码（PENDING_REVIEW/APPROVED/RETURNING/COMPLETED），无则为 null */
    private String afterSaleStatus;
    /** 售后状态展示文案（售后待审核/退货待寄回/退货中/已退款/已退货退款） */
    private String afterSaleStatusText;
    /** 售后类型 REFUND_ONLY / RETURN_REFUND，无则为 null */
    private String afterSaleType;
    /** 最近一张有效售后单号 */
    private String afterSaleTicketNo;
    /** 是否存在进行中的售后单（PENDING_REVIEW/APPROVED/RETURNING） */
    private Boolean afterSaleActive;
    private List<OrderItemsVO> items;
}
