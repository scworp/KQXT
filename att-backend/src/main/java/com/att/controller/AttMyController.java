package com.att.controller;

import com.att.common.Result;
import com.att.entity.AttUser;
import com.att.mapper.AttUserMapper;
import com.att.service.AttDailyService;
import com.att.service.AttRecordService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;

/**
 * 员工自助查询：仅能查看本人考勤，考勤号码取自登录账号绑定关系，不接受外部传参
 */
@RestController
@RequestMapping("/api/my")
public class AttMyController {

    private final AttUserMapper userMapper;
    private final AttDailyService dailyService;
    private final AttRecordService recordService;

    public AttMyController(AttUserMapper userMapper, AttDailyService dailyService,
                           AttRecordService recordService) {
        this.userMapper = userMapper;
        this.dailyService = dailyService;
        this.recordService = recordService;
    }

    /** 我的日汇总（默认近30天，实时计算） */
    @GetMapping("/daily")
    @com.att.common.RequirePerm(com.att.common.Perms.MY_VIEW)
    public Result<?> daily(HttpServletRequest request,
                           @RequestParam(required = false) String startDate,
                           @RequestParam(required = false) String endDate) {
        String attNumber = myAttNumber(request);
        if (attNumber == null) return Result.fail(400, "当前账号未关联考勤人员，请联系管理员");
        LocalDate end = notBlank(endDate) ? LocalDate.parse(endDate) : LocalDate.now();
        LocalDate start = notBlank(startDate) ? LocalDate.parse(startDate) : end.minusDays(29);
        if (start.isAfter(end)) return Result.fail(400, "开始日期不能晚于结束日期");
        if (start.plusDays(92).isBefore(end)) return Result.fail(400, "区间查询不能超过 92 天");
        return Result.ok(dailyService.listByPerson(attNumber, start, end));
    }

    /** 我的打卡流水（最近300条）；来源/原始状态等敏感字段不下发 */
    @GetMapping("/records")
    @com.att.common.RequirePerm(com.att.common.Perms.MY_VIEW)
    public Result<?> records(HttpServletRequest request,
                             @RequestParam(required = false) String startDate,
                             @RequestParam(required = false) String endDate) {
        String attNumber = myAttNumber(request);
        if (attNumber == null) return Result.fail(400, "当前账号未关联考勤人员，请联系管理员");
        var list = recordService.page(1, 300, attNumber, null, null, startDate, endDate).getRecords();
        // 数据来源必须对本人可见（视同出勤 EXEMPT 需可辨识）；设备原始状态与导入批次仍不下发
        list.forEach(r -> { r.setRawStatus(null); r.setImportBatch(null); });
        return Result.ok(list);
    }

    private String myAttNumber(HttpServletRequest request) {
        Long userId = (Long) request.getAttribute("userId");
        if (userId == null) return null;
        AttUser u = userMapper.selectById(userId);
        return u != null && notBlank(u.getAttNumber()) ? u.getAttNumber() : null;
    }

    private boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}


