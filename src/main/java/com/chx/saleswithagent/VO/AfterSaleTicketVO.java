package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Data
public class AfterSaleTicketVO {
    private String ticketNo;
    private String orderNo;
    private String afterSaleType;
    private String status;
    private String reasonCode;
    private String reasonText;
    private Map<String, Object> selfReportedFacts;
    private BigDecimal applyAmount;
    private BigDecimal refundAmount;
    private String policyVersion;
    private String returnCompany;
    private String returnTrackingNo;
    private LocalDateTime returnedAt;
    private String reviewRemark;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private LocalDateTime reviewedAt;
    private LocalDateTime refundedAt;
    private LocalDateTime closedAt;
    private List<AfterSaleItemVO> items;
}
