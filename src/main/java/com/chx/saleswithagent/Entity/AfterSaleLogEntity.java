package com.chx.saleswithagent.Entity;

import lombok.Data;

import java.time.LocalDateTime;

@Data
public class AfterSaleLogEntity {
    private Long id;
    private Long ticketId;
    private String action;
    private String fromStatus;
    private String toStatus;
    /** USER / ADMIN / SYSTEM */
    private String operatorType;
    private String operatorId;
    private String remark;
    private String traceId;
    private LocalDateTime createdAt;
}
