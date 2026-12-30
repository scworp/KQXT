package com.att.service;

import com.att.entity.AttRule;
import com.att.entity.AttRulePeriod;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * 白名单随机打卡时间范围（可定义设置，且必须规范在打卡规则的时间范围内）。
 *
 * <p>2026-12-22 用户需求：原来四个时段的随机窗写死在代码里
 * （上午上班 08:20~09:00、下午上班 13:00~13:30、下班 17:00~18:00），
 * 现改为可在白名单页面自定义，并以「当前生效打卡规则」的各时段签到/签退窗作为硬边界：
 * <ul>
 *   <li>设置时：每个随机窗必须完整落在对应规则窗内（start ≥ 规则起、end ≤ 规则止、start &lt; end），
 *       越界直接 400 拒绝，不允许保存；规则未配置签退窗的时段不可设置；</li>
 *   <li>生成时：即使规则后来被改小，随机窗仍会与规则窗求交，绝不生成规则窗之外的白名单卡；</li>
 *   <li>存储：{@code att_config.whitelist.random.windows}，JSON 对象，键为 MORNING_IN / MORNING_OUT /
 *       AFTERNOON_IN / AFTERNOON_OUT，值为 "HH:mm-HH:mm"；缺项或空串表示恢复该时段默认窗。</li>
 * </ul>
 */
@Service
public class WhitelistWindowService {

