package com.att.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalTime;
import java.time.LocalDateTime;

@Data
@TableName("att_whitelist")
public class AttWhitelist {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long personId;
    private String personName;
    private String attNumber;
    private String coverPeriod;    // 覆盖时段: MORNING / AFTERNOON / ALL
    private LocalTime randomStart; // 随机窗口起
    private LocalTime randomEnd;   // 随机窗口止
    private Integer enabled;       // 1启用 0停用
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
