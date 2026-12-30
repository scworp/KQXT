package com.att.service;

import com.att.dto.NameCandidateDTO;
import com.att.entity.AttPerson;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 姓名模糊匹配单测（{@link NameMatcher} 纯函数）。
 * <p>
 * 锁定候选口径与噪音边界：同名/同音/包含/形近四类、两字名相差一字不报（张三 vs 张四）、
 * 排序规则（分值 → 同部门加权 → 在职优先 → 考勤号）、Top3 上限。
 */
class NameMatcherTest {

    private static AttPerson p(String att, String name, String dept, int status) {
        AttPerson x = new AttPerson();
        x.setId((long) Math.abs(att.hashCode()));
        x.setAttNumber(att);
        x.setName(name);
        x.setDepartment(dept);
        x.setStatus(status);
        x.setDeleted(0);
        return x;
    }

    @Test
    @DisplayName("归一化：空白/间隔号/全半角不影响精确同名；精确同名排在最前")
    void normalizeAndExactMatch() {
        List<AttPerson> pool = List.of(p("298", "屈怡", "总公司", 1));
        for (String input : List.of("屈 怡", "屈·怡", "屈　怡", " 屈怡 ")) {
            List<NameCandidateDTO> r = NameMatcher.rank(input, "", pool);
            assertEquals(1, r.size(), input);
            NameCandidateDTO c = r.get(0);
            assertEquals("298", c.getAttNumber());
            assertEquals("屈怡", c.getPersonName());
            assertEquals("同名", c.getReason());
            assertEquals(1.0, c.getScore());
        }
        assertEquals("屈怡", NameMatcher.normalize(" 屈·怡　"));
    }

    @Test
    @DisplayName("同音：拼音一致（无声调）命中「同音」0.88")
    void homophoneMatch() {
        List<NameCandidateDTO> r = NameMatcher.rank("张玮", "", List.of(p("101", "张伟", "办公室", 1)));
        assertEquals(1, r.size());
        assertEquals("同音", r.get(0).getReason());
        assertEquals(0.88, r.get(0).getScore());
        assertEquals("101", r.get(0).getAttNumber());

        // 三字名同样适用
        List<NameCandidateDTO> r2 = NameMatcher.rank("李明", "", List.of(p("102", "李鸣", "办公室", 1)));
        assertEquals(1, r2.size());
        assertEquals("同音", r2.get(0).getReason());
    }

    @Test
    @DisplayName("姓名包含：一方包含另一方（至少 2 字）命中「姓名包含」0.78")
    void containsMatch() {
        List<NameCandidateDTO> r = NameMatcher.rank("欧阳娜", "", List.of(p("201", "欧阳娜娜", "综合股", 1)));
        assertEquals(1, r.size());
        assertEquals("姓名包含", r.get(0).getReason());
        assertEquals(0.78, r.get(0).getScore());
        assertEquals("欧阳娜娜", r.get(0).getPersonName());
    }

    @Test
    @DisplayName("形近：长度≥3 且只差一个字命中「形近」0.74；两字名差一字不报（张三 vs 张四）")
    void nearMatchOnlyForLongNames() {
        List<NameCandidateDTO> hit = NameMatcher.rank("陈志强", "", List.of(p("301", "陈志刚", "办公室", 1)));
        assertEquals(1, hit.size());
        assertEquals("形近（相差1字）", hit.get(0).getReason());
        assertEquals(0.74, hit.get(0).getScore());

        List<NameCandidateDTO> miss = NameMatcher.rank("张三", "", List.of(p("302", "张四", "办公室", 1)));
        assertTrue(miss.isEmpty(), "两字名只差一个字不应打扰用户");

        // 长度 3 但相差两个字也不报
        assertTrue(NameMatcher.rank("陈志强", "", List.of(p("303", "陈大伟", "办公室", 1))).isEmpty());
    }

