package com.att.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 两段式数据库恢复：网页点「一键恢复」时写标记并让应用退出；容器自动重启时，
 * 在 Spring 初始化之前（数据库尚未被打开）用备份覆盖 att.db。
 *
 * <p>为什么必须两段式：SQLite 库被运行中的 JVM 持有连接时直接覆盖，会留下与新库不匹配的
 * -wal/-shm，导致坏页与服务起不来（历史事故）。在 main() 最开头、任何 DataSource 创建之前
 * 覆盖，是唯一没有连接冲突的时机。
 *
 * <p>标记文件：数据库同目录下的 {@code att-restore.pending}（JSON）。
 * 结果文件：同目录 {@code att-restore.result}，供启动后写审计与前端提示，需人工清除。
 */
public final class BootRestore {

    public static final String PENDING = "att-restore.pending";
    public static final String RESULT = "att-restore.result";
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private BootRestore() {}

    /** 从启动参数解析数据库路径：--spring.datasource.url=jdbc:sqlite:/data/att.db?... → /data/att.db */
    static String dbPathFromArgs(String[] args) {
        if (args != null) {
            for (String a : args) {
                String prefix = "--spring.datasource.url=";
                if (a != null && a.startsWith(prefix)) {
                    String p = dbPathFromUrl(a.substring(prefix.length()));
                    if (p != null) return p;
                }
            }
        }
        String env = System.getenv("ATT_DB");
        if (env != null && !env.isBlank()) return env;
        return "./att.db";
    }

    /** 从 jdbc:sqlite:URL 提取文件路径（去掉 ?参数）。非 sqlite URL 返回 null。 */
    public static String dbPathFromUrl(String url) {
        if (url == null) return null;
        int i = url.indexOf("jdbc:sqlite:");
        if (i < 0) return null;
        String p = url.substring(i + "jdbc:sqlite:".length());
        int q = p.indexOf('?');
        if (q >= 0) p = p.substring(0, q);
        return p.isBlank() ? null : p;
    }

    /** 待恢复标记内容（纯文本，用 | 分隔，避免引入 JSON 依赖到启动早期） */
    public static String buildMarker(String dbPath, String backupPath, String operator, String fileName) {
        return String.join("|", ts(), safe(dbPath), safe(backupPath), safe(operator), safe(fileName));
    }

    private static String ts() { return LocalDateTime.now().format(TS); }
    private static String safe(String s) { return s == null ? "" : s.replace("|", "/").replace("\n", " ").replace("\r", " "); }

    /** 写标记：由后端在校验通过后、退出前调用。返回标记文件绝对路径。 */
    public static Path request(String dbPath, Path backupFile, String operator) throws IOException {
        if (backupFile == null || !Files.isRegularFile(backupFile) || Files.size(backupFile) <= 0) {
            throw new IllegalArgumentException("备份文件不存在或为空，拒绝写恢复标记");
        }
        Path dir = Paths.get(dbPath).toAbsolutePath().getParent();
        if (dir == null) throw new IllegalStateException("无法确定数据库目录: " + dbPath);
        Files.createDirectories(dir);
        Path marker = dir.resolve(PENDING);
        String content = buildMarker(dbPath, backupFile.toAbsolutePath().toString(), operator, backupFile.getFileName().toString());
        Files.write(marker, content.getBytes(StandardCharsets.UTF_8));
        return marker;
    }

