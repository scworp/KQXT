package com.att.service;

import com.att.dto.WebhookDTO;
import com.att.entity.AttDevice;
import com.att.entity.AttPerson;
import com.att.util.PullLimits;
import com.att.protocol.ZK4370Protocol.AttLogRecord;
import com.att.protocol.ZK4370Client;
import com.att.protocol.ZK4370Client.Options;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 中控考勤机 4370 主动拉取服务（替代 ADMS Push，适用于老固件无云考勤菜单的设备）。
 * 每台设备独立连接、拉取、入库、更新状态；任何一台失败不影响其他设备。
 */
@Service
public class ZK4370PullService implements com.att.protocol.DevicePullAdapter {

    private static final Logger log = LoggerFactory.getLogger(ZK4370PullService.class);

    /** 默认拉取间隔（分钟），设备 pullIntervalMin 为空时使用 */
    public static final int DEFAULT_INTERVAL_MIN = 15;

    @Override
    public String mode() { return "4370"; }

    /** 轻量连通性测试：只握手取版本，不拉取不入库；返回错误信息，null=成功 */
    @Override
    public String testConnection(com.att.entity.AttDevice device) {
        if (device.getDeviceIp() == null || device.getDeviceIp().isBlank()) return "设备未配置 IP";
        Options o = new Options();
        o.host = device.getDeviceIp();
        o.port = 4370;
        o.commKey = com.att.protocol.ZK4370Client.parseCommKey(device.getCommKey());
        ZK4370Client client = newClient(o);
        try {
            client.connect();
            client.getVersion();
            return null;
        } catch (Exception e) {
            return "连接失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } finally {
            try { client.disconnect(); } catch (Exception ignore) {}
            client.close();
        }
    }

    private final AttDeviceService deviceService;
    private final AttRecordService recordService;
    private final AttPersonService personService;
    private final AttConfigService configService;

    public ZK4370PullService(AttDeviceService deviceService,
                             AttRecordService recordService,
                             AttPersonService personService,
                             AttConfigService configService) {
        this.deviceService = deviceService;
        this.recordService = recordService;
        this.personService = personService;
        this.configService = configService;
    }

    /** 单测可覆盖：注入假客户端验证整次拉取的 online 语义（D-5） */
    protected ZK4370Client newClient(Options o) {
        return new ZK4370Client(o);
    }

    /**
     * 对单台设备执行一次完整拉取：连接→握手→拉全量 AttLog→解析→入库→更新设备状态。
     */
    public PullResult pull(AttDevice device) {
        return pull(device, false);
    }

