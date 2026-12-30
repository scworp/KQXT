package com.att.service;

import com.att.dto.NameCandidateDTO;
import com.att.entity.AttPerson;
import net.sourceforge.pinyin4j.PinyinHelper;
import net.sourceforge.pinyin4j.format.HanyuPinyinCaseType;
import net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat;
import net.sourceforge.pinyin4j.format.HanyuPinyinToneType;
import net.sourceforge.pinyin4j.format.HanyuPinyinVCharType;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 姓名模糊匹配（纯函数）：导入未归属行的候选人员提示。
 * <p>
 * 只做「建议」不做自动归属：唯一精确同名仍由导入主流程自动归属；
 * 未建档 / 同名多人时这里给出 Top3 候选，操作者点选后才移动记录。
 * <p>
 * 规则（均为可解释的确定性规则，不调外部服务）：
 * <ul>
 *   <li><b>同名</b> 1.00：归一化后完全一致（去空白/标点、全半角统一、英文小写）；</li>
 *   <li><b>同音</b> 0.88：拼音（无声调）完全一致，如「张三 / 张珊」；</li>
 *   <li><b>姓名包含</b> 0.78：一方包含另一方（最少 2 字），如「欧阳娜 / 欧阳娜娜」；</li>
 *   <li><b>形近（相差1字）</b> 0.74：长度 ≥3 且编辑距离为 1（只差一个字，避免「张三/张四」这类两字名噪音）；</li>
 * </ul>
 * 排序：得分优先、同部门轻微加权（+0.03 仅参与排序不改展示分值）、在职优先、考勤号升序；最多 3 个。
 */
public final class NameMatcher {

    /** 最多返回候选个数 */
    public static final int MAX_CANDIDATES = 3;
    /** 低于该分值不进入候选 */
    public static final double MIN_SCORE = 0.7;

    public static final String REASON_EXACT = "同名";
    public static final String REASON_HOMOPHONE = "同音";
    public static final String REASON_CONTAINS = "姓名包含";
    public static final String REASON_NEAR = "形近（相差1字）";

    private NameMatcher() {
    }

    /**
     * @param rawName 文件中的姓名（可含空白/标点/全角）
     * @param department 文件中的部门（仅用于同部门排序加权，可为空）
     * @param pool 候选人员池（通常为全部未删除人员）
     * @return 最多 3 个候选，按相似度降序
     */
    public static List<NameCandidateDTO> rank(String rawName, String department, List<AttPerson> pool) {
        return rank(rawName, department, pool, null);
    }

