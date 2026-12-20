package com.chx.saleswithagent.Entity;

import com.chx.saleswithagent.VO.AddressVO;
import com.chx.saleswithagent.VO.OrderItemsVO;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

@Data
public class OrdersEntity {
    private Long id;
    private Long userId;
    private String orderNo;
    private String status;
    /** 0=普通订单，1=秒杀订单 */
    private Integer orderType;
    /** 秒杀资格 id，普通订单为 null */
    private String seckillQualificationId;
    /** 待支付截止时间（秒杀单落单后 15 分钟） */
    private LocalDateTime payExpireAt;
    /** 支付成功时间：支付回调幂等判断 */
    private LocalDateTime paidAt;
    /** 支付流水号：支付回调幂等与对账 */
    private String paymentNo;
    private BigDecimal itemAmount;
    private BigDecimal shipFee;
    private BigDecimal discount;
    private BigDecimal payAmount;
    private AddressVO addressSnapshot;
    private Long userCouponId;
    /** 1=本单已扣库存；0=历史订单（旧逻辑从未扣库存），取消时据此决定是否回补 */
    private Boolean stockDeducted;
    /** 1=本单商品件数已计入 products.sales；0=历史订单未计入，取消时不回退销量 */
    private Boolean salesCounted;
    /** 下单幂等键，同一用户同一键只会落一张订单 */
    private String idempotencyKey;
    private LocalDateTime createdAt;
    private LocalDateTime shipTime;
    private LocalDateTime receiveTime;
}
