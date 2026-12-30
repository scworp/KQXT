package com.att.config;

import com.att.util.ZkSyncValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

/**
 * 外部考勤同步目标地址安全策略：默认拒绝环回/链路本地/未指定/组播地址（防管理员级 SSRF），
 * 仅本机联调或自动化回归需要访问 127.0.0.1 模拟服务时，显式设置 ATT_ZK_ALLOW_LOOPBACK=true。
 */
@Configuration
public class ZkSyncSecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(ZkSyncSecurityConfig.class);

    public ZkSyncSecurityConfig(@Value("${att.zk.allow-loopback:false}") boolean allowLoopback) {
        ZkSyncValidator.setAllowLoopback(allowLoopback);
        if (allowLoopback) {
            log.warn("外部考勤同步已允许环回地址（仅限本机联调/回归测试，生产请关闭 att.zk.allow-loopback）");
        } else {
            log.info("外部考勤同步目标地址策略：拒绝环回/链路本地/未指定/组播地址");
        }
    }
}
