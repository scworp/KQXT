package com.att.controller;

import com.att.common.AllowAny;
import com.att.common.Result;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.management.ManagementFactory;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 健康检查（供容器 HEALTHCHECK / 反向代理 / 监控探活使用）。
 * <p>
 * 设计要点：
 * <ul>
 *   <li><b>两个探针分工</b>：{@code /api/health/live} 只证明进程能响应（不碰 DB，
 *       DB 短暂抖动时不应触发容器重启）；{@code /api/health/ready} 额外校验数据库可查询，
 *       用于判断"能否对外提供业务"。</li>
 *   <li><b>免鉴权</b>：探活方无登录态，标注 {@link AllowAny} 放行；
 *       同时启动期 {@code PermScanConfig} 要求 /api 接口必须显式声明，故不可省略注解。</li>
 *   <li><b>不回显敏感信息</b>：仅返回状态、时间、进程运行时长，不暴露数据库路径、密钥、账户等。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/health")
public class HealthController {

    private static final Logger log = LoggerFactory.getLogger(HealthController.class);

    private final JdbcTemplate jdbcTemplate;
    private final String version;
    private final String startedAt;

    public HealthController(JdbcTemplate jdbcTemplate,
                            @Value("${att.version:1.0.0}") String version) {
        this.jdbcTemplate = jdbcTemplate;
        this.version = version;
        this.startedAt = LocalDateTime.now().withNano(0).toString();
    }

    /** 存活探针：进程可响应即 200。不访问数据库，避免 DB 抖动引发误重启。 */
    @GetMapping("/live")
    @AllowAny
    public Result<Map<String, Object>> live() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", "UP");
        m.put("version", version);
        m.put("startedAt", startedAt);
        m.put("uptimeSeconds", ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
        return Result.ok(m);
    }

    /** 就绪探针：数据库可查询才返回就绪。DB 不可用时返回 HTTP 503，供容器/负载均衡正确摘除。 */
    @GetMapping("/ready")
    @AllowAny
    public ResponseEntity<Result<Map<String, Object>>> ready() {
        Map<String, Object> m = new LinkedHashMap<>();
        boolean dbOk;
        try {
            jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            dbOk = true;
        } catch (Exception e) {
            dbOk = false;
            log.warn("健康检查：数据库不可用 - {}", e.getMessage());
        }
        m.put("database", dbOk ? "UP" : "DOWN");
        if (!dbOk) {
            m.put("status", "DOWN");
            // 真实 HTTP 503：仅靠 body.code 探活方（curl -f / k8s）看不出异常
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(Result.fail(503, "数据库不可用"));
        }
        m.put("status", "UP");
        m.put("time", LocalDateTime.now().withNano(0).toString());
        return ResponseEntity.ok(Result.ok(m));
    }
}
