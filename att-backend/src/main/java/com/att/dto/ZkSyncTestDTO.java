package com.att.dto;

import lombok.Data;

/** 外部考勤测试连接请求：字段留空时回退使用已保存配置（密码不落响应/日志） */
@Data
public class ZkSyncTestDTO {
    private String baseUrl;
    private String username;
    /** 留空时使用已保存（解密后）的密码 */
    private String password;
    /** 静态访问令牌（可选）：非空时优先用它测试，跳过账号密码登录 */
    private String token;
}
