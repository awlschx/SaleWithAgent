package com.chx.saleswithagent.DTO;

import lombok.Data;

/** 静默告警请求：静默期内不再发送飞书提醒 */
@Data
public class AlertSilenceDTO {
    private Integer minutes;
    private String reason;
}
