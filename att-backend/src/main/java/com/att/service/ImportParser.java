package com.att.service;

import com.alibaba.excel.EasyExcel;
import com.alibaba.excel.context.AnalysisContext;
import com.alibaba.excel.event.AnalysisEventListener;
import com.alibaba.excel.exception.ExcelAnalysisStopException;
import com.att.dto.ImportRowDTO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 考勤数据导入解析器（Excel + CSV）。
 * <p>
 * 设计要点：
 * <ul>
 *   <li><b>流式读取</b>：Excel 用 EasyExcel SAX 模式逐行回调，不再把整本工作簿加载进堆，
 *       避免大文件在多实例 512MB~1GB 堆下 OOM；</li>
 *   <li><b>表头语义映射</b>：按中文表头名（含常见别名）映射到字段，而不是绑定列序号，
 *       因此"本系统导出的打卡记录"也能直接回导；表头缺失时退回中控固定 12 列顺序；</li>
 *   <li><b>编码自适应</b>：CSV 同时按 UTF-8 与 GBK 解码，按"表头命中数"择优，
 *       解决中控导出 GBK 文件被当 UTF-8 解码后表头全乱、静默导入 0 行的问题；</li>
 *   <li><b>行数上限</b>：超过 {@link #MAX_ROWS} 直接拒绝，避免单事务长时间锁库。</li>
 * </ul>
 */
public final class ImportParser {

    private static final Logger log = LoggerFactory.getLogger(ImportParser.class);

    /** 单次导入行数上限（配合 50MB 上传上限，防止单事务锁库过久） */
    public static final int MAX_ROWS = 200_000;

    /** 表头之前允许跳过的标题/说明行数（终端导出常在表头上方放一行"XX月考勤导出"） */
    private static final int MAX_TITLE_ROWS = 10;

    private ImportParser() { }

    /** 解析结果：数据行 + 实际识别出的文件格式 */
    public record ParseResult(List<ImportRowDTO> rows, String format) { }

    // ==================== 入口 ====================

    public static ParseResult parse(byte[] data, String filename) throws IOException {
        // 很多业务系统「导出 Excel」实际输出的是 HTML/XML 表格（伪 Excel）：后缀 .xls，
        // 内容全是 <table>/<tr>/<td> 标签。这类文件魔数嗅探不到 ZIP/OLE2，按文本当 CSV 解析
        // 又会得到一堆标签，最终只会报一句含糊的"格式无法识别"。这里单独识别并给出可操作指引。
        if (looksLikeHtml(data)) {
            throw new IOException("该文件实际是 HTML/XML 表格（常见于业务系统「导出 Excel」但实为网页表格），"
                + "并非真正的 Excel 文件。请用 Excel 或 WPS 打开它，另存为真正的 .xlsx，然后再导入。");
        }
        String lower = filename == null ? "" : filename.toLowerCase();
        String fmt = sniff(data, lower);
        List<ImportRowDTO> rows;
        if ("unknown".equals(fmt)) {
            // 到这里说明已排除 HTML 伪表格、ZIP/OLE2 结构与纯文本，只能是损坏或加密的二进制
            throw new IOException("文件格式无法识别：内容既不是 Excel（ZIP/OLE2 结构），也不是文本 CSV。"
                + "请确认文件未损坏、未加密，且后缀与实际格式一致。");
        }
        try {
            rows = "csv".equals(fmt) ? parseCsv(data) : parseExcel(data);
        } catch (Throwable t) {
            if (looksEncrypted(t)) {
                throw new IOException("文件已加密，无法读取。请在 Excel / WPS 中取消密码保护后另存为 .xlsx 再导入。", t);
            }
            // 表头/字段校验抛出的 IllegalArgumentException 要原样保留，
            // 否则"表头被改动"会被包装成"格式无法识别"，掩盖真正的修复点
            if (t instanceof RuntimeException re) throw re;
            if (t instanceof IOException io) throw io;
            throw new IOException(brief(t), t);
        }
        if (!rows.isEmpty()) {
            long withAtt = rows.stream()
                .filter(r -> r.getAttNumber() != null && !r.getAttNumber().isBlank())
                .count();
            if (withAtt == 0) {
                throw new IllegalArgumentException(
                    "未能从文件中解析出任何「考勤号码」，整批数据无法归属到人员。常见原因："
                        + "1) 首行表头不含 考勤号码/工号 等字样（表头被改动）；"
                        + "2) 考勤号码这一列整列为空；"
                        + "3) 列顺序与中控标准不同，请调整为：部门,姓名,考勤号码,日期时间,记录状态,机器号,编号,工种代码,比对方式,卡号,是否有口罩,体温");
            }
        }
        return new ParseResult(rows, fmt);
    }

    /**
     * 读取任意表格为原始二维表（含表头行），供人员花名册等非考勤记录的导入复用。
     * <p>
     * 格式嗅探、编码自适应、CSV 状态机切分、Excel 流式读取全部复用本类实现，
     * 避免每个导入器各写一套解析逻辑后又各自踩一遍 GBK 乱码、伪 Excel、裸 BIFF8 的坑。
     *
     * @return 按行返回的单元格文本；空行与全空列已剔除，不做任何字段语义映射
     */
    public static List<List<String>> parseRawTable(byte[] data, String filename) throws IOException {
        if (looksLikeHtml(data)) {
            throw new IOException("该文件实际是 HTML/XML 表格（常见于业务系统「导出 Excel」但实为网页表格），"
                + "并非真正的 Excel 文件。请用 Excel 或 WPS 打开它，另存为真正的 .xlsx，然后再导入。");
        }
        String lower = filename == null ? "" : filename.toLowerCase();
        String fmt = sniff(data, lower);
        if ("unknown".equals(fmt)) {
            throw new IOException("文件格式无法识别：内容既不是 Excel（ZIP/OLE2 结构），也不是文本 CSV。"
                + "请确认文件未损坏、未加密，且后缀与实际格式一致。");
        }
        try {
            if ("csv".equals(fmt)) {
                String text = decodeText(data);
                return splitCsv(text, detectSeparator(text));
            }
            return readExcelRaw(data);
        } catch (Throwable t) {
            if (looksEncrypted(t)) {
                throw new IOException("文件已加密，无法读取。请在 Excel / WPS 中取消密码保护后另存为 .xlsx 再导入。", t);
            }
            if (t instanceof RuntimeException re) throw re;
            if (t instanceof IOException io) throw io;
            throw new IOException(brief(t), t);
        }
    }

    /** Excel → 原始二维表。裸 BIFF8 先包进 OLE2 容器，再交给 EasyExcel 统一读取。 */
    private static List<List<String>> readExcelRaw(byte[] data) throws IOException {
        byte[] buf = isBareBiff(data) ? wrapBiffIntoOle2(data) : data;
        List<List<String>> out = new ArrayList<>();
        AtomicInteger count = new AtomicInteger();
        AtomicBoolean truncated = new AtomicBoolean(false);
        EasyExcel.read(new ByteArrayInputStream(buf), new AnalysisEventListener<Map<Integer, String>>() {
            @Override
            public void invoke(Map<Integer, String> row, AnalysisContext context) {
                if (count.get() >= MAX_ROWS) {
                    truncated.set(true);
                    throw new ExcelAnalysisStopException();
                }
                if (isBlankRow(row)) return;
                int maxCol = -1;
                for (Integer k : row.keySet()) {
                    if (row.get(k) != null && !row.get(k).isBlank()) maxCol = Math.max(maxCol, k);
                }
                if (maxCol < 0) return;
                List<String> line = new ArrayList<>(maxCol + 1);
                for (int c = 0; c <= maxCol; c++) {
                    String v = row.get(c);
                    line.add(v == null ? "" : v.trim());
                }
                out.add(line);
                count.incrementAndGet();
            }

            @Override
            public void doAfterAllAnalysed(AnalysisContext context) { }
        }).sheet(0).headRowNumber(0).doRead();
        if (truncated.get()) {
            throw new IllegalArgumentException("单次导入不能超过 " + MAX_ROWS + " 行，请拆分文件后分批导入");
        }
        return out;
    }

    /**
     * 魔数嗅探真实格式。xlsx=ZIP(50 4B 03 04)；xls=OLE2(D0 CF 11 E0)；
     * 带 UTF-8 BOM、后缀为 csv/txt、或内容本身是纯文本时判为 CSV。
     * <p>
     * 文本判定很关键：中控终端导出的 CSV 常被命名为 .xls，既不是 ZIP 也不是 OLE2，
     * 只看魔数会落到 unknown 分支，随后按 Excel 解析必然失败。
     */
    private static String sniff(byte[] d, String lower) {
        if (d.length >= 4 && d[0] == 0x50 && d[1] == 0x4B && d[2] == 0x03 && d[3] == 0x04) return "xlsx";
        if (d.length >= 8 && (d[0] & 0xff) == 0xD0 && (d[1] & 0xff) == 0xCF
            && (d[2] & 0xff) == 0x11 && (d[3] & 0xff) == 0xE0) return "xls";
        // 裸 BIFF8：Excel 5.0/95 及部分导出库直接输出的记录流（无 OLE2 容器），首记录 BOF = 09 08
        if (isBareBiff(d)) return "xls";
        if (d.length >= 3 && d[0] == (byte) 0xEF && d[1] == (byte) 0xBB && d[2] == (byte) 0xBF) return "csv";
        if (lower.endsWith(".csv") || lower.endsWith(".txt")) return "csv";
        if (looksLikeText(d)) return "csv";
        return "unknown";
    }

    /** 裸 BIFF8（无 OLE2 容器的 .xls）：首两字节为 BOF 记录号 0x0809，小端存放即 09 08 */
    private static boolean isBareBiff(byte[] d) {
        return d.length >= 4 && d[0] == 0x09 && d[1] == 0x08;
    }

    /**
     * 把裸 BIFF 记录流包进一个最小 OLE2 复合文档，流名固定为 {@code Workbook}。
     * 这是 POI 打开此类文件的通用做法：POI 只认 OLE2/OOXML 两种容器，
     * 但容器内的 Workbook 流内容就是这些 BIFF 记录，包一层即可被完整解析。
     */
    private static byte[] wrapBiffIntoOle2(byte[] biff) throws IOException {
        try (org.apache.poi.poifs.filesystem.POIFSFileSystem fs =
                 new org.apache.poi.poifs.filesystem.POIFSFileSystem()) {
            fs.createDocument(new ByteArrayInputStream(biff), "Workbook");
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(biff.length + 8192);
            fs.writeFilesystem(out);
            return out.toByteArray();
        }
    }

    /**
     * 内容是否是纯文本（CSV）。
     * 采样前 4KB：出现 NUL 字节直接判为二进制（OLE2/ZIP 都会命中），
     * 否则统计"可见字符 + 制表/换行 + 高位字节"占比，≥90% 认定为文本。
     * 高位字节按可打印处理，因为 GBK/UTF-8 的中文正好落在这段。
     */
    private static boolean looksLikeText(byte[] d) {
        int n = Math.min(d.length, 4096);
        if (n <= 0) return false;
        int ok = 0;
        for (int i = 0; i < n; i++) {
            int b = d[i] & 0xff;
            if (b == 0x00) return false;
            if (b == 0x09 || b == 0x0A || b == 0x0D) { ok++; continue; }
            if (b >= 0x20 && b != 0x7F) ok++;
        }
        return ok * 100L / n >= 90;
    }

    /** 是否为 HTML/XML 伪 Excel（内容以标签开头或含 table 标签） */
    private static boolean looksLikeHtml(byte[] d) {
        int n = Math.min(d.length, 512);
        if (n <= 0) return false;
        String head = new String(d, 0, n, java.nio.charset.StandardCharsets.UTF_8).toLowerCase().trim();
        if (head.startsWith("\ufeff")) head = head.substring(1).trim();
        return head.startsWith("<?xml") || head.startsWith("<!doctype html")
            || head.startsWith("<html") || head.startsWith("<table")
            || head.contains("<table") || head.contains("<html");
    }

    /** 是否为加密文件（POI/EasyExcel 抛出的异常链里通常带 encrypted / password / cipher） */
    private static boolean looksEncrypted(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            String m = cur.getMessage() == null ? "" : cur.getMessage().toLowerCase();
            if (m.contains("encrypt") || m.contains("password") || m.contains("cipher")) return true;
            cur = cur.getCause();
        }
        return false;
    }

    /** 异常摘要：压成一行并截断到 80 字，便于拼进用户可见的错误提示 */
    private static String brief(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        if (m == null || m.isBlank()) m = t.getClass().getSimpleName();
        m = m.replaceAll("\\s+", " ").trim();
        return m.length() > 80 ? m.substring(0, 80) + "…" : m;
    }

    // ==================== Excel（流式） ====================

    /**
     * 解析裸 BIFF8 的 .xls（无 OLE2 容器的记录流，常见于 Excel 5.0/95 与部分导出库）。
     * <p>
     * EasyExcel 通过 POI 的 FileMagic 只认 OLE2 / OOXML，遇到裸 BIFF8 会直接抛
     * "Can not find 'Workbook'"，因此这类文件必须交给 HSSFWorkbook 直接读记录流。
     * 表头判定与字段映射复用与标准 Excel 完全相同的逻辑，保证两种格式行为一致。
     */
    private static List<ImportRowDTO> parseBareBiff(byte[] data) {
        // 首选：包进 OLE2 容器交给 POI（适用于裸 BIFF8，且能正确处理共享字符串表 SST）
        try {
            List<ImportRowDTO> r = parseBareBiffByPoi(data);
            // POI 对 BIFF5 可能"打开成功但 0 个 sheet"，此时返回空列表而非抛异常，
            // 必须继续走自研解析，否则会把可解析的文件误判为空表
            if (r != null && !r.isEmpty()) return r;
        } catch (IllegalArgumentException e) {
            throw e;   // 表头/字段校验失败是有效结论，不应回退重试
        } catch (Throwable ignore) {
            // POI 无法识别该容器结构，落到自研解析
        }
        // 回退：BIFF5（Excel 95）及不完全符合规范的记录流
        return parseBiff5Records(data);
    }

    private static List<ImportRowDTO> parseBareBiffByPoi(byte[] data) {
        List<ImportRowDTO> rows = new ArrayList<>();
        org.apache.poi.hssf.usermodel.HSSFWorkbook wb = null;
        try {
            // .xls 的本质是"OLE2 容器 + 名为 Workbook 的 BIFF 流"。裸 BIFF 缺了容器，
            // POI 一律按 OLE2 签名校验会直接拒（NotOLE2FileException），
            // 因此先把它包进一个最小 OLE2 容器，再交给 HSSFWorkbook 正常解析。
            wb = new org.apache.poi.hssf.usermodel.HSSFWorkbook(
                new ByteArrayInputStream(wrapBiffIntoOle2(data)));
            if (wb.getNumberOfSheets() == 0) return rows;
            org.apache.poi.ss.usermodel.Sheet sheet = wb.getSheetAt(0);
            org.apache.poi.ss.usermodel.DataFormatter fmt = new org.apache.poi.ss.usermodel.DataFormatter();

            Map<Integer, String> headers = null;
            boolean headerChecked = false;
            int titleSkipped = 0;

            for (int r = 0; r <= sheet.getLastRowNum(); r++) {
                org.apache.poi.ss.usermodel.Row row = sheet.getRow(r);
                if (row == null) continue;

                Map<Integer, String> cells = new HashMap<>();
                int last = row.getLastCellNum();
                for (int c = 0; c < last; c++) {
                    org.apache.poi.ss.usermodel.Cell cell = row.getCell(c);
                    if (cell == null) continue;
                    String v;
                    if (cell.getCellType() == org.apache.poi.ss.usermodel.CellType.NUMERIC
                        && org.apache.poi.ss.usermodel.DateUtil.isCellDateFormatted(cell)) {
                        // 日期单元格统一成 19 位字符串，避免单元格自定义格式带来的解析差异
                        v = cell.getLocalDateTimeCellValue()
                            .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                    } else if (cell.getCellType() == org.apache.poi.ss.usermodel.CellType.NUMERIC) {
                        double dv = cell.getNumericCellValue();
                        // 整数型数值去掉尾随 .0，避免考勤号 12345 被读成 "12345.0"
                        v = (dv == Math.rint(dv) && !Double.isInfinite(dv))
                            ? String.valueOf((long) dv) : fmt.formatCellValue(cell);
                    } else {
                        v = fmt.formatCellValue(cell);
                    }
                    if (v != null && !v.isBlank()) cells.put(c, v.trim());
                }
                if (cells.isEmpty()) continue;

                if (!headerChecked) {
                    Map<Integer, String> h = mapHeaderByIndex(cells);
                    if (isHeaderLike(h)) {
                        headers = h;
                        headerChecked = true;
                        continue;
                    }
                    if (looksLikeTime(cells.get(3))) {
                        headerChecked = true;   // 无表头但列序可信
                    } else if (nonEmptyCount(cells) >= 3) {
                        throw new IllegalArgumentException(
                            "表头无法识别：首个非空行有 " + nonEmptyCount(cells) + " 个非空列，"
                                + "但不包含 姓名/考勤号码/日期时间 等表头文字，已拒绝导入以避免数据错位。");
                    } else {
                        if (++titleSkipped > MAX_TITLE_ROWS) {
                            throw new IllegalArgumentException(
                                "表头无法识别：前 " + MAX_TITLE_ROWS + " 行内未找到含 姓名/考勤号码/日期时间 的表头。");
                        }
                        continue;
                    }
                }
                rows.add(toDto(headers, cells));
                if (rows.size() > MAX_ROWS) {
                    throw new IllegalArgumentException("单次导入不能超过 " + MAX_ROWS + " 行，请拆分文件后分批导入");
                }
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("解析 .xls 失败（" + e.getClass().getSimpleName() + "）：" + e.getMessage(), e);
        } finally {
            if (wb != null) {
                try { wb.close(); } catch (Exception ignore) { }
            }
        }
        return rows;
    }

    /**
     * 直接解析 BIFF5（Excel 5.0/95）记录流。
     * <p>
     * 这类文件在国产考勤软件导出中偶有出现：12 列标准表头，字符串以 GBK（codepage 936）存放，
     * 且 LABEL 记录的 cch 字段是<b>字节数</b>而非字符数。POI 与 EasyExcel 都不支持该格式
     * （POI 读 OLE2 签名即失败，EasyExcel 按 FileMagic 拒收），只能按记录头逐条解析。
     * <p>
     * 只解析本场景需要的记录类型：LABEL(0x0004/0x0204)、NUMBER(0x0203)、RK(0x027E)、MULRK(0x00BD)。
     */
    private static List<ImportRowDTO> parseBiff5Records(byte[] d) {
        java.nio.charset.Charset cs;
        try {
            cs = java.nio.charset.Charset.forName("GBK");
        } catch (Exception e) {
            cs = java.nio.charset.StandardCharsets.ISO_8859_1;
        }

        Map<Integer, Map<Integer, String>> byRow = new HashMap<>();
        // 诊断计数：区分"记录类型没识别"与"字段偏移不对"
        int labelSeen = 0, labelAccepted = 0, numSeen = 0, rkSeen = 0;
        Map<Integer, Integer> typeCnt = new HashMap<>();
        int off = 0;
        int guard = 0;
        while (off + 4 <= d.length && guard++ < 5_000_000) {
            int type = u16(d, off);
            int len = u16(d, off + 2);
            if (len > d.length - off - 4) break;   // 记录长度越界，说明格式不符或已损坏
            int p = off + 4;
            if (typeCnt.size() < 64) typeCnt.merge(type, 1, Integer::sum);
            switch (type) {
                case 0x0004:
                case 0x0204: { // LABEL：row(2) col(2) xf(2) cch(2) str
                    labelSeen++;
                    if (len > 8) {
                        int row = u16(d, p);
                        int col = u16(d, p + 2);
                        int cch = u16(d, p + 6);
                        // 部分导出器把 cch 写错（实测出现 1024），而 LABEL 记录去掉 8 字节头部后
                        // 剩余部分就是字符串本体，因此以 len-8 为准，仅在 cch 合理时才采信。
                        int strLen = (cch > 0 && 8 + cch <= len) ? cch : (len - 8);
                        String s = new String(d, p + 8, strLen, cs).trim();
                        if (!s.isEmpty()) {
                            putCell(byRow, row, col, s);
                            labelAccepted++;
                        }
                    }
                    break;
                }
                case 0x0203: { // NUMBER：row(2) col(2) xf(2) double(8)
                    numSeen++;
                    if (len >= 14) {
                        int row = u16(d, p);
                        int col = u16(d, p + 2);
                        putCell(byRow, row, col, numToString(Double.longBitsToDouble(readLong(d, p + 6))));
                    }
                    break;
                }
                case 0x027E: { // RK：row(2) col(2) xf(2) rk(4)
                    rkSeen++;
                    if (len >= 10) {
                        int row = u16(d, p);
                        int col = u16(d, p + 2);
                        putCell(byRow, row, col, numToString(rkToDouble(readInt(d, p + 6))));
                    }
                    break;
                }
                case 0x00BD: { // MULRK：row(2) colFirst(2) [xf(2) rk(4)]* colLast(2)
                    if (len >= 12) {
                        int row = u16(d, p);
                        int colFirst = u16(d, p + 2);
                        int cnt = (len - 6) / 6;
                        for (int i = 0; i < cnt; i++) {
                            int q = p + 4 + i * 6;
                            putCell(byRow, row, colFirst + i, numToString(rkToDouble(readInt(d, q + 2))));
                        }
                    }
                    break;
                }
                default:
                    break;
            }
            off += 4 + len;
        }
        if (byRow.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            sb.append("未能从该 .xls 中读出任何单元格内容（已扫描 ").append(off).append(" / ").append(d.length)
              .append(" 字节，记录 ").append(guard).append(" 条；")
              .append("LABEL 记录 ").append(labelSeen).append(" 条，可用 ").append(labelAccepted)
              .append(" 条；NUMBER ").append(numSeen).append("，RK ").append(rkSeen).append("）");
            // 附带出现最多的记录类型，便于判断是"格式不认识"还是"字段偏移不对"
            typeCnt.entrySet().stream()
                .sorted((a, b) -> b.getValue() - a.getValue())
                .limit(6)
                .forEach(e -> sb.append(String.format(" 0x%04X×%d", e.getKey(), e.getValue())));
            sb.append("。文件可能已损坏，或采用了不受支持的加密/自定义格式。");            throw new IllegalArgumentException(sb.toString());
        }
        return buildRowsByRowNo(byRow);
    }

    private static void putCell(Map<Integer, Map<Integer, String>> byRow, int row, int col, String v) {
        if (v == null || v.isEmpty()) return;
        byRow.computeIfAbsent(row, k -> new HashMap<>()).put(col, v);
    }

    /** 按行号升序还原，复用与标准 Excel 完全一致的表头判定与字段映射 */
    private static List<ImportRowDTO> buildRowsByRowNo(Map<Integer, Map<Integer, String>> byRow) {
        List<Integer> rowNos = new ArrayList<>(byRow.keySet());
        java.util.Collections.sort(rowNos);

        List<ImportRowDTO> rows = new ArrayList<>();
        Map<Integer, String> headers = null;
        boolean headerChecked = false;
        int titleSkipped = 0;

        for (Integer rn : rowNos) {
            Map<Integer, String> cells = byRow.get(rn);
            if (cells == null || cells.isEmpty()) continue;
            if (rows.size() > MAX_ROWS) {
                throw new IllegalArgumentException("单次导入不能超过 " + MAX_ROWS + " 行，请拆分文件后分批导入");
            }
            if (!headerChecked) {
                Map<Integer, String> h = mapHeaderByIndex(cells);
                if (isHeaderLike(h)) {
                    headers = h;
                    headerChecked = true;
                    continue;
                }
                if (looksLikeTime(cells.get(3))) {
                    headerChecked = true;   // 无表头但列序可信
                } else if (nonEmptyCount(cells) >= 3) {
                    throw new IllegalArgumentException(
                        "表头无法识别：首个非空行有 " + nonEmptyCount(cells) + " 个非空列，"
                            + "但不包含 姓名/考勤号码/日期时间 等表头文字，已拒绝导入以避免数据错位。");
                } else {
                    if (++titleSkipped > MAX_TITLE_ROWS) {
                        throw new IllegalArgumentException(
                            "表头无法识别：前 " + MAX_TITLE_ROWS + " 行内未找到含 姓名/考勤号码/日期时间 的表头。");
                    }
                    continue;
                }
            }
            rows.add(toDto(headers, cells));
        }
        return rows;
    }

    private static int u16(byte[] d, int o) {
        return (d[o] & 0xff) | ((d[o + 1] & 0xff) << 8);
    }

    private static int readInt(byte[] d, int o) {
        return u16(d, o) | (u16(d, o + 2) << 16);
    }

    private static long readLong(byte[] d, int o) {
        return (readInt(d, o) & 0xffffffffL) | ((long) readInt(d, o + 4) << 32);
    }

    /** Excel RK 编码：低 2 位标志（1=除以100，2=30位整数，否则为 double 高 30 位） */
    private static double rkToDouble(int rk) {
        double v;
        if ((rk & 0x02) != 0) {
            v = rk >> 2;
        } else {
            v = Double.longBitsToDouble(((long) (rk & 0xFFFFFFFC)) << 32);
        }
        if ((rk & 0x01) != 0) v = v / 100.0;
        return v;
    }

    /** 数值转文本：整数去掉尾随 .0，避免工号 12345 变成 "12345.0" */
    private static String numToString(double v) {
        if (!Double.isInfinite(v) && !Double.isNaN(v) && v == Math.rint(v) && Math.abs(v) < 1e15) {
            return String.valueOf((long) v);
        }
        return String.valueOf(v);
    }

    private static List<ImportRowDTO> parseExcel(byte[] data) {
        // 裸 BIFF8 不是 OLE2/OOXML，EasyExcel 的 FileMagic 判定会直接拒绝
        if (isBareBiff(data)) return parseBareBiff(data);

        List<ImportRowDTO> rows = new ArrayList<>();
        AtomicReference<Map<Integer, String>> headers = new AtomicReference<>(null);
        AtomicInteger count = new AtomicInteger();
        AtomicBoolean truncated = new AtomicBoolean(false);
        AtomicBoolean headerChecked = new AtomicBoolean(false);
        AtomicInteger titleSkipped = new AtomicInteger();

        EasyExcel.read(new ByteArrayInputStream(data), new AnalysisEventListener<Map<Integer, String>>() {
            @Override
            public void invoke(Map<Integer, String> row, AnalysisContext context) {
                if (count.get() >= MAX_ROWS) {
                    truncated.set(true);
                    throw new ExcelAnalysisStopException();
                }
                // 空行一律跳过：终端导出或人工整理的文件经常在表头前留空行/标题行，
                // 若把空行当"首行"会误判为"表头无法识别"而拒绝整个文件。
                if (isBlankRow(row)) return;

                // 首行（第一个非空行）可能是表头，也可能是无表头文件的第一条数据：用"命中字段数"判断
                if (!headerChecked.get()) {
                    Map<Integer, String> h = mapHeaderByIndex(row);
                    if (isHeaderLike(h)) {
                        headers.set(h);
                        headerChecked.set(true);
                        return;      // 表头行不产生数据
                    }
                    if (looksLikeTime(row.get(3))) {
                        // 不是表头，但第 4 列确实是时间 → 认定无表头、列序可靠，本行作为数据
                        headerChecked.set(true);
                    } else if (nonEmptyCount(row) >= 3) {
                        // 有多个非空列却不含任何已知表头名 → 表头被改动（如 A,B,C,D）。
                        // 不能当"标题行"跳过，否则会按列序解析，列顺序一不对就静默写错位数据。
                        throw new IllegalArgumentException(
                            "表头无法识别：首个非空行有 " + nonEmptyCount(row) + " 个非空列，"
                                + "但不包含 姓名/考勤号码/日期时间 等表头文字，已拒绝导入以避免数据错位。"
                                + "请检查表头是否被改动；若是文件顶部的说明行，请删除后重试。");
                    } else {
                        // 只有 1~2 个非空单元格 → 视为标题/说明行，继续往下找（最多容忍 10 行）
                        if (titleSkipped.incrementAndGet() > MAX_TITLE_ROWS) {
                            throw new IllegalArgumentException(
                                "表头无法识别：前 " + MAX_TITLE_ROWS + " 行内未找到含 姓名/考勤号码/日期时间 的表头，"
                                    + "已拒绝导入以避免数据错位。请确保文件包含标准表头。");
                        }
                        return;
                    }
                }
                rows.add(toDto(headers.get(), row));
                count.incrementAndGet();
            }

            @Override
            public void doAfterAllAnalysed(AnalysisContext context) { }
        }).sheet(0).headRowNumber(0).doRead();

        if (truncated.get()) {
            throw new IllegalArgumentException("单次导入不能超过 " + MAX_ROWS + " 行，请拆分文件后分批导入");
        }
        return rows;
    }

    // ==================== CSV ====================

    private static List<ImportRowDTO> parseCsv(byte[] data) throws IOException {
        String text = decodeText(data);
        char sep = detectSeparator(text);
        List<List<String>> records = splitCsv(text, sep);
        if (records.isEmpty()) return new ArrayList<>();

        // 查找表头：跳过前导空行与标题/说明行（终端导出常在表头上方放一行"XX月考勤导出"）
        int headerIdx = -1;
        Map<Integer, String> h = null;
        for (int i = 0; i < records.size() && i <= MAX_TITLE_ROWS; i++) {
            List<String> r = records.get(i);
            if (isBlankList(r)) continue;
            Map<Integer, String> cand = mapHeaderByList(r);
            if (isHeaderLike(cand)) {
                headerIdx = i;
                h = cand;
                break;
            }
            String col3 = r.size() > 3 ? r.get(3) : null;
            if (looksLikeTime(col3)) {
                // 不是表头但第 4 列是时间 → 认定无表头、列序可靠，从本行开始按列序解析
                headerIdx = i;
                break;
            }
            if (nonEmptyCountList(r) >= 3) {
                // 多个非空列却不含已知表头名 → 表头被改动（如 A,B,C,D），拒绝以防列序错位写入
                throw new IllegalArgumentException(
                    "表头无法识别：首个非空行有 " + nonEmptyCountList(r) + " 个非空列，"
                        + "但不包含 姓名/考勤号码/日期时间 等表头文字，已拒绝导入以避免数据错位。"
                        + "请检查表头是否被改动；若是文件顶部的说明行，请删除后重试。");
            }
            // 否则视为标题行，继续下一行
        }
        if (headerIdx < 0) {
            throw new IllegalArgumentException(
                "表头无法识别：未找到含 姓名/考勤号码/日期时间 的表头，且列顺序不符合中控标准 12 列，"
                    + "已拒绝导入以避免数据错位。请确保文件包含标准表头。");
        }

        List<ImportRowDTO> rows = new ArrayList<>();
        Map<Integer, String> headers = h;
        int start = (h != null) ? headerIdx + 1 : headerIdx;
        for (int r = start; r < records.size(); r++) {
            if (rows.size() >= MAX_ROWS) {
                throw new IllegalArgumentException("单次导入不能超过 " + MAX_ROWS + " 行，请拆分文件后分批导入");
            }
            List<String> cols = records.get(r);
            if (cols.isEmpty()) continue;
            if (cols.size() == 1 && cols.get(0).isBlank()) continue;
            ImportRowDTO dto = new ImportRowDTO();
            for (int c = 0; c < cols.size(); c++) {
                String field = headers != null ? headers.get(c) : fieldByIndex(c);
                if (field != null) setField(dto, field, cols.get(c));
            }
            rows.add(dto);
        }
        return rows;
    }

    /**
     * 编码自适应：中控终端导出的 CSV 常为 GBK，被当 UTF-8 解码后中文表头变成乱码，
     * 导致所有列匹配失败、整批静默跳过。此处用"表头命中数"作为判据择优，
     * 平手时再看 UTF-8 解码是否出现替换字符 U+FFFD。
     */
    private static String decodeText(byte[] data) {
        int off = 0;
        if (data.length >= 3 && data[0] == (byte) 0xEF && data[1] == (byte) 0xBB && data[2] == (byte) 0xBF) off = 3;
        String utf8 = new String(data, off, data.length - off, StandardCharsets.UTF_8);
        String gbk;
        try {
            gbk = new String(data, off, data.length - off, Charset.forName("GBK"));
        } catch (Exception e) {
            return utf8;
        }
        int su = headerScore(utf8);
        int sg = headerScore(gbk);
        if (sg > su) {
            log.debug("CSV 判定为 GBK 编码（表头命中 UTF-8={} / GBK={}）", su, sg);
            return gbk;
        }
        if (su > sg) return utf8;
        return utf8.indexOf('\uFFFD') >= 0 ? gbk : utf8;
    }

    /** 表头命中分：取首行切分后能映射到已知字段的数量 */
    private static int headerScore(String text) {
        if (text == null || text.isEmpty()) return 0;
        int nl = text.indexOf('\n');
        String firstLine = nl > 0 ? text.substring(0, nl) : text;
        char sep = firstLine.contains("\t") && !firstLine.contains(",") ? '\t' : ',';
        int score = 0;
        for (String cell : firstLine.split(sep == '\t' ? "\t" : ",")) {
            if (headerToField(cell) != null) score++;
        }
        return score;
    }

    private static char detectSeparator(String text) {
        int nl = text.indexOf('\n');
        String firstLine = nl > 0 ? text.substring(0, nl) : text;
        int comma = 0, tab = 0;
        boolean inQuote = false;
        for (int i = 0; i < firstLine.length(); i++) {
            char c = firstLine.charAt(i);
            if (c == '"') inQuote = !inQuote;
            else if (!inQuote && c == ',') comma++;
            else if (!inQuote && c == '\t') tab++;
        }
        return tab > comma ? '\t' : ',';
    }

    /**
     * CSV 状态机切分：支持双引号包裹、"" 转义（表示一个引号字符）、引号内换行与分隔符。
     */
    private static List<List<String>> splitCsv(String text, char sep) {
        List<List<String>> records = new ArrayList<>();
        List<String> cur = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inQuote) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        sb.append('"');
                        i++;
                    } else {
                        inQuote = false;
                    }
                } else {
                    sb.append(c);
                }
                continue;
            }
            if (c == '"') {
                inQuote = true;
            } else if (c == sep) {
                cur.add(sb.toString());
                sb.setLength(0);
            } else if (c == '\n') {
                cur.add(sb.toString());
                sb.setLength(0);
                records.add(cur);
                cur = new ArrayList<>();
            } else if (c != '\r') {
                sb.append(c);
            }
        }
        if (sb.length() > 0 || !cur.isEmpty()) {
            cur.add(sb.toString());
            records.add(cur);
        }
        return records;
    }

    // ==================== 表头映射 ====================

    private static final String[] COL_ORDER = {
        "department", "name", "attNumber", "punchTime", "recordStatus", "machineNo",
        "serial", "workType", "compareMethod", "cardNo", "hasMask", "temperature"
    };

    /** 中控 12 列固定顺序兜底（表头缺失时使用） */
    private static String fieldByIndex(int idx) {
        return idx >= 0 && idx < COL_ORDER.length ? COL_ORDER[idx] : null;
    }

    private static Map<Integer, String> mapHeaderByIndex(Map<Integer, String> row) {
        Map<Integer, String> out = new HashMap<>();
        for (Map.Entry<Integer, String> e : row.entrySet()) {
            String f = headerToField(e.getValue());
            if (f != null) out.put(e.getKey(), f);
        }
        return out;
    }

    private static Map<Integer, String> mapHeaderByList(List<String> row) {
        Map<Integer, String> out = new HashMap<>();
        for (int i = 0; i < row.size(); i++) {
            String f = headerToField(row.get(i));
            if (f != null) out.put(i, f);
        }
        return out;
    }

    /** 是否像表头：至少命中 3 个字段，且包含姓名或考勤号码（防止把数据行误判为表头） */
    private static boolean isHeaderLike(Map<Integer, String> mapped) {
        if (mapped.size() < 3) return false;
        return mapped.containsValue("name") || mapped.containsValue("attNumber");
    }

    /**
     * 粗略判断文本是否为日期时间，用于校验"无表头文件的列序是否可信"。
     * 支持 2026-12-05 / 2026/12/5 08:20[:00] / ISO(T 分隔) / Excel 日期序列号。
     */
    private static boolean looksLikeTime(String s) {
        if (s == null) return false;
        String v = s.trim();
        if (v.isEmpty()) return false;
        if (v.matches("\\d{4}[-/.]\\d{1,2}[-/.]\\d{1,2}([ T]\\d{1,2}:\\d{1,2}(:\\d{1,2})?.*)?")) return true;
        return v.matches("\\d{5}(\\.\\d+)?");
    }

    /** 整行是否为空（Excel Map 形态）：空行不参与表头判定，也不产生数据 */
    private static boolean isBlankRow(Map<Integer, String> row) {
        if (row == null || row.isEmpty()) return true;
        for (String v : row.values()) {
            if (v != null && !v.isBlank()) return false;
        }
        return true;
    }

    /** 整行是否为空（CSV List 形态） */
    private static boolean isBlankList(List<String> row) {
        if (row == null || row.isEmpty()) return true;
        for (String v : row) {
            if (v != null && !v.isBlank()) return false;
        }
        return true;
    }

    /** 非空单元格个数（Excel Map 形态），用于区分"标题行"与"被改动的表头" */
    private static int nonEmptyCount(Map<Integer, String> row) {
        if (row == null) return 0;
        int n = 0;
        for (String v : row.values()) {
            if (v != null && !v.isBlank()) n++;
        }
        return n;
    }

    /** 非空单元格个数（CSV List 形态） */
    private static int nonEmptyCountList(List<String> row) {
        if (row == null) return 0;
        int n = 0;
        for (String v : row) {
            if (v != null && !v.isBlank()) n++;
        }
        return n;
    }

    /**
     * 中文表头 → 字段名。覆盖中控导出、本系统导出（打卡时间/考勤动作等）与常见别名，
     * 使"导出 → 修改 → 回导"闭环成立。
     */
    static String headerToField(String raw) {
        if (raw == null) return null;
        String k = raw.replace("\uFEFF", "")
            .replaceAll("[\\s\u00A0]", "")
            .replace("（", "(").replace("）", ")")
            .replace("*", "")
            .toLowerCase();
        if (k.isEmpty()) return null;
        return switch (k) {
            case "部门", "所属部门", "科室", "部门名称" -> "department";
            case "姓名", "员工姓名", "人员姓名", "名字", "员工" -> "name";
            case "考勤号码", "考勤号", "工号", "员工编号", "人员编号", "员工工号", "考勤号码/工号" -> "attNumber";
            case "日期时间", "打卡时间", "日期/时间", "时间", "打卡日期时间", "记录时间", "打卡日期" -> "punchTime";
            case "记录状态", "状态", "打卡状态", "原始状态" -> "recordStatus";
            case "机器号", "设备号", "终端号", "设备编号", "机器编号" -> "machineNo";
            case "编号", "序号", "流水号" -> "serial";
            case "工种代码", "工种" -> "workType";
            case "比对方式", "验证方式", "识别方式", "比对" -> "compareMethod";
            case "卡号", "工卡号", "卡编号" -> "cardNo";
            case "是否有口罩", "口罩", "有无口罩" -> "hasMask";
            case "体温", "温度", "体温度数" -> "temperature";
            default -> null;
        };
    }

    private static void setField(ImportRowDTO dto, String field, String value) {
        String v = value == null ? null : value.trim();
        switch (field) {
            case "department" -> dto.setDepartment(v);
            case "name" -> dto.setName(v);
            case "attNumber" -> dto.setAttNumber(v);
            case "punchTime" -> dto.setPunchTime(v);
            case "recordStatus" -> dto.setRecordStatus(v);
            case "machineNo" -> dto.setMachineNo(v);
            case "serial" -> dto.setSerial(v);
            case "workType" -> dto.setWorkType(v);
            case "compareMethod" -> dto.setCompareMethod(v);
            case "cardNo" -> dto.setCardNo(v);
            case "hasMask" -> dto.setHasMask(v);
            case "temperature" -> dto.setTemperature(v);
            default -> { }
        }
    }

    private static ImportRowDTO toDto(Map<Integer, String> headers, Map<Integer, String> row) {
        ImportRowDTO dto = new ImportRowDTO();
        for (Map.Entry<Integer, String> e : row.entrySet()) {
            int idx = e.getKey();
            String field = headers != null ? headers.get(idx) : fieldByIndex(idx);
            if (field != null) setField(dto, field, e.getValue());
        }
        return dto;
    }
}
