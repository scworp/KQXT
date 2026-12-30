package com.att.protocol;

/**
 * 考勤设备拉取适配器（2026-12-10 多品牌对接框架）。
 * <p>
 * 现有三种接入通道，换设备时按通道配置即可、无需改代码：
 * <ul>
 *   <li><b>push</b>（设备主动推送）：中控/熵基 ADMS 走 /iclock，其他品牌走通用 Webhook —— 不经本接口；</li>
 *   <li><b>4370</b>（服务器主动 TCP 拉取）：中控/熵基直连，由 ZK4370PullService 实现；</li>
 *   <li><b>HIK</b>（服务器主动 HTTP 拉取）：海康威视 ISAPI，由 HikvisionIsapiService 实现。</li>
 * </ul>
 * 新增品牌时实现本接口并在 {@link com.att.service.DevicePullDispatcher} 注册即可。
 */
public interface DevicePullAdapter {

    /** 本适配器支持的 pullMode 值（如 4370 / HIK） */
    String mode();

    /** 对单台设备执行一次拉取（连接→拉取→入库→更新设备状态），语义与 ZK4370PullService.pull 一致 */
    com.att.service.ZK4370PullService.PullResult pull(com.att.entity.AttDevice device, boolean manual);

    /** 测试设备连通性（设备页"测试连接"按钮），返回错误信息；null=成功 */
    String testConnection(com.att.entity.AttDevice device);
}
