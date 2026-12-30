package com.att.dto;

import lombok.Data;

import java.util.List;

/**
 * 异常处置请求
 * 新口径：按统计点处置（points: [{periodNo, kind:{IN|OUT}}]）；
 * 兼容旧调用：fixMorning / fixAfternoon（等价该时段全部方向）
 */
@Data
public class HandleDTO {
    private Long id;              // att_daily 行ID（新口径可不传）
    private String attNumber;     // 新口径必传
    private String date;          // 新口径必传
    private String type;          // CORRECT=补卡 EXEMPT=免责 CONFIRM=确认异常
    private Boolean fixMorning;   // 兼容：修正上午时段
    private Boolean fixAfternoon; // 兼容：修正下午时段
    private List<Point> points;   // 新口径：要修正的统计点
    private String remark;

    @Data
    public static class Point {
        private Integer periodNo;
        private String kind;      // IN / OUT / *（该时段全部方向）
    }
}