    @Test
    @DisplayName("排序：精确同名优先 → 同部门加权 → 在职优先 → 考勤号；最多返回 3 个")
    void rankingAndCap() {
        List<AttPerson> pool = new ArrayList<>();
        pool.add(p("4001", "王丽", "财务科", 1));   // 同名（不同部门）
        pool.add(p("4002", "王丽", "办公室", 0));   // 同名（同部门但在职状态=0）
        pool.add(p("4003", "王丽", "办公室", 1));   // 同名（同部门在职）→ 应排第一
        pool.add(p("4004", "王莉", "办公室", 1));   // 同音
        pool.add(p("4005", "王俐", "办公室", 1));   // 同音

        List<NameCandidateDTO> r = NameMatcher.rank("王丽", "办公室", pool);
        assertEquals(3, r.size(), "最多 Top3");
        assertEquals("4003", r.get(0).getAttNumber()); // 同名+同部门+在职
        assertEquals("4002", r.get(1).getAttNumber()); // 同名+同部门（停用也排在跨部门同名之前）
        assertEquals("4001", r.get(2).getAttNumber()); // 同名跨部门
        assertFalse(r.stream().anyMatch(c -> "同音".equals(c.getReason())), "同音候选应被 Top3 截断");

        // 去掉同部门两个同名后，同音按考勤号升序补位
        List<AttPerson> pool2 = List.of(
            p("5002", "王莉", "", 1),
            p("5001", "王俐", "", 1));
        List<NameCandidateDTO> r2 = NameMatcher.rank("王丽", "", pool2);
        assertEquals(2, r2.size());
        assertEquals("5001", r2.get(0).getAttNumber());
        assertEquals("5002", r2.get(1).getAttNumber());
    }

    @Test
    @DisplayName("入参边界：空姓名/空池返回空；无名字或无法相似的人员不会进入候选")
    void edgeCases() {
        assertTrue(NameMatcher.rank(null, null, List.of(p("1", "张三", "", 1))).isEmpty());
        assertTrue(NameMatcher.rank("  ", null, List.of(p("1", "张三", "", 1))).isEmpty());
        assertTrue(NameMatcher.rank("张三", "", null).isEmpty());
        assertTrue(NameMatcher.rank("张三", "", Collections.emptyList()).isEmpty());

        AttPerson noName = p("2", "", "办公室", 1);
        noName.setName("   ");
        assertTrue(NameMatcher.rank("张三", "", List.of(noName)).isEmpty());
        // 完全不像的人不进入候选
        assertTrue(NameMatcher.rank("张三", "", List.of(p("3", "李四", "办公室", 1))).isEmpty());
    }

    @Test
    @DisplayName("排除占位考勤号自身：不会把自己列成候选，真实候选不被挤掉")
    void excludesSpecifiedAttNumber() {
        List<AttPerson> pool = List.of(
            p("RG-9001", "屈 怡", "总公司", 1),  // 本次导入刚建的占位人员（同名）
            p("298", "屈怡", "总公司", 1));       // 真实档案
        // 不排除时两者都是同名候选
        assertEquals(2, NameMatcher.rank("屈 怡", "总公司", pool).size());
        // 排除占位考勤号后只剩真实档案
        List<NameCandidateDTO> r = NameMatcher.rank("屈 怡", "总公司", pool, "RG-9001");
        assertEquals(1, r.size());
        assertEquals("298", r.get(0).getAttNumber());
        assertEquals("同名", r.get(0).getReason());
        // 占位人员恰好是同音场景也一样被排除
        List<AttPerson> pool2 = List.of(p("RG-9002", "张玮", "", 1), p("101", "张伟", "", 1));
        List<NameCandidateDTO> r2 = NameMatcher.rank("张玮", "", pool2, "RG-9002");
        assertEquals(1, r2.size());
        assertEquals("101", r2.get(0).getAttNumber());
    }

    @Test
    @DisplayName("编辑距离与拼音基础函数")
    void helpers() {
        assertEquals(0, NameMatcher.levenshtein("abc", "abc"));
        assertEquals(1, NameMatcher.levenshtein("abc", "abd"));
        assertEquals(2, NameMatcher.levenshtein("abcd", "abxy"));
        assertEquals(3, NameMatcher.levenshtein("", "abc"));
        // 同音字拼音一致
        net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat fmt =
            new net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat();
        fmt.setToneType(net.sourceforge.pinyin4j.format.HanyuPinyinToneType.WITHOUT_TONE);
        fmt.setCaseType(net.sourceforge.pinyin4j.format.HanyuPinyinCaseType.LOWERCASE);
        assertEquals(NameMatcher.pinyin("张伟", fmt), NameMatcher.pinyin("张玮", fmt));
        assertEquals("zhangsan", NameMatcher.pinyin("张三", fmt));
    }
}
