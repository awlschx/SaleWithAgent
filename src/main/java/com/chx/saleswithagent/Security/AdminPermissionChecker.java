package com.chx.saleswithagent.Security;

import com.chx.saleswithagent.Constant.AdminRole;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 四类管理员角色的权限矩阵。
 *
 * SUPER_ADMIN：全部权限；
 * OPERATOR：运营/活动/库存/对账/商品/订单/优惠券/轮播图，售后只读；
 * AFTER_SALE_REVIEWER：概览只读、订单只读、售后查看与审核；
 * MONITOR_VIEWER：全部只读监控视图，不允许任何写操作。
 */
public final class AdminPermissionChecker {

    private AdminPermissionChecker() {
    }

    private static final Map<String, Set<AdminPermission>> ROLE_PERMISSIONS = Map.of(
            AdminRole.SUPER_ADMIN.name(), EnumSet.allOf(AdminPermission.class),
            AdminRole.OPERATOR.name(), EnumSet.of(
                    AdminPermission.DASHBOARD_VIEW, AdminPermission.ALERT_MANAGE,
                    AdminPermission.ACTIVITY_VIEW, AdminPermission.ACTIVITY_MANAGE,
                    AdminPermission.RECONCILE_VIEW, AdminPermission.RECONCILE_MANAGE,
                    AdminPermission.AFTER_SALE_VIEW,
                    AdminPermission.PRODUCT_VIEW, AdminPermission.PRODUCT_MANAGE,
                    AdminPermission.ORDER_VIEW, AdminPermission.ORDER_MANAGE,
                    AdminPermission.COUPON_VIEW, AdminPermission.COUPON_MANAGE,
                    AdminPermission.BANNER_VIEW, AdminPermission.BANNER_MANAGE),
            AdminRole.AFTER_SALE_REVIEWER.name(), EnumSet.of(
                    AdminPermission.DASHBOARD_VIEW,
                    AdminPermission.ORDER_VIEW,
                    AdminPermission.AFTER_SALE_VIEW, AdminPermission.AFTER_SALE_REVIEW),
            AdminRole.MONITOR_VIEWER.name(), EnumSet.of(
                    AdminPermission.DASHBOARD_VIEW,
                    AdminPermission.ACTIVITY_VIEW,
                    AdminPermission.RECONCILE_VIEW,
                    AdminPermission.AFTER_SALE_VIEW,
                    AdminPermission.PRODUCT_VIEW,
                    AdminPermission.ORDER_VIEW,
                    AdminPermission.COUPON_VIEW,
                    AdminPermission.BANNER_VIEW)
    );

    public static boolean has(String roleCode, AdminPermission permission) {
        if (roleCode == null || permission == null) {
            return false;
        }
        if (permission == AdminPermission.AUTHENTICATED) {
            return AdminRole.isValid(roleCode);
        }
        Set<AdminPermission> permissions = ROLE_PERMISSIONS.get(roleCode);
        return permissions != null && permissions.contains(permission);
    }

    public static Set<AdminPermission> permissionsFor(String roleCode) {
        if (roleCode == null) {
            return Set.of();
        }
        return ROLE_PERMISSIONS.getOrDefault(roleCode, Set.of());
    }
}