    /**
     * @param excludeAttNumber 需要排除的考勤号（导入场景排除本次新建的占位人员自身，避免"自己归给自己"占掉候选位）
     */
    public static List<NameCandidateDTO> rank(String rawName, String department, List<AttPerson> pool,
                                              String excludeAttNumber) {
        List<NameCandidateDTO> out = new ArrayList<>();
        String target = normalize(rawName);
        if (target.isEmpty() || pool == null || pool.isEmpty()) return out;

        HanyuPinyinOutputFormat fmt = // pinyin4j 格式对象仅承载配置，每次调用独立构造保证线程安全
            new HanyuPinyinOutputFormat();
        fmt.setToneType(HanyuPinyinToneType.WITHOUT_TONE);
        fmt.setCaseType(HanyuPinyinCaseType.LOWERCASE);
        fmt.setVCharType(HanyuPinyinVCharType.WITH_V);

        String targetPy = pinyin(target, fmt);
        String dept = department == null ? "" : department.trim();

        List<Scored> scored = new ArrayList<>();
        for (AttPerson p : pool) {
            if (p == null || p.getName() == null || p.getName().isBlank()) continue;
            if (excludeAttNumber != null && !excludeAttNumber.isBlank()
                && excludeAttNumber.equals(p.getAttNumber())) continue;
            String pn = normalize(p.getName());
            if (pn.isEmpty()) continue;

            String reason;
            double score;
            if (pn.equals(target)) {
                reason = REASON_EXACT;
                score = 1.0;
            } else if (!targetPy.isEmpty() && targetPy.equals(pinyin(pn, fmt))) {
                reason = REASON_HOMOPHONE;
                score = 0.88;
            } else if (Math.min(pn.length(), target.length()) >= 2
                && (pn.contains(target) || target.contains(pn))) {
                reason = REASON_CONTAINS;
                score = 0.78;
            } else if (Math.min(pn.length(), target.length()) >= 3 && levenshtein(pn, target) == 1) {
                reason = REASON_NEAR;
                score = 0.74;
            } else {
                continue;
            }
            if (score < MIN_SCORE) continue;

            String pDept = p.getDepartment() == null ? "" : p.getDepartment().trim();
            boolean deptMatch = !dept.isEmpty() && dept.equals(pDept);
            boolean active = Integer.valueOf(1).equals(p.getStatus());
            scored.add(new Scored(p, score, reason, deptMatch, active));
        }

        scored.sort((a, b) -> {
            int c = Double.compare(b.score + (b.deptMatch ? 0.03 : 0), a.score + (a.deptMatch ? 0.03 : 0));
            if (c != 0) return c;
            c = Boolean.compare(b.active, a.active);
            if (c != 0) return c;
            return String.valueOf(a.person.getAttNumber()).compareTo(String.valueOf(b.person.getAttNumber()));
        });

        for (int i = 0; i < Math.min(MAX_CANDIDATES, scored.size()); i++) {
            Scored s = scored.get(i);
            NameCandidateDTO dto = new NameCandidateDTO();
            dto.setAttNumber(s.person.getAttNumber());
            dto.setPersonName(s.person.getName());
            dto.setDepartment(s.person.getDepartment());
            dto.setStatus(s.person.getStatus());
            dto.setScore(Math.round(s.score * 100) / 100.0);
            dto.setReason(s.reason);
            out.add(dto);
        }
        return out;
    }

    private static final class Scored {
        final AttPerson person;
        final double score;
        final String reason;
        final boolean deptMatch;
        final boolean active;

        Scored(AttPerson person, double score, String reason, boolean deptMatch, boolean active) {
            this.person = person;
            this.score = score;
            this.reason = reason;
            this.deptMatch = deptMatch;
            this.active = active;
        }
    }

    /**
     * 归一化姓名：全半角统一（NFKC）、小写、去掉空白与标点，只保留字母/数字/汉字。
     * 「张 三」「张·三」「张三」都归一为「张三」。
     */
    static String normalize(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(n.length());
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (Character.isLetterOrDigit(c)) sb.append(c);
        }
        return sb.toString();
    }

    /** 逐字转无声调拼音（汉字取首读音；非汉字保留原字符），用于同音判断 */
    static String pinyin(String normalized, HanyuPinyinOutputFormat fmt) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            String[] arr = null;
            try {
                arr = PinyinHelper.toHanyuPinyinStringArray(c, fmt);
            } catch (Exception ignored) {
                // 非汉字或生僻字异常：按原字符保留，不影响其他字比较
            }
            if (arr != null && arr.length > 0 && arr[0] != null) sb.append(arr[0]);
            else sb.append(c);
        }
        return sb.toString();
    }

    /** 编辑距离（Levenshtein），姓名很短，直接 DP */
    static int levenshtein(String a, String b) {
        int n = a.length(), m = b.length();
        if (n == 0) return m;
        if (m == 0) return n;
        int[] prev = new int[m + 1];
        int[] cur = new int[m + 1];
        for (int j = 0; j <= m; j++) prev[j] = j;
        for (int i = 1; i <= n; i++) {
            cur[0] = i;
            for (int j = 1; j <= m; j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] t = prev;
            prev = cur;
            cur = t;
        }
        return prev[m];
    }
}
