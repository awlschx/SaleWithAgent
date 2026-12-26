package com.chx.saleswithagent.Constant;

public enum ErrorCode {
    COMMON_ERROR(400,"错误"),
    PHONE_EXIST(40900,"该手机号已注册"),
    USER_EXIST(400,"该用户已登录"),
    ORDER_ITEMS_EMPTY(40004,"结算商品为空"),
    COUPON_INVALID(40005,"优惠券不存在或已被使用"),
    REVIEW_NOT_FOUND(40009,"评价不存在或已下架"),
    ORDER_NOT_FOUND(40006,"订单不存在或无权操作"),
    ORDER_NOT_FINISHED(40007,"订单完成后才能评价"),
    REVIEW_DUPLICATED(40008,"该商品已评价过了"),
    STOCK_NOT_ENOUGH(40010,"商品库存不足"),
    ORDER_STATUS_INVALID(40011,"订单当前状态不允许该操作"),
    AFTER_SALE_NOT_ALLOWED(40012,"不好意思，不允许退货"),
    AFTER_SALE_NOT_FOUND(40013,"售后单不存在或无权查看"),
    AFTER_SALE_STATUS_INVALID(40014,"售后单当前状态不允许该操作"),
    AFTER_SALE_DUPLICATED(40015,"该订单已有进行中的售后申请"),
    AFTER_SALE_ITEM_INVALID(40016,"售后商品不在订单中或数量不合法"),
    AFTER_SALE_IN_PROGRESS(40017,"订单存在进行中的售后，暂不能取消"),
    SUPPORT_CONVERSATION_LIMIT(40018,"最多可同时拥有 8 个客服对话"),
    HEADER_ERROR(401,"请求头错误");

    private final int code;
    private final String message;

    ErrorCode(int code, String message) {
        this.code = code;
        this.message = message;
    }

    public int getCode() {
        return code;
    }

    public String getMessage() {
        return message;
    }
}
