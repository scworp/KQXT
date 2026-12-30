package com.att.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@TableName("att_holiday")
public class AttHoliday {
    @TableId(type = IdType.AUTO)
    private Long id;
    private LocalDate date;
    private String type;    // REST / HOLIDAY
    private String remark;
    private LocalDateTime createTime;
}
