package com.att.config;

import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedTypes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * SQLite 专用 LocalDateTime 类型处理器。
 * <p>
 * 背景：SQLite 无原生日期类型，时间统一以 TEXT 存储，而范围查询、唯一索引、ORDER BY
 * 全部是<b>字符串比较</b>。原实现依赖 {@code LocalDateTime.toString()}，导致：
 * <ul>
 *   <li>秒为 0 时输出 {@code 2026-12-09T08:30}（19→16 位），与 {@code ...T08:30:00} 字符串不等，
 *       唯一索引 (att_number, punch_time) 被绕过，产生重复记录；</li>
 *   <li>与 SQL {@code datetime('now')} 产生的空格分隔格式混存，同表出现两种时间格式。</li>
 * </ul>
 * 本处理器统一为固定 19 位 {@code yyyy-MM-dd HH:mm:ss} 写入，读取时兼容历史遗留的
 * T 分隔 / 无秒 / 小数秒 / 纯日期等格式，避免存量数据读取失败。
 */
@MappedTypes(LocalDateTime.class)
public class SqliteLocalDateTimeTypeHandler extends BaseTypeHandler<LocalDateTime> {

    private static final Logger log = LoggerFactory.getLogger(SqliteLocalDateTimeTypeHandler.class);

    /** 统一写出格式：与 SQLite datetime() 输出一致，保证字符串比较与排序正确 */
    private static final DateTimeFormatter OUT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, LocalDateTime parameter,
                                    JdbcType jdbcType) throws SQLException {
        ps.setString(i, parameter.format(OUT));
    }

    @Override
    public LocalDateTime getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return parse(rs.getString(columnName), columnName);
    }

    @Override
    public LocalDateTime getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return parse(rs.getString(columnIndex), "col" + columnIndex);
    }

    @Override
    public LocalDateTime getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return parse(cs.getString(columnIndex), "col" + columnIndex);
    }

    /**
     * 宽松解析：兼容 2026-12-09T08:30:00 / 2026-12-09 08:30 / 2026-12-09T08:30:00.123 / 2026-12-09
     */
    static LocalDateTime parse(String raw, String where) {
        if (raw == null) return null;
        String v = raw.trim();
        if (v.isEmpty()) return null;
        v = v.replace('T', ' ');
        int dot = v.indexOf('.');
        if (dot > 0) v = v.substring(0, dot);
        if (v.length() == 10) {
            v = v + " 00:00:00";
        } else if (v.length() == 16) {
            v = v + ":00";
        }
        try {
            return LocalDateTime.parse(v, OUT);
        } catch (RuntimeException e) {
            // 兜底：极少数异常格式（如带时区的 ISO）尝试交给 JDK 解析，仍失败则返回 null 并留痕
            try {
                return LocalDateTime.parse(raw.trim());
            } catch (RuntimeException ignore) {
                log.warn("无法解析时间字段 [{}] 的值: {}", where, raw);
                return null;
            }
        }
    }
}