    /**
     * @param manual true=管理员手动点击"拉取"，忽略设备级暂停开关（用户明确指定了这台设备）；
     *               定时任务传 false，被暂停的设备直接跳过，不去连设备
     */
    public PullResult pull(AttDevice device, boolean manual) {
        PullResult r = new PullResult();
        // 增量水位：上次已同步到的最大打卡时间
        LocalDateTime watermark = device.getLastPullPunch();
        LocalDateTime maxPunch = watermark;
        int skippedByWatermark = 0;
        if (!"4370".equalsIgnoreCase(device.getPullMode())) {
            r.message = "非 4370 拉取模式，跳过";
            return r;
        }
        if (!manual && device.getPullEnabled() != null && device.getPullEnabled() == 0) {
            r.message = "该设备已暂停自动抓取";
            return r;
        }
        String ip = device.getDeviceIp();
        if (ip == null || ip.isBlank()) {
            r.message = "设备未配置 IP";
            markOffline(device);
            return r;
        }
        Options o = new Options();
        o.host = ip;
        o.port = 4370;
        o.commKey = com.att.protocol.ZK4370Client.parseCommKey(device.getCommKey());
        // D-9：每个阶段最多 10s，配合下面的总时限检查，整次拉取不会无限占用调度线程
        o.maxReadMs = 10_000;
        long deadline = PullLimits.deadlineFrom(System.currentTimeMillis());
        ZK4370Client client = newClient(o);
        try {
            client.connect();
            String ver = client.getVersion();
            int[] sizes = client.getFreeSizes();
            log.info("4370 设备 {} 握手成功 传输={} 版本={} 记录={} 用户={}",
                ip, client.getTransportName(), ver, sizes[1], sizes[0]);
            if (PullLimits.expired(deadline)) throw new java.io.IOException("拉取超过 60s 总时限");
            List<AttLogRecord> logs = client.getAttLogs();
            for (AttLogRecord rec : logs) {
                String attNumber = rec.userId;
                if (attNumber == null || attNumber.isBlank()) { r.skipped++; continue; }
                AttPerson person = personService.getByAttNumber(attNumber);
                WebhookDTO dto = new WebhookDTO();
                dto.setAttNumber(attNumber);
                dto.setName(person != null ? person.getName() : attNumber);
                dto.setDepartment(person != null ? person.getDepartment() : "");
                dto.setPunchTime(rec.punchTime);
                dto.setRecordStatus(String.valueOf(rec.status));
                dto.setCompareMethod(String.valueOf(rec.verifyMode));
                dto.setMachineNo(device.getMachineNo());
                dto.setSerialNo(ip + "-" + rec.punchTime + "-" + rec.uid);
                LocalDateTime pt = rec.punchTime;
                if (pt == null || pt.getYear() <= 2000 || pt.isAfter(LocalDateTime.now().plusMinutes(5))) {
                    r.skipped++;
                    continue;
                }
                // 水位过滤：设备侧只能整批读取（4370 协议不支持按时间范围查询），
                // 但已同步过的记录无需再走"查重 + 插入"两轮 SQL。
                // 注意：若管理员手工删除了历史记录，水位内的数据不会自动补回（删除视为最终意图）。
                if (watermark != null && !pt.isAfter(watermark)) {
                    skippedByWatermark++;
                    r.skipped++;
                    continue;
                }
                boolean saved;
                try { saved = recordService.receiveWebhook(dto, false); } catch (Exception ex) {
                    log.warn("4370 入库异常 attNumber={}: {}", attNumber, ex.getMessage());
                    r.skipped++;
                    continue;
                }
                if (saved) {
                    r.saved++;
                    if (maxPunch == null || pt.isAfter(maxPunch)) maxPunch = pt;
                } else {
                    r.skipped++;
                }
            }
            // D-5：只有"整次拉取成功"才算在线；此前握手成功就把 online=true，
            // 后续读流水失败（如 CMD_ATTLOG_RRQ ack=2001）仍被标在线并刷新心跳，掩盖故障。
            r.online = true;
            r.message = String.format("OK saved=%d skipped=%d(水位内%d) total=%d 传输=%s",
                r.saved, r.skipped, skippedByWatermark, logs.size(), client.getTransportName());
            // 整轮拉取成功后统一触发白名单生成，与真实打卡同批出现（不逐条抢跑）
            if (r.saved > 0) recordService.notifySyncBatchFinished();
        } catch (Exception e) {
            String detail = e.getMessage();
            if (detail == null) detail = e.getClass().getSimpleName();
            r.message = "连接/拉取失败: " + detail;
            markOffline(device);
            // 设备离线是常态（未接网线/断电），连接类异常只记一行摘要，避免每轮拉取刷完整堆栈淹没有用日志；
            // 协议解析类异常才打印堆栈，便于定位固件差异。
            // 注意 recvResponse 会把 SocketTimeout 包装成普通 IOException，故同时按消息关键字判定。
            String emsg = e.getMessage() == null ? "" : e.getMessage();
            boolean unreachable = e instanceof java.net.ConnectException
                || e instanceof java.net.NoRouteToHostException
                || emsg.contains("Connection refused")
                || emsg.contains("响应超时")
                || emsg.contains("timed out");
            if (unreachable) {
                log.warn("4370 拉取设备 {} 不可达: {}", ip, emsg);
            } else {
                log.warn("4370 拉取设备 {} 失败: {}", ip, emsg, e);
            }
        } finally {
            try { client.disconnect(); } catch (Exception ignore) {}
            client.close();
        }
        // 更新设备状态与拉取水位（拉取失败时不推进水位，否则下次会误跳过未同步的数据）
        try {
            AttDevice upd = new AttDevice();
            upd.setId(device.getId());
            upd.setLastPullTime(LocalDateTime.now());
            // 只有真正握手成功才更新心跳；失败时保留上次成功时间，避免"最后通信时间"看着像刚连上
            if (r.online) upd.setLastHeartbeat(LocalDateTime.now());
            upd.setOnline(r.online ? 1 : 0);
            if (r.online && maxPunch != null && (watermark == null || maxPunch.isAfter(watermark))) {
                upd.setLastPullPunch(maxPunch);
            }
            deviceService.update(upd);
        } catch (Exception e) {
            log.warn("更新设备状态失败: {}", e.getMessage());
        }
        return r;
    }

