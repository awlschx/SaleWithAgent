package com.chx.saleswithagent.DTO;

import lombok.Data;

import java.time.LocalDateTime;

/** 商城后台轮播图新增/编辑请求 */
@Data
public class AdminBannerDTO {
    private String title;
    private String description;
    private String buttonText;
    private String bgColor;
    /** CATEGORY / PRODUCT / COUPON / URL */
    private String linkType;
    private String linkTarget;
    private Integer sort;
    private Integer enabled;
    private LocalDateTime startAt;
    private LocalDateTime endAt;
    private String image;
}
