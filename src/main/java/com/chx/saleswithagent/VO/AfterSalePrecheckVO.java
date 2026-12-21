package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 售后只读预检结果：
 * - order 事实（status/orderType/receiveTime/paidAt/afterSaleActive）交给 Python 政策规则引擎；
 * - items/itemsValid/itemErrorCode/applyAmount/maxRefundAmount 为 Java 业务规则权威计算结果；
 * - 商品行数量/金额校验口径与 AfterSaleServiceImpl.apply 共用同一评价方法，避免两处漂移。
 */
@Data
public class AfterSalePrecheckVO {
    private String orderNo;
    private String status;
    private Integer orderType;
    private LocalDateTime receiveTime;
    private LocalDateTime paidAt;
    private Boolean afterSaleActive;
    private String afterSaleType;
    private String policyVersion;
    /** 是否必须整单申请（待发货/待收货/秒杀订单） */
    private Boolean fullOrderRequired;
    /** 调用方是否显式传入 items */
    private Boolean itemsProvided;
    /** 未传 items 但整单类订单自动按整单试算 */
    private Boolean fullOrderAutoSelected;
    /** null=本次未做商品行校验；true/false=校验结果 */
    private Boolean itemsValid;
    /** 商品行校验失败时的 ErrorCode（如 40016），成功/未校验为 null */
    private Integer itemErrorCode;
    private String itemErrorMessage;
    /** 本次选中商品行的预检退款金额；未选中或校验失败为 null */
    private BigDecimal applyAmount;
    /** 已完成普通订单未指定 items 时，按剩余可退数量估算的最大可退金额；其他情况可为 null */
    private BigDecimal maxRefundAmount;
    private List<AfterSalePrecheckItemVO> items;
}
