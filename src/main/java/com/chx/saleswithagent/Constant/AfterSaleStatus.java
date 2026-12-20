package com.chx.saleswithagent.Constant;

import java.util.Locale;

/**
 * 售后单状态机：
 * PENDING_REVIEW -> APPROVED(退货退款待寄回) / COMPLETED(仅退款直接模拟完成) / REJECTED / CANCELLED
 * APPROVED -> RETURNING(用户填回寄物流) / CANCELLED
 * RETURNING -> COMPLETED(管理员确认收到退货)
 */
public enum AfterSaleStatus {
    PENDING_REVIEW,
    APPROVED,
    RETURNING,
    COMPLETED,
    REJECTED,
    CANCELLED;

    public static AfterSaleStatus parse(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return AfterSaleStatus.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public boolean isActive() {
        return this == PENDING_REVIEW || this == APPROVED || this == RETURNING;
    }

    public boolean isTerminal() {
        return this == COMPLETED || this == REJECTED || this == CANCELLED;
    }
}
