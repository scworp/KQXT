package com.att.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * 定时任务线程池。
 * <p>
 * Spring 的 {@code @Scheduled} 默认使用<b>单线程</b>调度器，而本系统同时存在：
 * <ul>
 *   <li>每分钟 4370 设备拉取（单台最坏 5s 连接 + 30s 读取超时，多台串行可达数分钟）</li>
 *   <li>00:05 日终汇总、02:00 数据库备份、每 30 分钟设备离线检查</li>
 *   <li>09:05 / 13:35 白名单视同出勤生成</li>
 * </ul>
 * 单线程下只要有一台设备网络不通，日终汇总与白名单生成就会被推迟甚至跳过。
 * 这里显式配置多线程池，让各任务互不阻塞。
 */
@Configuration
public class TaskSchedulerConfig {

    private static final Logger log = LoggerFactory.getLogger(TaskSchedulerConfig.class);

    @Bean
    public ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        // 6 个线程：足够覆盖"拉取 + 汇总 + 备份 + 离线检查 + 白名单 + 余量"
        scheduler.setPoolSize(6);
        scheduler.setThreadNamePrefix("att-sched-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(30);
        // 任务异常不能静默吞掉，否则定时任务"看起来在跑但什么都没做"
        scheduler.setErrorHandler(t -> log.error("定时任务执行异常: {}", t.getMessage(), t));
        return scheduler;
    }
}
