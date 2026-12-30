package com.att.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 导入后「未自动归属」的考勤号分组：
 * 文件里的考勤号在系统中没有档案，且姓名不是「唯一精确同名」——系统已按源数据建了占位人员并入库
 * （不丢数据），同时给出姓名相近的 Top3 候选，操作者可点选纠正确认归属。
 */
@Data
public class ImportUnmatchedGroupDTO {
    /** 文件中未建档的考勤号（占位人员的考勤号） */
    private String attNumber;
    private String personName;
    private String department;
    /** 本文件中该考勤号的有效行数（去重后） */
    private int rowCount;
    /** 本批实际入库条数 */
    private int importedRows;
    /** 姓名相近候选（最多 3 个；为空则不会出现在待确认列表中） */
    private List<NameCandidateDTO> candidates = new ArrayList<>();
}
