package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;

/** 当前一次监控巡检命中的告警信号（稳定 key + 实时数值） */
@Data
public class SeckillAlertItemVO {
    private String alertKey;
    private String alertType;
    private String severity;
    private String message;
    private BigDecimal metricValue;
    private BigDecimal thresholdValue;
}
