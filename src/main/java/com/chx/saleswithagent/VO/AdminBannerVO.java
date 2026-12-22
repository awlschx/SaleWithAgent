package com.chx.saleswithagent.VO;

import lombok.Data;

import java.time.LocalDateTime;

/** 商城后台轮播图视图 */
@Data
public class AdminBannerVO {
    private Long id;
    private String title;
    private String description;
    private String buttonText;
    private String bgColor;
    private String linkType;
    private String linkTarget;
    private Integer sort;
    private Integer enabled;
    private LocalDateTime startAt;
    private LocalDateTime endAt;
    private String image;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
