package com.att.common;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 接口所需功能点权限。启动时会扫描全部 /api 接口，
 * 未标注 @RequirePerm 或 @AllowAny 的接口将导致启动失败（防漏标导致越权）。
 */
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface RequirePerm {
    /** 权限码，多个表示需同时具备 */
    String[] value();
}
