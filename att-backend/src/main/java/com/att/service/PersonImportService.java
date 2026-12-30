package com.att.service;

import com.att.entity.AttDepartment;
import com.att.entity.AttPerson;
import com.att.mapper.AttPersonMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 人员花名册批量导入。
 * <p>
 * 与考勤记录导入的关键差异：这里是往人事台账里写主数据，错一条会影响后续所有统计，
 * 因此采用<b>逐行独立</b>策略——某一行不合格只跳过该行并在结果里说明原因，
 * 不让整批失败（几十号人里有一行部门名写错就全部重来，实际操作中无法接受）。
 * <p>
 * 不做整体事务回滚：人员导入是"尽量多导入 + 明确报告失败行"的场景，
 * 部分成功比全部失败对管理员更有用。
 */
@Service
public class PersonImportService {

    private static final Logger log = LoggerFactory.getLogger(PersonImportService.class);

    private final AttPersonMapper personMapper;
    private final AttDepartmentService departmentService;

    public PersonImportService(AttPersonMapper personMapper, AttDepartmentService departmentService) {
        this.personMapper = personMapper;
        this.departmentService = departmentService;
    }

    public Map<String, Object> importBatch(List<PersonImportParser.Row> rows) {
        Map<String, Object> result = new LinkedHashMap<>();
        List<Map<String, Object>> errors = new ArrayList<>();

        // 1) 部门归口：先把本批次涉及的部门与部门表比对，缺失的自动建档
        Set<String> createdDepts = new LinkedHashSet<>();
        Set<String> knownDepts = new HashSet<>(departmentService.listEnabledNames());
        Set<String> seenAttNumbers = new HashSet<>();
        int imported = 0, skipped = 0;

        for (PersonImportParser.Row row : rows) {
            if (row.hasError()) {
                skipped++;
                errors.add(errorItem(row, row.getError()));
                continue;
            }

            // 批次内考勤号重复：Excel 里同一个人被填了两遍是常见笔误
            if (!seenAttNumbers.add(row.getAttNumber())) {
                skipped++;
                errors.add(errorItem(row, "本文件内考勤号重复（前面已有一行使用 " + row.getAttNumber() + "）"));
                continue;
            }

            AttPerson occupied = personMapper.selectOne(new LambdaQueryWrapper<AttPerson>()
                .eq(AttPerson::getAttNumber, row.getAttNumber()).last("LIMIT 1"));
            if (occupied != null) {
                skipped++;
                String reason = Integer.valueOf(1).equals(occupied.getDeleted())
                    ? "考勤号 " + row.getAttNumber() + " 属于已删除人员「" + occupied.getName() + "」，请先在人员列表恢复该人员"
                    : "考勤号 " + row.getAttNumber() + " 已被「" + occupied.getName() + "」占用";
                errors.add(errorItem(row, reason));
                continue;
            }

            String dept = row.getDepartment();
            if (dept != null && !dept.isBlank() && dept.length() > 50) {
                skipped++;
                errors.add(errorItem(row, "部门名称超过 50 个字符"));
                continue;
            }
            if (dept != null && !dept.isBlank() && !knownDepts.contains(dept)) {
                try {
                    AttDepartment d = new AttDepartment();
                    d.setName(dept);
                    d.setEnabled(1);
                    d.setSort(0);
                    departmentService.saveOrUpdate(d);
                    knownDepts.add(dept);
                    createdDepts.add(dept);
                } catch (RuntimeException e) {
                    // 建部门失败不应阻断人员导入，人员照样建，只是部门可能为空
                    log.warn("导入时自动创建部门「{}」失败: {}", dept, e.getMessage());
                }
            }

            try {
                AttPerson p = new AttPerson();
                p.setName(row.getName());
                p.setAttNumber(row.getAttNumber());
                p.setDepartment(dept);
                p.setStatus(row.getStatus() == null ? 1 : row.getStatus());
                p.setDeleted(0);
                p.setHireDate(row.getHireDate() == null || row.getHireDate().isBlank()
                    ? null : java.time.LocalDate.parse(row.getHireDate()));
                p.setLeaveDate(row.getLeaveDate() == null || row.getLeaveDate().isBlank()
                    ? null : java.time.LocalDate.parse(row.getLeaveDate()));
                // 导入即归入「数据保留人员」固定部门：强制登记离职，不纳入考勤统计
                AttPersonService.applyArchiveDeptRule(p, null);
                personMapper.insert(p);
                imported++;
            } catch (RuntimeException e) {
                skipped++;
                String msg = String.valueOf(e.getMessage());
                String reason = msg.contains("att_person.att_number")
                    ? "考勤号 " + row.getAttNumber() + " 已存在（并发写入）" : "写入失败：" + brief(e);
                errors.add(errorItem(row, reason));
            }
        }

        result.put("totalRows", rows.size());
        result.put("importedRows", imported);
        result.put("skippedRows", skipped);
        result.put("createdDepartments", new ArrayList<>(createdDepts));
        result.put("errors", errors.size() > 200 ? errors.subList(0, 200) : errors);
        result.put("errorCount", errors.size());
        return result;
    }

    private static Map<String, Object> errorItem(PersonImportParser.Row row, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("row", row.getRowNo());
        m.put("name", row.getName());
        m.put("attNumber", row.getAttNumber());
        m.put("reason", reason);
        return m;
    }

    private static String brief(Throwable t) {
        String m = t.getMessage();
        if (m == null || m.isBlank()) m = t.getClass().getSimpleName();
        m = m.replaceAll("\\s+", " ").trim();
        return m.length() > 100 ? m.substring(0, 100) + "…" : m;
    }
}
