package com.chx.saleswithagent.DTO;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * Python Agent 写入显式偏好候选的请求（画像主数据仍由 Java 校验、合并、落库）。
 */
@Data
public class UserProfilePreferenceRequest {
    /** 来源标识，如 conversation:12:turn:34；与证据唯一键一起保证重试幂等 */
    private String sourceId;
    private List<PreferenceItem> preferences = new ArrayList<>();

    @Data
    public static class PreferenceItem {
        private String attribute;
        private String value;
        private Double confidence;
        private String evidence;
    }
}
