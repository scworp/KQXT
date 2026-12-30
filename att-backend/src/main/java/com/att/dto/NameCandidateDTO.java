package com.att.dto;

import lombok.Data;

/**
 * 导入未归属行的候选人员（姓名模糊匹配，供操作者点选纠正归属）。
 */
@Data
public class NameCandidateDTO {
    private String attNumber;
    private String personName;
    private String department;
    /** 人员状态：1 在职 / 0 停用（仅作提示，排序时在职优先） */
    private Integer status;
    /** 相似度分值（1.00 同名 / 0.88 同音 / 0.78 姓名包含 / 0.74 形近差1字） */
    private Double score;
    /** 命中原因：同名 / 同音 / 姓名包含 / 形近（相差1字） */
    private String reason;
}
