package com.chx.saleswithagent.VO;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 画像条目视图（显式偏好或行为推断标签）。
 */
@Data
public class UserProfileEntryVO {
    private Long id;
    /** explicit / inferred */
    private String entryType;
    private String attribute;
    /** 中文展示标签（来自画像条目或属性注册表），Python 无需维护静态属性字典。 */
    private String attributeLabel;
    private String value;
    private Double confidence;
    private Integer evidenceCount;
    private String source;
    private LocalDateTime lastEvidenceAt;
    private LocalDateTime expiresAt;
    private LocalDateTime updatedAt;
}
