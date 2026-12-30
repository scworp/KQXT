package com.att.dto;

import lombok.Data;

/** 外部考勤同步配置保存请求（系统设置页 → /api/config/zkSync） */
@Data
public class ZkSyncConfigDTO {
    private Boolean enabled;
    private String baseUrl;
    private String username;
    /** 留空/不传表示不修改已保存密码 */
    private String password;
    /** 静态访问令牌（浏览器 F12 抓包获取）；非空时跳过账号密码登录。留空=不修改，传 "__CLEAR__"=清除 */
    private String token;
    private Integer lookbackDays;
    private Integer intervalMin;
    /** 拉取方式：INTERVAL=按间隔 / FIXED=每天定时（FIXED 时 intervalMin 不生效）；空=保持/默认 INTERVAL */
    private String mode;
    /** 每天定时拉取时刻，逗号分隔 HH:mm（如 "10:10,14:40"），仅 FIXED 模式使用 */
    private String times;
    /** 镜像表保留天数（按 synced_at 清理，只删镜像不删投影；0=不清理） */
    private Integer retentionDays;
}
