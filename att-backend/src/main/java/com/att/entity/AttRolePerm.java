package com.att.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * 角色权限模板：角色作为"常用权限组合预设"，账号可在此基础上单独加授/禁止
 */
@Data
@TableName("att_role_perm")
public class AttRolePerm {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String role;
    private String permCode;
}
