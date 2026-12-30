package com.att.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 操作审计日志
 */
@Data
@TableName("att_op_log")
public class AttOpLog {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private String username;
    private String operatorRole; // 操作时角色快照：MANAGER查询时凭此过滤ADMIN记录，账号删除后密级不丢
    private String action;    // RULE_SAVE / USER_DELETE / DAILY_HANDLE ...
    private String target;    // 操作对象描述
    private String detail;
    private String ip;
    private LocalDateTime createTime;
}
