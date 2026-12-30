package com.att.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;

@Data
@TableName("att_role_menu")
public class AttRoleMenu {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String role;
    private String menuKey;
}
