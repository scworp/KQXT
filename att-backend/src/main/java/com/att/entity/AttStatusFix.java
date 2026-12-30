package com.att.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;

@Data
@TableName("att_status_fix")
public class AttStatusFix {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String attNumber;
    private String date;
    private String period;    // 兼容列：morning / afternoon（旧数据）或 1_IN 形式（新数据）
    private Integer periodNo; // 时段序号（新粒度）
    private String kind;      // IN=签到 / OUT=签退 / *=该时段全部方向（旧数据语义）
    private String fixType;   // 修正类型：外出 / 开会 / 请假 / 出差 / 其他
    private String fixUser;
    private String remark;
    private String fixTime;
    /** 处置引用号：由异常处置写入时填充，撤销处置按此删除本次写入的修正（手动修正/导入修正为空） */
    private String handleRef;
    /** 修正来源：区分记录页手工单条修正与核销导入/集体外出/异常处置/直接编辑 */
    private String origin;

    /** 考勤记录页「修正」按钮单条手工修正（唯一可按账号授权隐藏的来源） */
    public static final String ORIGIN_RECORD_FIX = "RECORD_FIX";
    /** 请假/外出统计表导入核销 */
    public static final String ORIGIN_BATCH_IMPORT = "BATCH_IMPORT";
    /** 集体外出登记 */
    public static final String ORIGIN_OUTGOING = "OUTGOING";
    /** 超管直接编辑（状态部分） */
    public static final String ORIGIN_ADMIN_EDIT = "ADMIN_EDIT";
    /** 异常考勤处置 */
    public static final String ORIGIN_EXCEPTION_HANDLE = "EXCEPTION_HANDLE";
}
