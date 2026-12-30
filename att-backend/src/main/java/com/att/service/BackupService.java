package com.att.service;

import com.att.config.DbInitConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 数据库备份（VACUUM INTO 在线备份 + 完整性校验 + 清单 + 可选副本目录）。
 *
 * <p>为什么补齐校验与清单：此前只把文件写出来就认为"备份成功"，
 * 若磁盘写满、文件截断、库本身损坏，日志里照样是一行"完成"。
 * 现在每次备份后：
 * <ol>
 *   <li>以只读方式打开备份文件执行 {@code PRAGMA integrity_check}，结果非 ok 即判定失败；</li>
 *   <li>计算文件大小与 SHA-256，追加到备份目录 {@code backup-manifest.txt}（一行一份，便于恢复前核对）；</li>
 *   <li>若配置了副本目录（{@code att.backup.replica-dir} / 环境变量 {@code ATT_BACKUP_REPLICA_DIR}，
 *       比如挂载的群晖共享），复制一份并校验大小一致，用于应对本机磁盘损坏；</li>
 *   <li>主目录保留最近 {@code att.backup.keep}（默认 14）份，副本目录保留最近 {@code att.backup.replica-keep}（默认 7）份；</li>
 *   <li>成功/失败均写入任务台账；失败同时写系统审计（BACKUP_FAIL），页面可见。</li>
 * </ol>
 */
@Service
public class BackupService {

    private static final Logger log = LoggerFactory.getLogger(BackupService.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final DateTimeFormatter TS_FULL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public static final String MANIFEST_NAME = "backup-manifest.txt";

    private final JdbcTemplate jdbc;
    private final TaskRunService taskRunService;
    private final OpLogService opLogService;
    private final String backupDir;
    private final String replicaDir;
    private final int keep;
    private final int replicaKeep;

    public BackupService(DataSource dataSource,
                         TaskRunService taskRunService,
                         OpLogService opLogService,
                         @Value("${att.backup.dir:./backup}") String backupDir,
                         @Value("${att.backup.replica-dir:}") String replicaDir,
                         @Value("${att.backup.keep:14}") int keep,
                         @Value("${att.backup.replica-keep:7}") int replicaKeep) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.taskRunService = taskRunService;
        this.opLogService = opLogService;
        this.backupDir = backupDir;
        this.replicaDir = replicaDir == null ? "" : replicaDir.trim();
        this.keep = Math.max(1, keep);
        this.replicaKeep = Math.max(1, replicaKeep);
    }

    /**
     * 执行一次备份（启动备份与每日定时备份共用）。
     *
     * @param trigger 触发来源（启动备份 / 定时备份），写入任务台账与审计
     * @return true=主备份与（若配置的）副本均成功且校验通过
     */
    public synchronized boolean backup(String trigger) {
        long t0 = System.currentTimeMillis();
        try {
            File dir = new File(backupDir);
            if (!dir.exists() && !dir.mkdirs()) throw new IllegalStateException("无法创建备份目录: " + backupDir);
            DbInitConfig.restrictDirPermissions(dir);

            String name = "att-" + LocalDateTime.now().format(TS) + ".db";
            File out = new File(dir, name);
            String sqlPath = out.getAbsolutePath().replace("'", "''");
            jdbc.execute("VACUUM INTO '" + sqlPath + "'");
            DbInitConfig.restrictFilePermissions(out);

            long size = out.length();
            if (size <= 0) throw new IllegalStateException("备份文件为空: " + out.getAbsolutePath());
            if (!verifyIntegrity(out)) {
                throw new IllegalStateException("备份文件完整性校验未通过（PRAGMA integrity_check 非 ok）");
            }
            String sha256 = sha256(out);

            String replicaInfo = "-";
            String replicaTarget = resolveReplicaTarget(dir, name);
            if (replicaTarget != null) {
                File rdir = new File(replicaDir);
                if (!rdir.exists() && !rdir.mkdirs()) throw new IllegalStateException("无法创建副本目录: " + replicaDir);
                DbInitConfig.restrictDirPermissions(rdir);
                File dst = new File(replicaTarget);
                Files.copy(out.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
                DbInitConfig.restrictFilePermissions(dst);
                if (dst.length() != size) throw new IllegalStateException("副本文件大小与主备份不一致: " + dst.getAbsolutePath());
                prune(rdir, replicaKeep);
                replicaInfo = dst.getAbsolutePath();
            }

            prune(dir, keep);
            appendManifest(dir, trigger, name, size, sha256, replicaInfo);

            String msg = trigger + " 成功: " + name + "（" + humanSize(size) + "，SHA-256 " + sha256.substring(0, 12)
                + "…，完整性 ok" + (replicaTarget != null ? "，副本已复制" : "") + "）";
            taskRunService.success(TaskRunService.T_DB_BACKUP, t0, msg);
            log.info("数据库备份完成({}): {} size={} sha256={} 副本={}", trigger, out.getAbsolutePath(), size, sha256, replicaInfo);
            return true;
        } catch (Exception e) {
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (reason.length() > 200) reason = reason.substring(0, 200);
            String msg = trigger + " 失败: " + reason;
            log.error("数据库备份失败({}): {}", trigger, e.getMessage(), e);
            taskRunService.failed(TaskRunService.T_DB_BACKUP, t0, msg);
            try {
                opLogService.logSystem("BACKUP_FAIL", "数据库备份", msg + "（请检查备份目录权限与磁盘空间）");
            } catch (Exception ignored) { /* 审计失败不掩盖备份失败 */ }
            return false;
        }
    }

    /** 配置了副本目录且不是同一目录时返回副本完整路径，否则 null */
    private String resolveReplicaTarget(File mainDir, String name) {
        if (replicaDir.isEmpty()) return null;
        try {
            File rdir = new File(replicaDir);
            if (rdir.exists() && mainDir.exists()
                && rdir.getCanonicalFile().equals(mainDir.getCanonicalFile())) {
                return null; // 副本目录与主目录相同：无意义，跳过
            }
            return new File(rdir, name).getAbsolutePath();
        } catch (Exception e) {
            return null;
        }
    }

    /** 只读打开备份文件执行 PRAGMA integrity_check，结果必须为 ok */
    static boolean verifyIntegrity(File file) {
        try (java.sql.Connection c = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file.getAbsolutePath());
             java.sql.Statement st = c.createStatement();
             java.sql.ResultSet rs = st.executeQuery("PRAGMA integrity_check")) {
            String r = rs.next() ? rs.getString(1) : null;
            return "ok".equalsIgnoreCase(r);
        } catch (Exception e) {
            log.warn("备份完整性校验打开失败 {}: {}", file.getAbsolutePath(), e.getMessage());
            return false;
        }
    }

