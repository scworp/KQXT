package com.att.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 备份服务：VACUUM 备份、完整性校验、清单、副本目录、保留份数与失败留痕 */
class BackupServiceTest {

    @TempDir
    Path tmp;

    private DriverManagerDataSource db(Path dbFile) {
        DriverManagerDataSource ds = new DriverManagerDataSource(
            "jdbc:sqlite:" + dbFile.toAbsolutePath().toString().replace('\\', '/'));
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE IF NOT EXISTS t (id INTEGER PRIMARY KEY, name TEXT)");
        jdbc.update("INSERT INTO t(name) VALUES ('a'), ('b')");
        return ds;
    }

    @Test
    @DisplayName("备份成功：文件可用、完整性校验 ok、写清单、复制副本并记录台账")
    void backupSuccessWithManifestAndReplica() throws Exception {
        Path root = tmp.resolve("case1");
        Files.createDirectories(root);
        Path backupDir = root.resolve("backup");
        Path replicaDir = root.resolve("replica");
        DriverManagerDataSource ds = db(root.resolve("att.db"));
        TaskRunService taskRun = mock(TaskRunService.class);
        OpLogService opLog = mock(OpLogService.class);
        BackupService svc = new BackupService(ds, taskRun, opLog,
            backupDir.toString(), replicaDir.toString(), 14, 7);

        assertTrue(svc.backup("测试备份"));

        List<Path> main = Files.list(backupDir).filter(p -> p.getFileName().toString().matches("att-\\d{8}-\\d{6}\\.db")).toList();
        assertEquals(1, main.size());
        Path file = main.get(0);
        assertEquals(2, countRows(file), "备份文件应包含业务数据");

        String manifest = Files.readString(backupDir.resolve(BackupService.MANIFEST_NAME), StandardCharsets.UTF_8);
        assertTrue(manifest.contains("测试备份"), manifest);
        assertTrue(manifest.contains("integrity=ok"), manifest);
        assertTrue(manifest.contains("sha256=" + BackupService.sha256(file.toFile())), manifest);

        Path replica = replicaDir.resolve(file.getFileName());
        assertTrue(Files.exists(replica));
        assertEquals(Files.size(file), Files.size(replica));
        assertTrue(manifest.contains("replica=" + replica.toAbsolutePath()), manifest);

        verify(taskRun).success(eq(TaskRunService.T_DB_BACKUP), anyLong(), contains("测试备份 成功"));
        verifyNoInteractions(opLog);
    }

    @Test
    @DisplayName("备份失败：返回 false，写失败台账与 BACKUP_FAIL 审计")
    void backupFailureRecordsAudit() throws Exception {
        Path root = tmp.resolve("case2");
        Files.createDirectories(root);
        Path notADir = root.resolve("not-a-dir");
        Files.writeString(notADir, "x");
        DriverManagerDataSource ds = db(root.resolve("att.db"));
        TaskRunService taskRun = mock(TaskRunService.class);
        OpLogService opLog = mock(OpLogService.class);
        BackupService svc = new BackupService(ds, taskRun, opLog, notADir.toString(), "", 14, 7);

        assertFalse(svc.backup("失败测试"));
        verify(taskRun).failed(eq(TaskRunService.T_DB_BACKUP), anyLong(), contains("失败测试 失败"));
        verify(opLog).logSystem(eq("BACKUP_FAIL"), eq("数据库备份"), contains("失败测试 失败"));
    }

