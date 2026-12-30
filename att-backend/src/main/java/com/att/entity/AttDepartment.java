package com.att.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 部门（统一管理部门清单：人员编辑下拉、导入/抓取归口的依据）。
 * 人员档案 att_person.department 仍存名称字符串（兼容既有查询），
 * 本表是部门名称的"唯一可信来源"。
 */
@Data
@TableName("att_department")
public class AttDepartment {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 部门名称（唯一） */
    private String name;

    /** 排序号，小者靠前 */
    private Integer sort;

    /** 1=启用 0=停用（停用后不可再选，历史人员保留） */
    private Integer enabled;

    /** 上级部门 id；NULL=一级部门，非 NULL=二级部门（最多两级） */
    private Long parentId;

    private LocalDateTime createTime;

    /** 列表页展示用：直属在职人数（非表字段） */
    private transient Integer memberCount;

    /** 列表页展示用：含下级二级部门的在职总人数（非表字段） */
    private transient Integer totalMemberCount;

    /** 列表页展示用：下级二级部门数量（非表字段） */
    private transient Integer childCount;

    /** 列表页展示用：层级 1=一级 2=二级（非表字段） */
    private transient Integer level;

    /** 列表页展示用：上级部门名称（非表字段） */
    private transient String parentName;

    /** 编辑用：显式置 true 表示把二级部门改为一级部门（非表字段） */
    private transient Boolean detachParent;
}