    /** 读待恢复标记；无标记返回 null。 */
    public static String readPending(String dbPath) {
        Path dir = Paths.get(dbPath).toAbsolutePath().getParent();
        if (dir == null) return null;
        Path marker = dir.resolve(PENDING);
        if (!Files.isRegularFile(marker)) return null;
        try {
            String v = new String(Files.readAllBytes(marker), StandardCharsets.UTF_8).trim();
            return v.isEmpty() ? null : v;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 启动前应用恢复：读标记 → 校验备份 → 停服状态下覆盖 db → 写结果 → 删标记。
     * 必须在 SpringApplication.run 之前调用。返回 null=本次未触发恢复；否则返回结果文件内容。
     */
    public static String applyOnBoot(String[] args) {
        String dbPath = dbPathFromArgs(args);
        String marker = readPending(dbPath);
        if (marker == null) return null;
        String[] p = marker.split("\\|", -1);
        if (p.length < 5) {
            clearPending(dbPath);
            return null;
        }
        String backupPath = p[2];
        String operator = p[3];
        String fileName = p[4];
        Path db = Paths.get(dbPath).toAbsolutePath();
        Path backup = Paths.get(backupPath);
        Path dir = db.getParent();
        try {
            if (!Files.isRegularFile(backup) || Files.size(backup) <= 0) {
                // 备份缺失：绝不覆盖，清标记并记录失败结果
                writeResult(dir, "FAIL", fileName, operator, "备份文件不存在或为空，未执行覆盖");
                clearPending(dbPath);
                return readResult(dbPath);
            }
            // 先删 WAL/SHM，避免旧日志套用到恢复后的库
            Files.deleteIfExists(Paths.get(dbPath + "-wal"));
            Files.deleteIfExists(Paths.get(dbPath + "-shm"));
            Files.createDirectories(dir);
            Files.copy(backup, db, StandardCopyOption.REPLACE_EXISTING);
            Files.deleteIfExists(Paths.get(dbPath + "-wal"));
            Files.deleteIfExists(Paths.get(dbPath + "-shm"));
            writeResult(dir, "OK", fileName, operator, p[0]);
            clearPending(dbPath);
            return readResult(dbPath);
        } catch (Exception e) {
            writeResult(dir, "FAIL", fileName, operator, "覆盖失败: " + e.getMessage());
            clearPending(dbPath);
            return readResult(dbPath);
        }
    }

    /** 清标记（恢复执行后/放弃时）。 */
    public static void clearPending(String dbPath) {
        Path dir = Paths.get(dbPath).toAbsolutePath().getParent();
        if (dir == null) return;
        try { Files.deleteIfExists(dir.resolve(PENDING)); } catch (IOException ignored) {}
    }

    /** 读结果文件（供前端提示与审计 Runner）。 */
    public static String readResult(String dbPath) {
        Path dir = Paths.get(dbPath).toAbsolutePath().getParent();
        if (dir == null) return null;
        Path f = dir.resolve(RESULT);
        if (!Files.isRegularFile(f)) return null;
        try {
            String v = new String(Files.readAllBytes(f), StandardCharsets.UTF_8).trim();
            return v.isEmpty() ? null : v;
        } catch (IOException e) { return null; }
    }

    /** 清除结果文件（前端关闭提示时调用）。 */
    public static void clearResult(String dbPath) {
        Path dir = Paths.get(dbPath).toAbsolutePath().getParent();
        if (dir == null) return;
        try { Files.deleteIfExists(dir.resolve(RESULT)); } catch (IOException ignored) {}
    }

    /** 把结果状态从 OK 改为 OK_AUDITED，避免审计 Runner 每次重启重复写审计。 */
    public static void markAudited(String dbPath) {
        Path dir = Paths.get(dbPath).toAbsolutePath().getParent();
        if (dir == null) return;
        Path f = dir.resolve(RESULT);
        if (!Files.isRegularFile(f)) return;
        try {
            String v = new String(Files.readAllBytes(f), StandardCharsets.UTF_8).trim();
            if (v.startsWith("OK|")) {
                Files.write(f, ("OK_AUDITED|" + v.substring(3)).getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) {}
    }

    private static void writeResult(Path dir, String status, String fileName, String operator, String detail) {
        try {
            Files.createDirectories(dir);
            String content = String.join("|", status, safe(fileName), safe(operator), safe(detail));
            Files.write(dir.resolve(RESULT), content.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {}
    }
}
