package com.chx.saleswithagent.DTO;

import lombok.Data;

import java.util.List;
import java.util.Map;

@Data
public class AfterSaleApplyDTO {
    private String orderNo;
    /** REFUND_ONLY / RETURN_REFUND */
    private String afterSaleType;
    private List<AfterSaleItemDTO> items;
    private String reasonCode;
    private String reasonText;
    /** 用户自述事实（未核验）：如 itemOpened / qualityIssue / description */
    private Map<String, Object> selfReportedFacts;
}
