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
        /** 开放属性 key：由 Agent 根据用户语义动态给出，不再限制固定枚举。 */
        private String attribute;
        /** 中文展示标签；缺失时使用属性 key 兜底。 */
        private String attributeLabel;
        private String value;
        private Double confidence;
        private String evidence;
        /** single=新值覆盖 / multi=多值累积；缺省 multi。 */
        private String cardinality;
    }
}
