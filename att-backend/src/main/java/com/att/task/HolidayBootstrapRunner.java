package com.att.task;

import com.att.common.Result;
import com.att.service.HolidaySyncService;
import com.att.service.OpLogService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.time.LocalDate;

/**
 * 启动时检查当年 + 次年国家法定节假日是否已入库，缺失即从内置资源静默导入（P2-1）。
 * <p>
 * 为什么需要它：节假日直接决定「当天是否应出勤」（{@code AttStatusService: if (holiday) continue}）。
 * 原先节假日入库只有两条路径 —— 前端手动点「同步」、以及 11 月起每日 03:20 的 rollover（且只补
 * <b>下一年</b>）。结果内置的 {@code holiday-cn} JSON 从未在启动时进入数据库：全新部署/换机迁移/
 * 数据库重建后 att_holiday 为空，调休上班日（周末上班）被当休息日不考勤、法定节假日被当工作日
 * 全员算缺卡 —— 判定直接错误且用户无感知。
 * <p>
 * 设计要点：
 * <ul>
 *   <li>只用内置资源、不发网络请求（{@link HolidaySyncService#syncFromBuiltin}），启动毫秒级完成；</li>
 *   <li>幂等：该年已有任何记录就跳过（与 rollover 同口径），重复重启不会重复插入；</li>
 *   <li>某年无内置资源（如 2028 年国务院安排尚未收录）时只写 warn 日志不写审计，
 *       避免每次重启都刷一条噪音审计；当年的 rollover 与手动同步按钮仍是正规补数据路径。</li>
 * </ul>
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class HolidayBootstrapRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(HolidayBootstrapRunner.class);

    private final HolidaySyncService holidaySyncService;
    private final OpLogService opLogService;

    public HolidayBootstrapRunner(HolidaySyncService holidaySyncService, OpLogService opLogService) {
        this.holidaySyncService = holidaySyncService;
        this.opLogService = opLogService;
    }

    @Override
    public void run(ApplicationArguments args) {
        int current = LocalDate.now().getYear();
        for (int year : new int[]{current, current + 1}) {
            try {
                if (holidaySyncService.hasYear(year)) continue; // 已有数据，幂等跳过
                Result<HolidaySyncService.SyncResult> r = holidaySyncService.syncFromBuiltin(year);
                if (r == null) {
                    log.warn("{} 年节假日无内置资源且库中无数据，跳过启动导入（请在「节假日」页手动同步）", year);
                    continue;
                }
                if (r.getCode() == 200 && r.getData() != null && r.getData().inserted > 0) {
                    String detail = r.getData().summary();
                    log.info("{} 年节假日启动导入完成: {}", year, detail);
                    opLogService.logSystem("HOLIDAY_BOOTSTRAP", year + " 年节假日",
                        "启动检查发现该年节假日缺失，已从内置数据静默导入。" + detail);
                } else if (r.getCode() != 200) {
                    log.warn("{} 年节假日启动导入失败: {}", year, r.getMsg());
                }
            } catch (Exception e) {
                // 启动引导失败绝不能阻断应用启动，只留痕
                log.error("{} 年节假日启动导入异常: {}", year, e.getMessage(), e);
            }
        }
    }
}
