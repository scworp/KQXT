package com.att.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * 账号级权限差异：GRANT=模板额外加授，DENY=模板中禁止（DENY 优先）
 */
@Data
@TableName("att_user_perm")
public class AttUserPerm {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private String permCode;
    private String effect; // GRANT / DENY
}
