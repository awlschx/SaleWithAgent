package com.chx.saleswithagent.Utils;

/*
*手机号脱敏：只给内部接口/客服场景使用，禁止把明文手机号透出到 Python 模型侧
*11 位手机号输出 138****5678；其它长度按“保留首尾、中间打码”降级处理
 */
public final class PhoneMaskUtil {

    private PhoneMaskUtil() {
    }

    public static String mask(String phone) {
        if (phone == null) {
            return null;
        }
        String p = phone.trim();
        if (p.isEmpty()) {
            return null;
        }
        if (p.length() >= 8) {
            return p.substring(0, 3) + "****" + p.substring(p.length() - 4);
        }
        if (p.length() >= 3) {
            return p.charAt(0) + "****" + p.charAt(p.length() - 1);
        }
        return "****";
    }
}
