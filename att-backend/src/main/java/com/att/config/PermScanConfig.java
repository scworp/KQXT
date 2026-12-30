package com.att.config;

import com.att.common.AllowAny;
import com.att.common.RequirePerm;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 启动期权限标注扫描（门禁）：
 * 每个 /api/** 接口必须带 @RequirePerm 或 @AllowAny，否则直接启动失败。
 * 目的：新增接口忘记标注时不会静默变成"放行"，而是在部署阶段暴露。
 */
@Configuration
public class PermScanConfig {

    private static final Logger log = LoggerFactory.getLogger(PermScanConfig.class);

    @Bean
    @Order(Ordered.LOWEST_PRECEDENCE)
    public ApplicationRunner permScanRunner(RequestMappingHandlerMapping mapping) {
        return args -> {
            List<String> missing = new ArrayList<>();
            for (Map.Entry<RequestMappingInfo, HandlerMethod> e : mapping.getHandlerMethods().entrySet()) {
                HandlerMethod hm = e.getValue();
                String path = e.getKey().getPatternValues().stream()
                    .filter(p -> p.startsWith("/api/")).findFirst().orElse(null);
                if (path == null) continue;
                // 设备回调由拦截器内密钥校验，显式豁免
                if (path.equals("/api/record/webhook")) continue;
                boolean any = hm.getMethodAnnotation(AllowAny.class) != null
                    || hm.getBeanType().getAnnotation(AllowAny.class) != null;
                boolean perm = hm.getMethodAnnotation(RequirePerm.class) != null
                    || hm.getBeanType().getAnnotation(RequirePerm.class) != null;
                if (!any && !perm) {
                    missing.add(hm.getBeanType().getSimpleName() + "#" + hm.getMethod().getName() + " -> " + path);
                }
            }
            if (!missing.isEmpty()) {
                log.error("以下 /api 接口未声明权限注解（@RequirePerm/@AllowAny），已终止启动：\n{}",
                    String.join("\n", missing));
                throw new IllegalStateException("接口权限标注缺失 " + missing.size() + " 处，拒绝启动");
            }
            log.info("接口权限标注扫描通过");
        };
    }
}
