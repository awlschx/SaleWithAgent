package com.chx.saleswithagent.VO;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 秒杀提交响应。
 *
 * state 与最终文案（用户侧已定稿）：
 * - PROCESSING：已受理，前端进入轮询；
 * - SUCCESS：已有成功订单（直接展示已有结果）；
 * - DUPLICATE_CLICK：请勿重复点击；
 * - FAILED：reason + failure message（活动未开始/活动已结束/已售罄/系统繁忙/活动已停止等）。
 */
@Data
public class SeckillSubmitVO {

    public static final String STATE_PROCESSING = "PROCESSING";
    public static final String STATE_SUCCESS = "SUCCESS";
    public static final String STATE_DUPLICATE_CLICK = "DUPLICATE_CLICK";
    public static final String STATE_FAILED = "FAILED";

    private String state;
    private String message;

    /** 提交上下文，供前端展示/结果轮询 */
    private Long activityId;
    private Long productId;

    /** 受理成功时返回，供前端/结果接口查询 */
    private String qualificationId;

    /** 已有成功订单时返回 */
    private String orderNo;
    private LocalDateTime payExpireAt;

    /** FAILED 时的原因码：NOT_STARTED / ENDED / SOLD_OUT / SYSTEM_BUSY / FROZEN */
    private String reason;
}
