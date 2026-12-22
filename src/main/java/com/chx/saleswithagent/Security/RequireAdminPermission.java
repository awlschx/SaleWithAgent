package com.chx.saleswithagent.Security;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** 标注管理端接口所需权限；可放在类上作为默认权限，方法上的标注优先。 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface RequireAdminPermission {
    AdminPermission value();
}
