package com.att.service;

import com.att.entity.AttDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 多品牌设备拉取调度分发器（2026-12-10 多品牌对接框架）。
 * <p>
 * 按 pullMode 把设备分发给对应适配器：4370=中控直连（ZK4370PullService）、HIK=海康 ISAPI（HikvisionIsapiService）、
 * DAHUA=大华 CGI（DahuaCgiService）。
 * 公共调度逻辑（到期判定、单台暂停、结果汇总）集中在此，新增品牌只需实现 DevicePullAdapter 并注入。
 * <p>
 * 原 ZK4370PullService.pullAllDue/pullAllNow 的职责上移至此，调用方（定时任务/设备页手动拉取）统一改调本类。
 */
@Service
public class DevicePullDispatcher {

    private static final Logger log = LoggerFactory.getLogger(DevicePullDispatcher.class);

    private final AttDeviceService deviceService;
    private final AttConfigService configService;
    private final ZK4370PullService zk4370;
    private final List<com.att.protocol.DevicePullAdapter> adapters;

    public DevicePullDispatcher(AttDeviceService deviceService, AttConfigService configService,
                                ZK4370PullService zk4370, HikvisionIsapiService hik, DahuaCgiService dahua) {
        this.deviceService = deviceService;
        this.configService = configService;
        this.zk4370 = zk4370;
        this.adapters = List.of(zk4370, hik, dahua);
    }

    private com.att.protocol.DevicePullAdapter of(String pullMode) {
        for (com.att.protocol.DevicePullAdapter a : adapters) {
            if (a.mode().equalsIgnoreCase(pullMode)) return a;
        }
        return null;
    }

    /** 所有参与拉取的设备（4370 + HIK，未来品牌自动纳入） */
    public List<AttDevice> listPullable() {
        List<AttDevice> all = new ArrayList<>();
        for (com.att.protocol.DevicePullAdapter a : adapters) {
            all.addAll(deviceService.listByPullMode(a.mode()));
        }
        return all;
    }

    /**
     * 批量拉取所有到期设备（定时任务用）：全局开关与同步时刻/时间窗由调用方先判定，
     * 这里只负责"设备本身到期没、是否被单台暂停、模式分发"。
     */
    public List<ZK4370PullService.DevicePullSummary> pullAllDue() {
        int defaultInterval = configService.getInt(AttConfigService.KEY_PULL_INTERVAL, ZK4370PullService.DEFAULT_INTERVAL_MIN);
        if (defaultInterval <= 0) defaultInterval = ZK4370PullService.DEFAULT_INTERVAL_MIN;
        LocalDateTime now = LocalDateTime.now();
        List<ZK4370PullService.DevicePullSummary> results = new ArrayList<>();
        for (AttDevice d : listPullable()) {
            if (d.getPullEnabled() != null && d.getPullEnabled() == 0) continue;
            int interval = d.getPullIntervalMin() != null ? d.getPullIntervalMin() : defaultInterval;
            LocalDateTime last = d.getLastPullTime();
            boolean due = last == null || last.plusMinutes(interval).isBefore(now);
            if (!due) continue;
            results.add(dispatch(d, false));
        }
        return results;
    }

    /** 管理员手动"立即拉取"：不看间隔/时刻/时间窗，只跳过被单台暂停的设备 */
    public List<ZK4370PullService.DevicePullSummary> pullAllNow() {
        List<ZK4370PullService.DevicePullSummary> results = new ArrayList<>();
        for (AttDevice d : listPullable()) {
            if (d.getPullEnabled() != null && d.getPullEnabled() == 0) {
                ZK4370PullService.DevicePullSummary s = new ZK4370PullService.DevicePullSummary();
                s.id = d.getId(); s.ip = d.getDeviceIp(); s.machineNo = d.getMachineNo();
                s.saved = 0; s.skipped = 0; s.online = false;
                s.message = "该设备已暂停自动抓取";
                s.paused = true;
                results.add(s);
                continue;
            }
            results.add(dispatch(d, false));
        }
        return results;
    }

    /** 单台手动拉取（设备页"立即拉取"按钮）：manual=true 忽略单台暂停开关 */
    public ZK4370PullService.DevicePullSummary pullOne(AttDevice d, boolean manual) {
        return dispatch(d, manual);
    }

    /** 连通性测试（设备页"测试连接"按钮）：只握手不入库；返回错误信息，null=成功 */
    public String testConnection(AttDevice d) {
        String mode = d.getPullMode() == null ? "push" : d.getPullMode();
        com.att.protocol.DevicePullAdapter adapter = of(mode);
        if (adapter == null) return "未知的接入方式: " + mode;
        return adapter.testConnection(d);
    }

    private ZK4370PullService.DevicePullSummary dispatch(AttDevice d, boolean manual) {
        ZK4370PullService.DevicePullSummary s = new ZK4370PullService.DevicePullSummary();
        s.id = d.getId(); s.ip = d.getDeviceIp(); s.machineNo = d.getMachineNo();
        String mode = d.getPullMode() == null ? "push" : d.getPullMode();
        com.att.protocol.DevicePullAdapter adapter = of(mode);
        if (adapter == null) {
            s.saved = 0; s.skipped = 0; s.online = false;
            s.message = "未知的接入方式: " + mode;
            return s;
        }
        ZK4370PullService.PullResult r = adapter.pull(d, manual);
        s.saved = r.saved; s.skipped = r.skipped; s.online = r.online; s.message = r.message;
        return s;
    }
}
