package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 售后只读预检结果：
 * - decision/reasonCode/matchedRuleId/message 由 Java 售后规则元数据引擎（AfterSaleRuleMetadataService）权威给出；
 * - items/itemsValid/itemErrorCode/applyAmount/maxRefundAmount 为 Java 业务规则权威计算结果；
 * - 商品行数量/金额校验口径与 AfterSaleServiceImpl.apply 共用同一评价方法，避免两处漂移；
 * - Python Agent 以本接口的 decision 作为资格结论，Python 政策只负责解释/引用条款。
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
    /** Java 规则元数据引擎的权威结论：eligible / ineligible / need_info */
    private String decision;
    /** 结论原因码，与 Python 政策 reason_code 对齐（如 PENDING_SHIP_REFUND_ELIGIBLE） */
    private String reasonCode;
    /** 命中的订单级规则 id（如 AS-201）；AS-002 换货规则也会返回 */
    private String matchedRuleId;
    private String matchedRuleTitle;
    /** 面向用户的结论文案 */
    private String message;
    /**
     * 订单级规则通过但商品行校验失败时，保存原订单级规则 id（如 AS-201），
     * 此时 matchedRuleId 为 null、reasonCode=AFTER_SALE_ITEM_INVALID。
     */
    private String orderRuleId;
    private String decisionSource;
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
