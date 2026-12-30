package com.att.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BootRestoreTest {

    @TempDir Path tmp;

    private String[] argsFor(Path db) {
        return new String[]{"--spring.datasource.url=jdbc:sqlite:" + db.toString().replace('\\', '/') + "?journal_mode=WAL&busy_timeout=5000"};
    }

    @Test
    void dbPathFromUrl() {
        assertEquals("/data/att.db", BootRestore.dbPathFromUrl("jdbc:sqlite:/data/att.db?journal_mode=WAL"));
        assertEquals("D:/kq/att.db", BootRestore.dbPathFromUrl("jdbc:sqlite:D:/kq/att.db"));
        assertNull(BootRestore.dbPathFromUrl("jdbc:mysql://localhost/x"));
    }

    @Test
    void applyOnBoot_noMarker_noop() throws Exception {
        Path db = tmp.resolve("att.db");
        Files.write(db, "ORIGINAL".getBytes(StandardCharsets.UTF_8));
        String r = BootRestore.applyOnBoot(argsFor(db));
        assertNull(r, "无标记应为 no-op");
        assertEquals("ORIGINAL", new String(Files.readAllBytes(db), StandardCharsets.UTF_8));
    }

    @Test
    void applyOnBoot_restoresAndMarksResult() throws Exception {
        Path db = tmp.resolve("att.db");
        Files.write(db, "OLD_DATA".getBytes(StandardCharsets.UTF_8));
        Files.write(Path.of(db + "-wal"), "stale".getBytes(StandardCharsets.UTF_8));
        Path backup = tmp.resolve("att-20261218-120000.db");
        Files.write(backup, "BACKUP_DATA".getBytes(StandardCharsets.UTF_8));

        BootRestore.request(db.toString(), backup, "admin");
        assertNotNull(BootRestore.readPending(db.toString()), "标记应已写入");

        String result = BootRestore.applyOnBoot(argsFor(db));
        assertNotNull(result);
        assertTrue(result.startsWith("OK|"), result);
        assertEquals("BACKUP_DATA", new String(Files.readAllBytes(db), StandardCharsets.UTF_8));
        assertNull(BootRestore.readPending(db.toString()), "标记应已清除");
        assertFalse(Files.exists(Path.of(db + "-wal")), "旧 WAL 应被删除");
        assertTrue(result.contains("att-20261218-120000.db"));
    }

    @Test
    void applyOnBoot_missingBackup_doesNotOverwrite() throws Exception {
        Path db = tmp.resolve("att.db");
        Files.write(db, "KEEP_ME".getBytes(StandardCharsets.UTF_8));
        Path backup = tmp.resolve("att-20261218-120000.db"); // 不存在
        // 手工写标记指向不存在的备份
        Files.write(tmp.resolve(BootRestore.PENDING),
            BootRestore.buildMarker(db.toString(), backup.toString(), "admin", backup.getFileName().toString()).getBytes(StandardCharsets.UTF_8));

        String result = BootRestore.applyOnBoot(argsFor(db));
        assertNotNull(result);
        assertTrue(result.startsWith("FAIL|"), result);
        assertEquals("KEEP_ME", new String(Files.readAllBytes(db), StandardCharsets.UTF_8), "备份缺失时不得覆盖数据库");
        assertNull(BootRestore.readPending(db.toString()));
    }

    @Test
    void request_rejectsMissingBackup() {
        Path db = tmp.resolve("att.db");
        assertThrows(IllegalArgumentException.class,
            () -> BootRestore.request(db.toString(), tmp.resolve("nope.db"), "admin"));
        assertNull(BootRestore.readPending(db.toString()), "拒绝时不写标记");
    }

    @Test
    void markAudited_changesStatusOnly() throws Exception {
        Path db = tmp.resolve("att.db");
        Files.createDirectories(db.getParent());
        Path backup = tmp.resolve("att-20261218-120000.db");
        Files.write(backup, "X".getBytes(StandardCharsets.UTF_8));
        BootRestore.request(db.toString(), backup, "u");
        BootRestore.applyOnBoot(argsFor(db));
        assertTrue(BootRestore.readResult(db.toString()).startsWith("OK|"));
        BootRestore.markAudited(db.toString());
        assertTrue(BootRestore.readResult(db.toString()).startsWith("OK_AUDITED|"));
        BootRestore.clearResult(db.toString());
        assertNull(BootRestore.readResult(db.toString()));
    }
}
