package com.att;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@MapperScan("com.att.mapper")
@EnableScheduling
public class AttApplication {
    public static void main(String[] args) {
        // 两段式恢复第二段：必须在 Spring 初始化（DataSource 打开数据库）之前执行，
        // 此时没有任何连接持有 att.db，覆盖文件不会产生坏页。无标记时是快速 no-op。
        com.att.util.BootRestore.applyOnBoot(args);
        SpringApplication.run(AttApplication.class, args);
    }
}
