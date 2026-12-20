package com.chx.saleswithagent.Entity;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
public class AfterSaleTicketEntity {
    private Long id;
    private String ticketNo;
    private Long userId;
    private String orderNo;
    /** REFUND_ONLY / RETURN_REFUND */
    private String afterSaleType;
    /** PENDING_REVIEW / APPROVED / RETURNING / COMPLETED / REJECTED / CANCELLED */
    private String status;
    private String reasonCode;
    private String reasonText;
    /** 用户自述事实 JSON（未核验） */
    private String selfReportedFacts;
    private BigDecimal applyAmount;
    private BigDecimal refundAmount;
    private String policyVersion;
    private String idempotencyKey;
    private String returnCompany;
    private String returnTrackingNo;
    private LocalDateTime returnedAt;
    private String reviewRemark;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private LocalDateTime reviewedAt;
    private LocalDateTime refundedAt;
    private LocalDateTime closedAt;
}
