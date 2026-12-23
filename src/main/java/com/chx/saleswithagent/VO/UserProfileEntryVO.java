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
    private String value;
    private Double confidence;
    private Integer evidenceCount;
    private String source;
    private LocalDateTime lastEvidenceAt;
    private LocalDateTime expiresAt;
    private LocalDateTime updatedAt;
}
