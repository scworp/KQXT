package com.att.dto;

import lombok.Data;

/**
 * 导入解析产物：一行考勤数据的中间表示。
 * <p>
 * 字段由 {@link com.att.service.ImportParser} 按<b>表头名称</b>映射填充，不依赖列顺序，
 * 因此不再使用 EasyExcel 的 {@code @ExcelProperty} 注解（该注解按列索引绑定，
 * 对"表头可能乱序/可能缺列"的终端导出文件不可靠）。
 * <p>
 * 所有字段均为原始文本，时间格式的解析与校验在 AttRecordService#manualImport 中完成。
 */
@Data
public class ImportRowDTO {
    private String department;
    private String name;
    private String attNumber;
    private String punchTime;
    private String recordStatus;
    private String machineNo;
    private String serial;
    private String workType;
    private String compareMethod;
    private String cardNo;
    private String hasMask;
    private String temperature;
}
