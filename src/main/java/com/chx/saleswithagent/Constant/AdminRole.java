package com.chx.saleswithagent.Constant;

/** 管理员角色编码（与 admin_user.role_code 对应） */
public enum AdminRole {
    SUPER_ADMIN("超级管理员"),
    OPERATOR("运营"),
    AFTER_SALE_REVIEWER("售后审核"),
    MONITOR_VIEWER("只读监控");

    private final String label;

    AdminRole(String label) {
        this.label = label;
    }

    public String getLabel() {
        return label;
    }

    public static boolean isValid(String code) {
        if (code == null) {
            return false;
        }
        for (AdminRole role : values()) {
            if (role.name().equals(code)) {
                return true;
            }
        }
        return false;
    }
}
