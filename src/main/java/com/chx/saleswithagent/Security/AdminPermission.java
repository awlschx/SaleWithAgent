package com.chx.saleswithagent.Security;

/** 管理端接口权限点（由 AdminAuthenticationInterceptor 按角色校验） */
public enum AdminPermission {
    AUTHENTICATED,
    DASHBOARD_VIEW,
    ACTIVITY_VIEW,
    ACTIVITY_MANAGE,
    RECONCILE_VIEW,
    RECONCILE_MANAGE,
    AFTER_SALE_VIEW,
    AFTER_SALE_REVIEW,
    PRODUCT_VIEW,
    PRODUCT_MANAGE,
    ORDER_VIEW,
    ORDER_MANAGE,
    COUPON_VIEW,
    COUPON_MANAGE,
    BANNER_VIEW,
    BANNER_MANAGE,
    ALERT_MANAGE,
    ADMIN_USER_MANAGE
}
