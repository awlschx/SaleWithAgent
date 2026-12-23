package com.chx.saleswithagent.VO;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 用户画像快照（内部 Agent 接口与用户查看接口共用）。
 */
@Data
public class UserProfileVO {
    private Long userId;
    private Integer version;
    private LocalDateTime updatedAt;
    private List<UserProfileEntryVO> explicitPreferences = new ArrayList<>();
    private List<UserProfileEntryVO> inferredTags = new ArrayList<>();
}