    @Test
    @DisplayName("主目录与副本目录分别按保留份数清理最旧备份")
    void pruneKeepsConfiguredCount() throws Exception {
        Path root = tmp.resolve("case3");
        Path backupDir = Files.createDirectories(root.resolve("backup"));
        Path replicaDir = Files.createDirectories(root.resolve("replica"));
        long old = System.currentTimeMillis() - 86_400_000L;
        for (int i = 0; i < 3; i++) {
            Path f = backupDir.resolve("att-20000101-00000" + i + ".db");
            Files.writeString(f, "old");
            f.toFile().setLastModified(old + i * 1000L);
            Path r = replicaDir.resolve("att-20000101-00000" + i + ".db");
            Files.writeString(r, "old");
            r.toFile().setLastModified(old + i * 1000L);
        }
        DriverManagerDataSource ds = db(root.resolve("att.db"));
        BackupService svc = new BackupService(ds, mock(TaskRunService.class), mock(OpLogService.class),
            backupDir.toString(), replicaDir.toString(), 2, 2);

        assertTrue(svc.backup("清理测试"));

        // 主目录：3 旧 + 1 新 → 保留 2 份（最旧的一份被删）
        List<String> mainNames = Files.list(backupDir).map(p -> p.getFileName().toString())
            .filter(n -> n.endsWith(".db")).sorted().toList();
        assertEquals(2, mainNames.size(), mainNames.toString());
        assertFalse(mainNames.contains("att-20000101-000000.db"), mainNames.toString());

        // 副本目录同样保留 2 份
        List<String> replicaNames = Files.list(replicaDir).map(p -> p.getFileName().toString())
            .filter(n -> n.endsWith(".db")).sorted().toList();
        assertEquals(2, replicaNames.size(), replicaNames.toString());
        assertFalse(replicaNames.contains("att-20000101-000000.db"), replicaNames.toString());
    }

    @Test
    @DisplayName("副本目录与主目录相同则不重复复制；损坏文件完整性校验返回 false")
    void sameDirAndCorruption() throws Exception {
        Path root = tmp.resolve("case4");
        Path dir = Files.createDirectories(root.resolve("backup"));
        DriverManagerDataSource ds = db(root.resolve("att.db"));
        BackupService svc = new BackupService(ds, mock(TaskRunService.class), mock(OpLogService.class),
            dir.toString(), dir.toString(), 14, 7);

        assertTrue(svc.backup("同目录测试"));
        // 同目录时不写副本路径（manifest 里 replica=-）
        String manifest = Files.readString(dir.resolve(BackupService.MANIFEST_NAME), StandardCharsets.UTF_8);
        assertTrue(manifest.contains("replica=-"), manifest);

        Path corrupt = root.resolve("corrupt.db");
        Files.writeString(corrupt, "this is definitely not a sqlite database file");
        assertFalse(BackupService.verifyIntegrity(corrupt.toFile()));
    }

    @Test
    @DisplayName("备份管理：手动备份后可列表、校验 SHA/完整性，路径穿越与非法文件名被拒绝")
    void listVerifyAndTraversal() throws Exception {
        Path root = tmp.resolve("case5");
        Path dir = Files.createDirectories(root.resolve("backup"));
        DriverManagerDataSource ds = db(root.resolve("att.db"));
        TaskRunService taskRun = mock(TaskRunService.class);
        BackupService svc = new BackupService(ds, taskRun, mock(OpLogService.class),
            dir.toString(), "", 14, 7);

        assertTrue(svc.manualBackup());
        List<java.util.Map<String, Object>> list = svc.listBackups();
        assertEquals(1, list.size());
        String name = String.valueOf(list.get(0).get("name"));
        assertTrue(name.matches("att-\\d{8}-\\d{6}\\.db"));
        assertEquals(Boolean.TRUE, list.get(0).get("inManifest"));
        assertEquals(Boolean.TRUE, list.get(0).get("manifestSizeMatch"));

        java.util.Map<String, Object> verify = svc.verifyBackup(name);
        assertEquals(Boolean.TRUE, verify.get("ok"));
        assertEquals(Boolean.TRUE, verify.get("integrityOk"));
        assertEquals(Boolean.TRUE, verify.get("shaMatch"));

        assertThrows(IllegalArgumentException.class, () -> svc.verifyBackup("../att.db"));
        assertThrows(IllegalArgumentException.class, () -> svc.verifyBackup("att-20260101-000000.db"));
        assertThrows(IllegalArgumentException.class, () -> svc.resolveBackup("../../etc/passwd"));
        verify(taskRun).success(eq(TaskRunService.T_DB_BACKUP), anyLong(), contains("手动备份"));
    }

    private static int countRows(Path dbFile) throws Exception {
        try (java.sql.Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t")) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