    /**
     * 批量拉取所有 pullMode=4370、未暂停且到了拉取间隔的设备。
     * <p>只服务于定时任务：全局开关与同步时刻/时间窗由调用方（AttScheduleTask）先判定，
     * 这里只负责"该设备本身到期没、是否被单台暂停"。
     */
    public List<DevicePullSummary> pullAllDue() {
        List<AttDevice> all = deviceService.listPullMode4370();
        int defaultInterval = configService.getInt(AttConfigService.KEY_PULL_INTERVAL, DEFAULT_INTERVAL_MIN);
        if (defaultInterval <= 0) defaultInterval = DEFAULT_INTERVAL_MIN;
        LocalDateTime now = LocalDateTime.now();
        List<DevicePullSummary> results = new ArrayList<>();
        for (AttDevice d : all) {
            if (d.getPullEnabled() != null && d.getPullEnabled() == 0) continue;
            int interval = d.getPullIntervalMin() != null ? d.getPullIntervalMin() : defaultInterval;
            LocalDateTime last = d.getLastPullTime();
            boolean due = last == null || last.plusMinutes(interval).isBefore(now);
            if (!due) continue;
            PullResult r = pull(d, false);
            DevicePullSummary s = new DevicePullSummary();
            s.id = d.getId(); s.ip = d.getDeviceIp(); s.machineNo = d.getMachineNo();
            s.saved = r.saved; s.skipped = r.skipped; s.online = r.online; s.message = r.message;
            results.add(s);
        }
        return results;
    }

    /**
     * 管理员手动"立即拉取"：不看间隔、不看同步时刻、不看时间窗，只跳过被单台暂停的设备。
     * 全局总开关由 Controller 校验（关着就完全不碰设备）。
     */
    public List<DevicePullSummary> pullAllNow() {
        List<AttDevice> all = deviceService.listPullMode4370();
        List<DevicePullSummary> results = new ArrayList<>();
        for (AttDevice d : all) {
            if (d.getPullEnabled() != null && d.getPullEnabled() == 0) {
                DevicePullSummary s = new DevicePullSummary();
                s.id = d.getId(); s.ip = d.getDeviceIp(); s.machineNo = d.getMachineNo();
                s.saved = 0; s.skipped = 0; s.online = false;
                s.message = "该设备已暂停自动抓取";
                s.paused = true;
                results.add(s);
                continue;
            }
            PullResult r = pull(d, false);
            DevicePullSummary s = new DevicePullSummary();
            s.id = d.getId(); s.ip = d.getDeviceIp(); s.machineNo = d.getMachineNo();
            s.saved = r.saved; s.skipped = r.skipped; s.online = r.online; s.message = r.message;
            results.add(s);
        }
        return results;
    }

    private void markOffline(AttDevice device) {
        try {
            AttDevice upd = new AttDevice();
            upd.setId(device.getId());
            upd.setOnline(0);
            deviceService.update(upd);
        } catch (Exception ignore) {}
    }

    // ====== 结果对象 ======

    public static class PullResult {
        public int saved;
        public int skipped;
        public boolean online;
        public String message = "";
    }

    public static class DevicePullSummary {
        public Long id;
        public String ip;
        public String machineNo;
        public int saved;
        public int skipped;
        public boolean online;
        /** true=该设备被单台暂停，本次未连接 */
        public boolean paused;
        public String message;
    }
}
