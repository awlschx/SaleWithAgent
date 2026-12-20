package com.chx.saleswithagent.Constant;

import java.util.Locale;

/**
 * 售后类型（v1 只支持仅退款与退货退款；换货留到后续版本）。
 */
public enum AfterSaleType {
    REFUND_ONLY,
    RETURN_REFUND;

    public static AfterSaleType parse(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return AfterSaleType.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
