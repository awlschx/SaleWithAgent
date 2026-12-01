package com.chx.saleswithagent.Common;

import com.chx.saleswithagent.Constant.ErrorCode;
import lombok.Data;

/**
 * 当前请求的用户上下文。
 *
 * 由登录拦截器在 preHandle 中写入，在 afterCompletion 中清理。
 * 业务层通过 requireUserId() / getUserId() 获取当前用户。
 */
@Data
public final class UserContext {

    private UserContext() {
    }

    private static final ThreadLocal<Long> USER_ID = new ThreadLocal<>();
    private static final ThreadLocal<Long> CURRENT_MESSAGE_ID = new ThreadLocal<>();

    /** 拦截器解析 token 后写入当前请求的 userId */
    public static void setUserId(Long userId) {
        USER_ID.set(userId);
    }


    public static void setCurrentMessageId(Long currentMessageId) {
         CURRENT_MESSAGE_ID.set(currentMessageId);
    }

    /** 未登录时返回 null，调用方需要自行判空 */
    public static Long getUserId() {
        return USER_ID.get();
    }

    //设置messageId
    public static Long getCurrentMessageId() {
        return CURRENT_MESSAGE_ID.get();
    }


    /** 未登录时直接抛业务异常，业务代码优先使用这个 */
    public static long requireUserId() {
        Long userId = USER_ID.get();
        if (userId == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "未登录");
        }
        return userId;
    }

    public static boolean isLoggedIn() {
        return USER_ID.get() != null;
    }

    /** 请求结束必须调用，防止 Tomcat 复用线程时串用户 */
    public static void clear() {
        USER_ID.remove();
        CURRENT_MESSAGE_ID.remove();
    }
}