    static String sha256(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file.toPath())) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private void appendManifest(File dir, String trigger, String name, long size, String sha256, String replica) {
        try {
            File mf = new File(dir, MANIFEST_NAME);
            String line = LocalDateTime.now().format(TS_FULL) + " | " + trigger + " | " + name + " | " + size
                + " bytes | sha256=" + sha256 + " | integrity=ok | replica=" + replica + System.lineSeparator();
            Files.write(mf.toPath(), line.getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            DbInitConfig.restrictFilePermissions(mf);
        } catch (Exception e) {
            // 清单只是辅助核对，写失败不影响备份本身
            log.warn("备份清单写入失败: {}", e.getMessage());
        }
    }

    private void prune(File dir, int max) {
        try {
            File[] olds = dir.listFiles((d, n) -> n.startsWith("att-") && n.endsWith(".db"));
            if (olds == null || olds.length <= max) return;
            Arrays.sort(olds, Comparator.comparingLong(File::lastModified));
            for (int i = 0; i < olds.length - max; i++) {
                if (olds[i].delete()) log.info("清理旧备份: {}", olds[i].getName());
            }
        } catch (Exception e) {
            log.warn("清理旧备份失败: {}", e.getMessage());
        }
    }

    /** 备份目录（供管理页面展示/恢复预检使用） */
    public String getBackupDir() {
        return backupDir;
    }

    /** 手动备份（系统设置页「立即备份」）：复用同一套 VACUUM INTO + 校验 + 清单 + 副本流程 */
    public boolean manualBackup() {
        return backup("手动备份");
    }

    /**
     * 列出备份目录中的 att-*.db 备份及清单信息（按修改时间倒序，最新在前）。
     * 清单只做快速核对（大小/清单标记），SHA-256 与完整性校验由 {@link #verifyBackup(String)} 按需执行。
     */
    public List<Map<String, Object>> listBackups() {
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        File dir = new File(backupDir);
        File[] files = dir.listFiles((d, n) -> n.matches("att-\\d{8}-\\d{6}\\.db"));
        if (files == null) return out;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        Map<String, Map<String, String>> manifest = readManifest(dir);
        long now = System.currentTimeMillis();
        for (File f : files) {
            Map<String, Object> x = new java.util.LinkedHashMap<>();
            Map<String, String> mi = manifest.get(f.getName());
            x.put("name", f.getName());
            x.put("size", f.length());
            x.put("sizeText", humanSize(f.length()));
            x.put("lastModifiedMillis", f.lastModified());
            x.put("lastModified", LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(f.lastModified()),
                java.time.ZoneId.systemDefault()).format(TS_FULL));
            x.put("ageHours", Math.max(0L, (now - f.lastModified()) / 3600_000L));
            x.put("inManifest", mi != null);
            x.put("trigger", mi == null ? "" : mi.getOrDefault("trigger", ""));
            x.put("manifestTime", mi == null ? "" : mi.getOrDefault("time", ""));
            x.put("manifestIntegrity", mi == null ? "" : mi.getOrDefault("integrity", ""));
            x.put("manifestSizeMatch", mi == null ? null : String.valueOf(f.length()).equals(mi.get("size")));
            x.put("sha256", mi == null ? "" : mi.getOrDefault("sha256", ""));
            out.add(x);
        }
        return out;
    }

    /** 备份恢复预检：校验文件存在、SHA-256 与清单一致、PRAGMA integrity_check=ok，并生成停服恢复指引 */
    public Map<String, Object> verifyBackup(String filename) {
        File f = resolveBackup(filename);
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("name", f.getName());
        out.put("path", f.getAbsolutePath());
        out.put("size", f.length());
        out.put("sizeText", humanSize(f.length()));
        boolean integrityOk = verifyIntegrity(f);
        String sha;
        try {
            sha = sha256(f);
        } catch (Exception e) {
            sha = "";
        }
        Map<String, String> mi = readManifest(f.getParentFile()).get(f.getName());
        String expected = mi == null ? "" : mi.getOrDefault("sha256", "");
        Boolean shaMatch = expected.isEmpty() ? null : expected.equalsIgnoreCase(sha);
        boolean manifestOk = mi != null && "ok".equalsIgnoreCase(mi.getOrDefault("integrity", ""));
        boolean ok = integrityOk && (shaMatch == null || shaMatch);
        out.put("integrityOk", integrityOk);
        out.put("sha256", sha);
        out.put("expectedSha256", expected);
        out.put("shaMatch", shaMatch);
        out.put("inManifest", mi != null);
        out.put("manifestIntegrity", manifestOk ? "ok" : (mi == null ? "缺少清单" : mi.getOrDefault("integrity", "")));
        out.put("ok", ok);
        out.put("message", ok
            ? "备份校验通过：SHA-256" + (shaMatch == null ? "（清单缺失，仅校验完整性）" : "与清单一致") + "，integrity_check=ok"
            : (!integrityOk ? "备份完整性校验未通过（文件可能损坏）"
                : "备份 SHA-256 与清单不一致（文件可能被改动或损坏）"));
        return out;
    }

    /** 读取并解析备份清单：文件名 -> {time, trigger, size, sha256, integrity} */
    private Map<String, Map<String, String>> readManifest(File dir) {
        Map<String, Map<String, String>> out = new java.util.HashMap<>();
        try {
            File mf = new File(dir, MANIFEST_NAME);
            if (!mf.isFile()) return out;
            for (String line : Files.readAllLines(mf.toPath(), StandardCharsets.UTF_8)) {
                String[] p = line.split(" \\| ");
                if (p.length < 6) continue;
                String name = p[2].trim();
                if (!name.matches("att-\\d{8}-\\d{6}\\.db")) continue;
                Map<String, String> m = new java.util.HashMap<>();
                m.put("time", p[0].trim());
                m.put("trigger", p[1].trim());
                m.put("size", p[3].replace("bytes", "").replace("bytes", "").trim());
                m.put("sha256", p[4].replace("sha256=", "").trim());
                m.put("integrity", p[5].replace("integrity=", "").trim());
                out.put(name, m); // 同名行以后出现的为准
            }
        } catch (Exception e) {
            log.warn("读取备份清单失败: {}", e.getMessage());
        }
        return out;
    }

    /** 严格限制备份文件名，禁止路径穿越；返回备份目录下的真实文件（必须存在） */
    public File resolveBackup(String filename) {
        String name = filename == null ? "" : filename.trim();
        if (!name.matches("att-\\d{8}-\\d{6}\\.db")) {
            throw new IllegalArgumentException("备份文件名不合法（仅允许选择备份列表中的 att-时间戳.db）");
        }
        File dir = new File(backupDir);
        File f = new File(dir, name);
        try {
            if (!f.getCanonicalFile().getParentFile().equals(dir.getCanonicalFile())) {
                throw new IllegalArgumentException("备份文件路径不合法");
            }
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("备份文件路径不合法");
        }
        if (!f.isFile()) throw new IllegalArgumentException("备份文件不存在: " + name);
        return f;
    }

    private static String humanSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format("%.1f KB", kb);
        return String.format("%.2f MB", kb / 1024.0);
    }
}
