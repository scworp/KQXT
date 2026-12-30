package com.att.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.autoconfigure.ConfigurationCustomizer;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.LocalDateTime;

@Configuration
public class MyBatisPlusConfig {

    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new PaginationInnerInterceptor(DbType.SQLITE));
        return interceptor;
    }

    /**
     * 统一 LocalDateTime 与 SQLite TEXT 的转换格式（固定 yyyy-MM-dd HH:mm:ss）。
     * 必须覆盖默认 LocalDateTimeTypeHandler：默认实现用 toString() 输出 ISO(T 分隔)，
     * 在秒为 0 时会省略秒，导致字符串比较与唯一索引失效。
     */
    @Bean
    public ConfigurationCustomizer sqliteLocalDateTimeCustomizer() {
        return configuration -> configuration.getTypeHandlerRegistry()
            .register(LocalDateTime.class, new SqliteLocalDateTimeTypeHandler());
    }
}
