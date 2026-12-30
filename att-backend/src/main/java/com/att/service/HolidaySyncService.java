package com.att.service;

import com.att.common.Result;
import com.att.entity.AttHoliday;
import com.att.mapper.AttHolidayMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 国家法定节假日同步 —— 数据源 holiday-cn（基于国务院办公厅通知）
 *
 * 数据字段：days[].date + isOffDay(true=放假 / false=调休上班) + name
 * 策略：在线多镜像拉取 → 内置资源兜底 → 本地文件导入；按日期智能合并去重。
 */
@Service
public class HolidaySyncService {

    private static final Logger log = LoggerFactory.getLogger(HolidaySyncService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 数据源镜像：任一成功即可（首个为官方源） */
    private static final String[] MIRRORS = {
        "https://raw.githubusercontent.com/NateScarlet/holiday-cn/master/%d.json",
        "https://cdn.jsdelivr.net/gh/NateScarlet/holiday-cn@master/%d.json",
        "https://fastly.jsdelivr.net/gh/NateScarlet/holiday-cn@master/%d.json"
    };

    private final AttHolidayMapper holidayMapper;
    private final HttpClient httpClient;

    public HolidaySyncService(AttHolidayMapper holidayMapper) {
        this.holidayMapper = holidayMapper;
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    }

    /** 同步结果统计 */
    public static class SyncResult {
        public int inserted;   // 新增
        public int skipped;    // 已存在跳过
        public int offDays;    // 放假天数
        public int workDays;   // 调休上班天数
        public String source;  // 数据来源
        public int year;

        public String summary() {
            return year + " 年：新增 " + inserted + " 条，跳过已存在 " + skipped
                + " 条（放假 " + offDays + " / 调休上班 " + workDays + "），来源 " + source;
        }
    }

    /**
     * 在线同步指定年份：多镜像尝试，失败则用内置资源文件
     */
    public Result<SyncResult> sync(int year) {
        if (year < 2020 || year > 2100) {
            return Result.fail(400, "年份不合法: " + year);
        }
        String json = null;
        String source = null;
        List<String> errors = new ArrayList<>();

        // 1) 在线拉取（多镜像）
        for (String tpl : MIRRORS) {
            String url = String.format(tpl, year);
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .GET().build();
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() == 200 && resp.body() != null && !resp.body().isBlank()) {
                    JsonNode root = MAPPER.readTree(resp.body());
                    if (root.has("days") && root.get("days").isArray()) {
                        json = resp.body();
                        source = "在线 " + URI.create(url).getHost();
                        break;
                    }
                }
                errors.add(URI.create(url).getHost() + " HTTP " + resp.statusCode());
            } catch (Exception e) {
                errors.add(URI.create(url).getHost() + " " + brief(e));
            }
        }

        // 2) 内置资源兜底
        if (json == null) {
            String res = "/holiday/" + year + ".json";
            try (InputStream in = getClass().getResourceAsStream(res)) {
                if (in != null) {
                    json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    source = "内置数据";
                } else {
                    errors.add("内置数据不存在 " + res);
                }
            } catch (Exception e) {
                errors.add("读取内置数据失败 " + brief(e));
            }
        }

