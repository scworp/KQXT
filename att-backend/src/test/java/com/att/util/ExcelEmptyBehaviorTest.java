package com.att.util;

import com.alibaba.excel.EasyExcel;
import com.alibaba.excel.ExcelWriter;
import com.alibaba.excel.annotation.ExcelProperty;
import com.alibaba.excel.write.metadata.WriteSheet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * EasyExcel 空数据行为防回归测试。
 *
 * <p>背景：FLOW 口径流水导出在 0 行数据时从未调用 write，产出的 xlsx 里没有任何
 * worksheet，Excel 打开直接报错（线上实锤）。此测试固化 EasyExcel 的行为认知，
 * 保证"空数据也必须产出带表头的合法工作簿"这一约定不被改坏。
 */
class ExcelEmptyBehaviorTest {

    public static class Row {
        @ExcelProperty("姓名")
        public String name;
        @ExcelProperty("考勤号码")
        public String attNumber;
    }

    /** 列出内存 xlsx 的所有条目名（POI 5.5+ 使用流式 ZIP data descriptor，需按 ZipFile 读取 central directory） */
    private static List<String> entries(byte[] bytes) throws Exception {
        List<String> names = new java.util.ArrayList<>();
        File tmp = File.createTempFile("att-xlsx-probe-", ".xlsx");
        tmp.deleteOnExit();
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(bytes);
        }
        try (ZipFile zf = new ZipFile(tmp)) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) names.add(en.nextElement().getName());
        }
        return names;
    }

    private static long countSheets(byte[] bytes) throws Exception {
        return entries(bytes).stream().filter(n -> n.startsWith("xl/worksheets/") && n.endsWith(".xml")).count();
    }

    @Test
    @DisplayName("只 build 不 write：零 sheet（writeRecordSheet 空 data 分支的历史病灶）")
    void buildWithoutWriteProducesNoSheet() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ExcelWriter w = EasyExcel.write(out, Row.class).build()) {
            // 不写任何数据
        }
        assertTrue(countSheets(out.toByteArray()) == 0,
            "预期零 worksheet，实际: " + entries(out.toByteArray()));
    }

    @Test
    @DisplayName("write 空列表：EasyExcel 仍会创建 sheet（含表头）")
    void emptyListStillCreatesSheet() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ExcelWriter w = EasyExcel.write(out, Row.class).build()) {
            WriteSheet sheet = EasyExcel.writerSheet("打卡记录").build();
            w.write(Collections.emptyList(), sheet);
        }
        assertTrue(countSheets(out.toByteArray()) >= 1,
            "预期至少 1 个 worksheet，实际: " + entries(out.toByteArray()));
    }
}
