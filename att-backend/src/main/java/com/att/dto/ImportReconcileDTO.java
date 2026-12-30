package com.att.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 导入后自动对账结果：本次导入文件的有效打卡 vs 库内设备推送原始记录（source=DEVICE）。
 * <p>
 * 只读比对、不改任何记录；用于回答「导出/导入的文件是不是漏了设备上的卡，
 * 或者文件里的卡设备根本没有」。
 * <ul>
 *   <li>匹配规则：同一考勤号、时间相差 ≤ 60 秒视为同一笔（避免导出只到分钟造成假差异）；</li>
 *   <li>「文件有卡、设备没有」只在「当天有设备原始记录」的日期判定——
 *       某天设备完全没数据（未推送/断网）属于覆盖缺失，不把当天文件行都算成差异；</li>
 *   <li>明细列表各最多返回 50 条，计数为全量。</li>
 * </ul>
 */
@Data
public class ImportReconcileDTO {

    /** COMPARED=已对账；NO_DEVICE_DATA=日期范围内没有设备原始记录（未对账）；NO_FILE_ROWS=没有可对账的有效文件行 */
    private String status;

    /** 对账窗口（本次文件有效行的最早/最晚日期，yyyy-MM-dd） */
    private String startDate;
    private String endDate;

    /** 窗口内设备原始记录条数（source=DEVICE） */
    private int deviceRows;
    /** 本次文件有效打卡条数（按考勤号+时间去重后的行数；含因已存在而跳过的重复行） */
    private int fileRows;
    /** 对上的笔数（同一人、时间相差 ≤60 秒） */
    private int matchedRows;

    /** 设备有卡但文件里没有：总条数 */
    private int deviceOnlyCount;
    /** 文件有卡但设备没有：总条数 */
    private int fileOnlyCount;

    /** 文件日期范围内「有设备原始记录」的日期数 */
    private int deviceActiveDays;
    /** 文件有数据、但当天没有任何设备原始记录的日期数（这些天的文件行不判「设备没有」） */
    private int fileUncoveredDays;

    /** 设备有卡、文件没有：attNumber / personName / punchTime / machineNo / department */
    private List<Map<String, Object>> deviceOnly = new ArrayList<>();
    /** 文件有卡、设备没有：attNumber / personName / punchTime / machineNo / department */
    private List<Map<String, Object>> fileOnly = new ArrayList<>();
}
