package com.att.task;

import com.att.service.OpLogService;
import com.att.util.BootRestore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 启动后检查本次是否由「一键恢复」启动：若 BootRestore 在 Spring 之前执行了数据库覆盖并留下
 * OK 结果文件，则写一条 RESTORE_FROM_BACKUP 审计并把结果标记为 OK_AUDITED，防止重复重启反复记审计。
 *
 * <p>审计必须等到 Spring 启动后才有 OpLogService，因此不能放在 main() 里；而数据库覆盖必须在
 * Spring 之前，两者分开是两段式恢复的设计取舍。
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class RestoreAuditRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(RestoreAuditRunner.class);

    private final OpLogService opLogService;
    private final String dbPath;

    public RestoreAuditRunner(OpLogService opLogService,
                              @Value("${spring.datasource.url:}") String datasourceUrl) {
        this.opLogService = opLogService;
        String p = BootRestore.dbPathFromUrl(datasourceUrl);
        this.dbPath = p != null ? p : System.getenv().getOrDefault("ATT_DB", "./att.db");
    }

    @Override
    public void run(ApplicationArguments args) {
        String result = BootRestore.readResult(dbPath);
        if (result == null || !result.startsWith("OK|")) return;
        String[] f = result.split("\\|", -1);
        String fileName = f.length > 1 ? f[1] : "";
        String operator = f.length > 2 ? f[2] : "";
        String time = f.length > 3 ? f[3] : "";
        opLogService.logSystem("RESTORE_FROM_BACKUP", "数据库恢复",
            "已从备份 " + fileName + " 恢复；发起人 " + (operator.isBlank() ? "-" : operator)
                + "；备份时间 " + (time.isBlank() ? "-" : time));
        BootRestore.markAudited(dbPath);
        log.info("已记录数据库恢复审计: {}", fileName);
    }
}
