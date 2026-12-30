package com.att.util;

import com.alibaba.excel.EasyExcel;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * 轻量通用表格解析器：把上传的「外出/请假统计表」读成二维字符串网格（首行为表头）。
 * 与 ImportParser（打卡记录专用 DTO 映射）互补，这里不做任何字段绑定，
 * 只负责：格式嗅探（HTML 伪 Excel 报错 / ZIP=xlsx / OLE2=xls / 纯文本=csv）→ 读出原始行列。
 */
public final class LeaveTableParser {

    private LeaveTableParser() { }

    /**
     * 解析为网格。返回值非空且至少 1 行（表头）；数据行数由调用方校验。
     * 格式无法识别 / HTML 伪 Excel / 加密文件抛 IllegalArgumentException 或 IOException。
     */
    public static List<List<String>> parse(byte[] data, String filename) throws IOException {
        if (looksLikeHtml(data)) {
            throw new IllegalArgumentException("该文件实际是 HTML/XML 表格（业务系统「导出 Excel」常见产物），"
                + "并非真正的 Excel 文件。请用 Excel/WPS 打开后另存为真正的 .xlsx 再上传。");
        }
        String fmt = sniff(data);
        if ("unknown".equals(fmt)) {
            throw new IllegalArgumentException("文件格式无法识别：内容既不是 Excel（ZIP/OLE2 结构），也不是文本 CSV。"
                + "请确认文件未损坏、未加密，后缀与实际格式一致。");
        }
        return "csv".equals(fmt) ? parseCsv(data) : parseExcel(data);
    }

    private static String sniff(byte[] d) {
        if (d.length >= 4 && d[0] == 0x50 && d[1] == 0x4B && d[2] == 0x03 && d[3] == 0x04) return "xlsx";
        if (d.length >= 8 && (d[0] & 0xff) == 0xD0 && (d[1] & 0xff) == 0xCF
            && (d[2] & 0xff) == 0x11 && (d[3] & 0xff) == 0xE0) return "xls";
        if (d.length >= 4 && d[0] == 0x09 && d[1] == 0x08) {
            // 裸 BIFF（Excel 5.0/95 记录流）：少见，明确提示转换而不是报含糊错误
            throw new IllegalArgumentException("该文件是 Excel 95（BIFF5）裸格式，请用 Excel/WPS 打开后"
                + "另存为 .xlsx 再上传。");
        }
        if (d.length >= 3 && d[0] == (byte) 0xEF && d[1] == (byte) 0xBB && d[2] == (byte) 0xBF) return "csv";
        if (looksLikeText(d)) return "csv";
        return "unknown";
    }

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

    private static boolean looksLikeHtml(byte[] d) {
        int n = Math.min(d.length, 512);
        if (n <= 0) return false;
        String head = new String(d, 0, n, StandardCharsets.UTF_8).toLowerCase().trim();
        if (head.startsWith("\ufeff")) head = head.substring(1).trim();
        return head.startsWith("<?xml") || head.startsWith("<!doctype html")
            || head.startsWith("<html") || head.startsWith("<table")
            || head.contains("<table") || head.contains("<html");
    }

    /** Excel（xlsx/xls OLE2）：EasyExcel 无模型读取，headRowNumber(0) 让首行表头也作为数据返回 */
    private static List<List<String>> parseExcel(byte[] data) {
        List<Map<Integer, String>> raw = EasyExcel.read(new ByteArrayInputStream(data))
            .sheet(0)
            .headRowNumber(0)
            .doReadSync();
        List<List<String>> grid = new ArrayList<>();
        if (raw == null) return grid;
        int maxCol = 0;
        for (Map<Integer, String> row : raw) {
            for (Integer k : row.keySet()) {
                if (k != null && k + 1 > maxCol) maxCol = k + 1;
            }
        }
        for (Map<Integer, String> row : raw) {
            List<String> line = new ArrayList<>(Collections.nCopies(maxCol, ""));
            for (Map.Entry<Integer, String> e : row.entrySet()) {
                if (e.getKey() == null) continue;
                String v = e.getValue() == null ? "" : String.valueOf(e.getValue()).trim();
                line.set(e.getKey(), v);
            }
            grid.add(line);
        }
        return grid;
    }

    /**
     * CSV 文本：BOM=UTF-8；否则先按 UTF-8 严格解码（含中文时多半失败），失败回退 GBK。
     * 分隔符按首行探测（制表符优先于逗号，字段数多者胜）。
     */
    private static List<List<String>> parseCsv(byte[] data) {
        Charset cs = StandardCharsets.UTF_8;
        boolean bom = data.length >= 3 && data[0] == (byte) 0xEF && data[1] == (byte) 0xBB && data[2] == (byte) 0xBF;
        if (!bom) {
            try {
                new String(data, StandardCharsets.UTF_8); // UTF-8 严格校验由 String 构造宽松，借助 CharsetDecoder 才严格
                cs = strictDecode(data) ? StandardCharsets.UTF_8 : Charset.forName("GBK");
            } catch (Exception e) {
                cs = Charset.forName("GBK");
            }
        }
        String text = bom
            ? new String(data, 3, data.length - 3, StandardCharsets.UTF_8)
            : new String(data, cs);
        String[] lines = text.split("\r\n|\r|\n");
        char sep = detectSep(lines);
        List<List<String>> grid = new ArrayList<>();
        for (String line : lines) {
            if (line.trim().isEmpty()) { grid.add(new ArrayList<>()); continue; }
            grid.add(splitCsvLine(line, sep));
        }
        return grid;
    }

    /** 严格 UTF-8 解码检测：非法字节序列返回 false（GBK 中文文件用 UTF-8 解码常产生非法序列） */
    private static boolean strictDecode(byte[] data) {
        try {
            java.nio.charset.CodingErrorAction report = java.nio.charset.CodingErrorAction.REPORT;
            java.nio.ByteBuffer in = java.nio.ByteBuffer.wrap(data);
            java.nio.CharBuffer out = java.nio.CharBuffer.allocate(data.length);
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(report).onUnmappableCharacter(report).decode(in, out, true);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static char detectSep(String[] lines) {
        if (lines.length == 0) return ',';
        int comma = count(lines[0], ','), tab = count(lines[0], '\t');
        if (lines.length > 1) {
            comma = Math.max(comma, count(lines[1], ','));
            tab = Math.max(tab, count(lines[1], '\t'));
        }
        return tab > comma ? '\t' : ',';
    }

    private static int count(String s, char c) {
        int n = 0;
        for (char x : s.toCharArray()) if (x == c) n++;
        return n;
    }

    /** 单行 CSV 切分：处理引号包裹与转义（"" → "） */
    private static List<String> splitCsvLine(String line, char sep) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuote) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') { cur.append('"'); i++; }
                    else inQuote = false;
                } else cur.append(c);
            } else if (c == '"') {
                inQuote = true;
            } else if (c == sep) {
                out.add(cur.toString().trim());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        out.add(cur.toString().trim());
        return out;
    }
}
