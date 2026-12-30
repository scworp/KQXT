package com.att.dto;

import lombok.Data;
import java.util.List;

@Data
public class ImportResultDTO {
    private String batchNo;
    private int totalRows;
    private int importedRows;
    private int skippedRows;
    private List<String> errors;
    /** 数据质检发现（时钟异常/未来时间等可疑数据） */
    private List<String> qualityIssues;
    /** 本批次中被恢复的软删除人员数量（原记录因人员已删除而无法补录） */
    private int revivedPersons;
    /** 因"库中已存在同人同时间记录"而跳过的行数（重复导入） */
    private int duplicateRows;
    /** 因关键字段缺失或时间无法解析而跳过的行数 */
    private int invalidRows;
    /** 考勤号未匹配到人员、按姓名唯一兜底归属的行数 */
    private int nameMatchedRows;
    /** 同名歧义（多个同名人员）未自动归属的行数（已按源数据建人，需人工核对部门归属） */
    private int nameAmbiguousRows;
    /** 本批成功导入数据的最早日期（yyyy-MM-dd），无导入则为空 */
    private String dataStartDate;
    /** 本批成功导入数据的最晚日期（yyyy-MM-dd），无导入则为空 */
    private String dataEndDate;
    /** 导入后自动对账（本批文件 vs 设备推送原始记录），只读比对，不影响导入结果 */
    private ImportReconcileDTO reconcile;
    /** I5：未自动归属的考勤号及姓名相近 Top3 候选（已按源数据建人入库，可点选纠正归属） */
    private java.util.List<ImportUnmatchedGroupDTO> unmatchedGroups = new java.util.ArrayList<>();
}
