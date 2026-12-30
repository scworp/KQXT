package com.att.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

@Data
@TableName("att_device")
public class AttDevice {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String machineNo;     // 机器号（终端编号）
    private String sn;           // 中控设备序列号（Push协议识别）
    private String deviceIp;      // 设备IP
    private String model;         // 型号
    private Integer online;       // 1在线 0离线
    private LocalDateTime lastHeartbeat;
    private LocalDateTime createTime;

    /** 拉取模式：push=设备主动推送（ADMS） / 4370=服务器主动拉取；DB 层 DEFAULT 'push' */
    private String pullMode;
    /** 拉取间隔（分钟），4370 模式有效；空则使用全局默认 */
    private Integer pullIntervalMin;
    /** 最近一次拉取时间 */
    private LocalDateTime lastPullTime;
    /** 该设备是否参与自动抓取：1=抓取 0=暂停（DB 层 DEFAULT 1，存量设备默认继续抓） */
    private Integer pullEnabled;
    /** 拉取水位：设备侧已入库的最大打卡时间。4370 全量读取时用它过滤已同步记录，避免重复写库 */
    private LocalDateTime lastPullPunch;
    /**
     * 设备通信密码（commKey），对应设备菜单「通讯设置 → 安全 → 通讯密码」里的纯数字密码。
     * 纯数字按十进制解析，含 a-f 时按十六进制解析（兼容旧录入）；为空表示设备未设密码。
     * <b>只写不读</b>：响应序列化时一律裁剪，避免只读账号（VIEWER）拉一次设备列表就拿到全部设备密码明文。
     */
    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
    private String commKey;

    /** 非持久化字段：是否已设置通信密码，供前端展示"已设置/未设置"而不暴露明文 */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private Boolean commKeySet;

    /** 1=由设备首次推送自动注册（未经管理员审核），0=管理员手工录入 */
    private Integer autoRegistered;

    // ===== HTTP 拉取型设备（如海康 ISAPI）配置；push/4370 模式不使用 =====

    /** 设备 HTTP 服务端口（海康 ISAPI 默认 80） */
    private Integer httpPort;
    /** 设备 Web 账号（ISAPI 认证用户名，常见 admin） */
    private String httpUser;
    /** 设备 Web 密码（Digest 认证）。只写不读：响应序列化时裁剪，避免泄露 */
    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
    private String httpPass;
    /** 事件/记录查询路径（默认海康门禁考勤一体机 /ISAPI/AccessControl/AcsEvent，可按型号改 /ISAPI/Attendance/records） */
    private String httpPath;

    /** 非持久化字段：是否已设置设备 Web 密码，供前端展示而不暴露明文 */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private Boolean httpPassSet;
}