        if (json == null) {
            String msg = "同步失败，无法获取 " + year + " 年节假日数据。" + String.join("；", errors);
            log.warn(msg);
            return Result.fail(500, msg);
        }
        return merge(json, year, source);
    }

    /**
     * 启动引导：仅用内置资源导入某年数据，<b>不发起任何网络请求</b>。
     * <p>
     * 与 {@link #sync(int)} 的区别：sync 会先逐个尝试 3 个在线镜像（每个 6~10 秒超时），
     * 放在启动路径上会让断网环境的服务启动白白多挂半分钟；本方法只读 jar 内
     * {@code /holiday/{year}.json}，毫秒级完成。
     *
     * @return 成功/失败的合并结果；该年无内置资源时返回 {@code null}（调用方据此跳过并留痕）
     */
    public Result<SyncResult> syncFromBuiltin(int year) {
        String res = "/holiday/" + year + ".json";
        String json;
        try (InputStream in = getClass().getResourceAsStream(res)) {
            if (in == null) return null;
            json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return Result.fail(500, "读取内置数据失败 " + res + ": " + brief(e));
        }
        return merge(json, year, "内置数据（启动导入）");
    }

    /**
     * 某年是否已同步过节假日数据。
     * <p>
     * 用于定时任务判断「下一年要不要拉」：表里没有该年记录 = 尚未同步。节假日直接决定
     * 「当天是否应出勤」（AttStatusService: {@code if (holiday) continue}），缺一年数据会让整年
     * 的元旦/春节/国庆都按工作日算应出勤，全员被判缺卡。
     */
    public boolean hasYear(int year) {
        LocalDate from = LocalDate.of(year, 1, 1);
        Long n = holidayMapper.selectCount(new LambdaQueryWrapper<AttHoliday>()
            .ge(AttHoliday::getDate, from)
            .lt(AttHoliday::getDate, from.plusYears(1)));
        return n != null && n > 0;
    }

    /**
     * 从上传的本地 JSON 文件导入
     */
    public Result<SyncResult> importFile(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            return Result.fail(400, "文件为空");
        }
        String name = file.getOriginalFilename();
        if (name != null && !name.toLowerCase().endsWith(".json")) {
            return Result.fail(400, "仅支持 .json 文件");
        }
        String json;
        try {
            json = new String(file.getBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return Result.fail(400, "读取文件失败: " + brief(e));
        }
        // 从 JSON 推断年份，失败则用当前年
        int year = java.time.LocalDate.now().getYear();
        try {
            JsonNode root = MAPPER.readTree(json);
            if (root.has("year") && root.get("year").isInt()) year = root.get("year").asInt();
        } catch (Exception ignore) { /* merge 会再次校验 */ }
        return merge(json, year, "本地文件 " + name);
    }

    /**
     * 核心：解析 + 智能合并去重（按日期，已存在则跳过）
     */
    private Result<SyncResult> merge(String json, int year, String source) {
        JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (Exception e) {
            return Result.fail(400, "JSON 解析失败: " + brief(e));
        }
        JsonNode days = root.get("days");
        if (days == null || !days.isArray()) {
            return Result.fail(400, "JSON 缺少 days 数组（需要 holiday-cn 格式）");
        }

        // 已存在的日期集合（全量，避免重复插入）
        Set<LocalDate> existing = new HashSet<>();
        for (AttHoliday h : holidayMapper.selectList(new LambdaQueryWrapper<AttHoliday>())) {
            if (h.getDate() != null) existing.add(h.getDate());
        }

        SyncResult result = new SyncResult();
        result.year = year;
        result.source = source;

        List<AttHoliday> toInsert = new ArrayList<>();
        for (JsonNode day : days) {
            String dateStr = day.path("date").asText(null);
            boolean isOffDay = day.path("isOffDay").asBoolean(false);
            String name = day.path("name").asText("法定节假日");
            if (dateStr == null || dateStr.isBlank()) continue;
            LocalDate date;
            try {
                date = LocalDate.parse(dateStr);
            } catch (Exception e) {
                log.warn("跳过非法日期: {}", dateStr);
                continue;
            }
            if (date.getYear() != year) continue; // 防止跨年数据混入
            if (isOffDay) result.offDays++; else result.workDays++;
            if (existing.contains(date)) {
                result.skipped++;
                continue;
            }
            AttHoliday h = new AttHoliday();
            h.setDate(date);
            // isOffDay=true → 节假日(HOLIDAY)；false → 调休上班(WORK)
            h.setType(isOffDay ? "HOLIDAY" : "WORK");
            h.setRemark(name + "（国家法定节假日，来源：" + source + "）");
            h.setCreateTime(LocalDateTime.now());
            toInsert.add(h);
            existing.add(date);
        }

        int inserted = 0;
        for (AttHoliday h : toInsert) {
            try {
                holidayMapper.insert(h);
                inserted++;
            } catch (Exception e) {
                log.warn("插入节假日失败 {}: {}", h.getDate(), brief(e));
            }
        }
        result.inserted = inserted;
        log.info("节假日同步完成: {}", result.summary());
        return Result.ok(result);
    }

    private static String brief(Throwable e) {
        String m = e.getMessage();
        return m == null || m.isBlank() ? e.getClass().getSimpleName() : m.length() > 120 ? m.substring(0, 120) : m;
    }
}
