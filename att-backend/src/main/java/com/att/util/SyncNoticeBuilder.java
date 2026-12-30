package com.att.util;

import com.att.service.AttConfigService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 考勤记录页「数据同步时间说明」文案生成（纯函数，便于单测）。
 *
 * <p>只依据当前生效的同步配置生成面向普通用户的说明，不返回接口地址、账号、密钥等敏感配置。
 * 生产环境通常使用外部考勤 FIXED 定时同步（如每日 10:05、14:05），打卡后到点同步前
 * 页面暂未显示记录属正常现象，需明确告知以免被误判为「未打卡」。
 */
public final class SyncNoticeBuilder {

    private SyncNoticeBuilder() {
    }

    /**
     * @param cfg {@link AttConfigService#snapshot()} 的配置快照
     * @return 含 text（完整说明）、lastSuccess（最近成功同步时间，可空串）、source（生效的数据来源）的只读视图
     */
    public static Map<String, Object> build(Map<String, String> cfg) {
        Map<String, String> c = cfg == null ? Map.of() : cfg;
        String lastSuccess = str(c.get(AttConfigService.KEY_ZK_LAST_SUCCESS));
        String tail = "。打卡后需等待同步完成才会显示，请勿在同步前将记录判为未打卡；同步时间后仍无记录请到「异常考勤」核实";
        if (lastSuccess.isEmpty()) {
            tail += "。";
        } else {
            tail = "；最近一次成功同步：" + lastSuccess + tail + "。";
        }

        String schedule;
        String source;
        if (truthy(c.get(AttConfigService.KEY_ZK_ENABLED))) {
            source = "EXTERNAL";
            schedule = describeSchedule(
                str(c.get(AttConfigService.KEY_ZK_MODE)),
                str(c.get(AttConfigService.KEY_ZK_TIMES)),
                parseInt(c.get(AttConfigService.KEY_ZK_INTERVAL_MIN), 10),
                "考勤数据");
        } else if (truthy(c.get(AttConfigService.KEY_PULL_ENABLED))
            && truthy(c.get(AttConfigService.KEY_PULL_AUTO_ENABLED))) {
            source = "DEVICE";
            schedule = describeSchedule(
                str(c.get(AttConfigService.KEY_PULL_MODE)),
                str(c.get(AttConfigService.KEY_PULL_TIMES)),
                parseInt(c.get(AttConfigService.KEY_PULL_INTERVAL), 15),
                "考勤设备数据");
        } else {
            source = "NONE";
            schedule = "当前未开启定时自动同步，打卡数据以设备实时推送或人工导入为准";
            tail = "。刚打卡暂未显示请先确认数据来源，勿直接判为未打卡。";
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", source);
        out.put("lastSuccess", lastSuccess);
        out.put("text", "数据同步说明：" + schedule + tail);
        return out;
    }

    private static String describeSchedule(String mode, String timesCsv, int intervalMin, String noun) {
        if (AttPullSchedule.MODE_FIXED.equalsIgnoreCase(mode)) {
            List<String> times = new ArrayList<>();
            for (java.time.LocalTime t : AttPullSchedule.parseTimes(timesCsv)) {
                times.add(String.format("%02d:%02d", t.getHour(), t.getMinute()));
            }
            if (!times.isEmpty()) {
                return "系统每日 " + String.join("、", times) + " 自动同步" + noun;
            }
        }
        int interval = Math.min(Math.max(intervalMin, 1), 1440);
        return "系统每 " + interval + " 分钟自动同步一次" + noun;
    }

    private static String str(String v) {
        return v == null ? "" : v.trim();
    }

    private static boolean truthy(String v) {
        return "1".equals(str(v)) || "true".equalsIgnoreCase(str(v));
    }

    private static int parseInt(String v, int fallback) {
        if (v == null || v.isBlank()) return fallback;
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