    private static final Logger log = LoggerFactory.getLogger(WhitelistWindowService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 配置键：白名单随机打卡时间范围 */
    public static final String KEY_RANDOM_WINDOWS = "whitelist.random.windows";

    public static final String MORNING_IN = "MORNING_IN";
    public static final String MORNING_OUT = "MORNING_OUT";
    public static final String AFTERNOON_IN = "AFTERNOON_IN";
    public static final String AFTERNOON_OUT = "AFTERNOON_OUT";
    public static final List<String> SLOTS = List.of(MORNING_IN, MORNING_OUT, AFTERNOON_IN, AFTERNOON_OUT);

    /** 与历史偏好窗一致的默认值（规则作息改变且未自定义时，仍按规则窗推导，不会越界） */
    public static final Map<String, long[]> DEFAULTS = Map.of(
        MORNING_IN, new long[]{8 * 3600 + 20 * 60, 9 * 3600},
        MORNING_OUT, new long[]{17 * 3600, 18 * 3600},
        AFTERNOON_IN, new long[]{13 * 3600, 13 * 3600 + 30 * 60},
        AFTERNOON_OUT, new long[]{17 * 3600, 18 * 3600}
    );

    private final AttConfigService configService;
    private final AttRuleEngine ruleEngine;

    public WhitelistWindowService(AttConfigService configService, AttRuleEngine ruleEngine) {
        this.configService = configService;
        this.ruleEngine = ruleEngine;
    }

    /** 时段中文名（用于错误提示与页面展示） */
    public static String label(String slot) {
        return switch (slot) {
            case MORNING_IN -> "上午上班";
            case MORNING_OUT -> "上午下班";
            case AFTERNOON_IN -> "下午上班";
            case AFTERNOON_OUT -> "下午下班";
            default -> slot;
        };
    }

    /**
     * 当前生效全局规则下的允许范围（规则窗）与已配置/生效的随机窗。
     * 返回结构：{ruleName, ruleId, slots: [{slot, label, allowedStart, allowedEnd, configurable, configured,
     * start, end, customized, outOfRange}]}
     */
    public Map<String, Object> settingsView() {
        List<AttRulePeriod> periods = activeGlobalPeriods();
        AttRule rule = activeGlobalRule();
        Map<String, long[]> allowed = allowedWindows(periods);
        Map<String, long[]> configured = readConfigured();

        List<Map<String, Object>> slots = new ArrayList<>();
        for (String slot : SLOTS) {
            long[] al = allowed.get(slot);
            long[] cf = configured.get(slot);
            long[] def = DEFAULTS.get(slot);
            boolean customizable = al != null && al[1] > al[0];
            long[] eff = cf != null ? cf : def;
            boolean outOfRange = customizable && (eff[0] < al[0] || eff[1] > al[1]);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("slot", slot);
            m.put("label", label(slot));
            m.put("allowedStart", al == null ? null : fmt(al[0]));
            m.put("allowedEnd", al == null ? null : fmt(al[1]));
            m.put("configurable", customizable);
            m.put("configured", cf != null);
            m.put("start", eff == null ? null : fmt(eff[0]));
            m.put("end", eff == null ? null : fmt(eff[1]));
            m.put("defaultStart", fmt(def[0]));
            m.put("defaultEnd", fmt(def[1]));
            m.put("outOfRange", outOfRange);
            slots.add(m);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ruleId", rule == null ? null : rule.getId());
        result.put("ruleName", rule == null ? "未找到生效规则" : rule.getRuleName());
        result.put("slots", slots);
        return result;
    }

    /**
     * 保存自定义随机窗：只更新请求中出现的时段，空串/null 表示恢复默认。
     * 所有时段先全部校验通过再一次性落库，避免半更新。
     *
     * @throws IllegalArgumentException 校验失败时抛出，消息可直接展示给前端
     */
    public Map<String, Object> save(Map<String, Object> body) {
        if (body == null) throw new IllegalArgumentException("请求体不能为空");
        Map<String, long[]> allowed = allowedWindows(activeGlobalPeriods());
        Map<String, String> current = readRaw();

        for (String slot : SLOTS) {
            if (!body.containsKey(slot)) continue;
            Object raw = body.get(slot);
            String val = raw == null ? "" : String.valueOf(raw).trim();
            if (val.isEmpty()) {
                current.remove(slot); // 恢复默认
                continue;
            }
            long[] win = parseRange(val, slot);
            long[] al = allowed.get(slot);
            if (al == null || al[1] <= al[0]) {
                throw new IllegalArgumentException(
                    label(slot) + "：当前打卡规则未配置" + (slot.endsWith("_OUT") ? "签退窗" : "签到窗")
                        + "，不能设置随机范围");
            }
            if (win[0] < al[0] || win[1] > al[1]) {
                throw new IllegalArgumentException(
                    label(slot) + "随机范围须在打卡规则 " + fmt(al[0]) + " ~ " + fmt(al[1]) + " 内，当前填写 "
                        + fmt(win[0]) + " ~ " + fmt(win[1]) + " 超出范围");
            }
            current.put(slot, fmt(win[0]) + "-" + fmt(win[1]));
        }
        try {
            configService.put(KEY_RANDOM_WINDOWS, current.isEmpty() ? "" : MAPPER.writeValueAsString(current));
        } catch (Exception e) {
            throw new IllegalStateException("保存随机时间范围失败：" + e.getMessage(), e);
        }
        return settingsView();
    }

    /** 供 AttWhitelistService.resolveTargets 使用的已配置窗口（未配置为 null，走默认窗） */
    public Map<String, long[]> windows() {
        return readConfigured();
    }

    /** 解析单条 "HH:mm-HH:mm"（也兼容 HH:mm:ss），要求 start < end 且不跨天 */
    static long[] parseRange(String val, String slot) {
        String[] parts = val.split("-", -1);
        if (parts.length != 2) {
            throw new IllegalArgumentException(label(slot) + "格式应为 HH:mm-HH:mm，如 08:20-09:00");
        }
        LocalTime s, e;
        try {
            s = LocalTime.parse(parts[0].trim());
            e = LocalTime.parse(parts[1].trim());
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException(label(slot) + "时间格式不正确，应为 HH:mm-HH:mm");
        }
        long a = s.toSecondOfDay(), b = e.toSecondOfDay();
        if (a >= b) {
            throw new IllegalArgumentException(label(slot) + "开始时间必须早于结束时间（不支持跨天）");
        }
        return new long[]{a, b};
    }

    private AttRule activeGlobalRule() {
        return ruleEngine.pick(ruleEngine.listActive(), null, null, LocalDate.now());
    }

    private List<AttRulePeriod> activeGlobalPeriods() {
        AttRule rule = activeGlobalRule();
        return rule == null ? Collections.emptyList() : ruleEngine.getRulePeriods(rule.getId());
    }

    /** 由规则时段推导四个 slot 的允许范围（规则窗）；无签退窗的 slot 为 null */
    static Map<String, long[]> allowedWindows(List<AttRulePeriod> periods) {
        Map<String, long[]> m = new HashMap<>();
        for (AttRulePeriod p : periods) {
            if (p.getNoJudge() != null && p.getNoJudge() == 1) continue;
            String inSlot = (p.getPeriodNo() != null && p.getPeriodNo() == 1) ? MORNING_IN : AFTERNOON_IN;
            String outSlot = (p.getPeriodNo() != null && p.getPeriodNo() == 1) ? MORNING_OUT : AFTERNOON_OUT;
            if (p.getInStart() != null && p.getInEnd() != null
                && p.getInEnd().toSecondOfDay() > p.getInStart().toSecondOfDay()) {
                m.put(inSlot, new long[]{p.getInStart().toSecondOfDay(), p.getInEnd().toSecondOfDay()});
            }
            if (p.getOutStart() != null && p.getOutEnd() != null
                && p.getOutEnd().toSecondOfDay() > p.getOutStart().toSecondOfDay()) {
                m.put(outSlot, new long[]{p.getOutStart().toSecondOfDay(), p.getOutEnd().toSecondOfDay()});
            }
        }
        return m;
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> readRaw() {
        Map<String, String> m = new LinkedHashMap<>();
        String raw = configService.get(KEY_RANDOM_WINDOWS, "");
        if (raw == null || raw.isBlank()) return m;
        try {
            Map<String, Object> parsed = MAPPER.readValue(raw, Map.class);
            for (String slot : SLOTS) {
                Object v = parsed.get(slot);
                if (v != null && !String.valueOf(v).isBlank()) m.put(slot, String.valueOf(v).trim());
            }
        } catch (Exception e) {
            log.warn("白名单随机时间范围配置不是合法 JSON，按默认窗处理: {}", e.getMessage());
        }
        return m;
    }

    private Map<String, long[]> readConfigured() {
        Map<String, long[]> m = new HashMap<>();
        for (Map.Entry<String, String> e : readRaw().entrySet()) {
            try {
                m.put(e.getKey(), parseRange(e.getValue(), e.getKey()));
            } catch (IllegalArgumentException ex) {
                log.warn("忽略非法白名单随机时间范围配置 {}={}: {}", e.getKey(), e.getValue(), ex.getMessage());
            }
        }
        return m;
    }

    static String fmt(long sec) {
        return String.format("%02d:%02d", sec / 3600, (sec % 3600) / 60);
    }
}
