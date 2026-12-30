package com.att.service;

import com.att.entity.AttRecord;
import com.att.mapper.AttRecordMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.datatype.jsr310.deser.LocalDateTimeDeserializer;
import com.fasterxml.jackson.datatype.jsr310.ser.LocalDateTimeSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 白名单自动卡（source=EXEMPT）的「删前快照 / 撤销后原样恢复」。
 *
 * <p>背景：集体外出登记会把当天白名单人员凭空生成的 EXEMPT 卡物理删除，
 * 否则会出现「别人都外出、白名单却在岗」的假数据。但撤销核销时若不能把这些卡
 * 恢复回来，那个人当天就凭空少了卡、出勤统计被冤枉。
 *
 * <p>由于删除是物理删除、不保留原卡信息，这里在删除前把原卡完整序列化到 att_config
 * （键值表，无需改表结构），撤销时按快照原样插回——打卡时间、类型与删除前完全一致，
 * 不带任何「被恢复」标记，做到「别留痕」。快照在恢复成功后清除。
 */
@Service
public class WhitelistCardRestoreService {

    private static final Logger log = LoggerFactory.getLogger(WhitelistCardRestoreService.class);
    private static final String KEY_PREFIX = "outgoing.cards.";
    private static final String SOURCE_EXEMPT = "EXEMPT";

    private final AttConfigService configService;
    private final AttRecordMapper recordMapper;
    private final ObjectMapper mapper;

    public WhitelistCardRestoreService(AttConfigService configService, AttRecordMapper recordMapper) {
        this.configService = configService;
        this.recordMapper = recordMapper;
        this.mapper = new ObjectMapper();
        JavaTimeModule module = new JavaTimeModule();
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        module.addSerializer(LocalDateTime.class, new LocalDateTimeSerializer(fmt));
        module.addDeserializer(LocalDateTime.class, new LocalDateTimeDeserializer(fmt));
        this.mapper.registerModule(module);
        this.mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    /** 快照 key（考勤号含特殊字符时也能安全作为键值表主键） */
    static String key(String attNumber, String date) {
        return KEY_PREFIX + attNumber + "." + date;
    }

    /**
     * 删除 EXEMPT 卡之前调用，保存原卡快照。
     * 仅当存在可删卡、且尚无快照时写入，避免同一人同一天二次登记覆盖掉第一批快照。
     *
     * @return 快照的卡片条数（0 表示没有卡可快照）
     */
    public int snapshot(String attNumber, String date) {
        List<AttRecord> cards = queryExemptCards(attNumber, date);
        if (cards.isEmpty()) return 0;
        String k = key(attNumber, date);
        // 已有快照不覆盖：同一人同一天可能多次登记，保留第一次（删卡前最完整）的快照
        if (configService.get(k, null) != null) {
            return cards.size();
        }
        try {
            // 只存必要字段，避免把自增 id 等无意义字段写进快照
            List<Map<String, Object>> slim = new ArrayList<>();
            for (AttRecord r : cards) {
                Map<String, Object> m = new java.util.LinkedHashMap<>();
                m.put("punchTime", r.getPunchTime());
                m.put("punchType", r.getPunchType());
                m.put("rawStatus", r.getRawStatus());
                m.put("source", r.getSource());
                m.put("personId", r.getPersonId());
                m.put("personName", r.getPersonName());
                m.put("attNumber", r.getAttNumber());
                m.put("department", r.getDepartment());
                m.put("machineNo", r.getMachineNo());
                m.put("compareMethod", r.getCompareMethod());
                m.put("hasMask", r.getHasMask());
                m.put("temperature", r.getTemperature());
                slim.add(m);
            }
            configService.put(k, mapper.writeValueAsString(slim));
            return cards.size();
        } catch (Exception e) {
            // 快照失败不能阻断外出登记主流程，但要留日志便于追踪
            log.warn("白名单卡快照写入失败 {}: {}", k, e.getMessage());
            return 0;
        }
    }

    /**
     * 撤销核销后调用：把快照中的 EXEMPT 卡原样插回，并清除快照。
     * 幂等：同一考勤号同一打卡时间已有卡则跳过，避免重复插入。
     *
     * @return 实际恢复的卡片条数
     */
    public int restore(String attNumber, String date) {
        String k = key(attNumber, date);
        String json = configService.get(k, null);
        if (json == null || json.isBlank()) return 0;
        int restored = 0;
        try {
            List<Map<String, Object>> slim = mapper.readValue(json, new TypeReference<List<Map<String, Object>>>() {});
            for (Map<String, Object> m : slim) {
                LocalDateTime punchTime = m.get("punchTime") instanceof String s
                    ? LocalDateTime.parse(s, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) : null;
                if (punchTime == null) continue;
                // 幂等：删除前若因其他途径该卡又存在了，不再插入
                if (recordMapper.findByPersonTime(attNumber, punchTime) != null) continue;
                AttRecord r = new AttRecord();
                r.setAttNumber(attNumber);
                r.setPunchTime(punchTime);
                r.setPunchType(str(m.get("punchType")));
                r.setRawStatus(str(m.get("rawStatus")));
                r.setSource(SOURCE_EXEMPT);
                r.setPersonId(m.get("personId") instanceof Number n ? n.longValue() : null);
                r.setPersonName(str(m.get("personName")));
                r.setDepartment(str(m.get("department")));
                r.setMachineNo(str(m.get("machineNo")));
                r.setCompareMethod(str(m.get("compareMethod")));
                r.setHasMask(m.get("hasMask") instanceof Number n ? n.intValue() : null);
                r.setTemperature(m.get("temperature") instanceof Number n ? n.intValue() : null);
                recordMapper.insert(r);
                restored++;
            }
            // 恢复成功后清除快照，做到「别留痕」
            configService.put(k, "");
            return restored;
        } catch (Exception e) {
            log.warn("白名单卡快照恢复失败 {}: {}", k, e.getMessage());
            return 0;
        }
    }

    /** 查询某人某日的 EXEMPT 卡（按时间升序，保证恢复顺序稳定） */
    private List<AttRecord> queryExemptCards(String attNumber, String date) {
        LocalDateTime start;
        try {
            start = LocalDateTime.parse(date + " 00:00:00", DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        } catch (Exception e) {
            return Collections.emptyList();
        }
        List<AttRecord> list = recordMapper.selectList(new LambdaQueryWrapper<AttRecord>()
            .eq(AttRecord::getAttNumber, attNumber)
            .eq(AttRecord::getSource, SOURCE_EXEMPT)
            .ge(AttRecord::getPunchTime, start)
            .lt(AttRecord::getPunchTime, start.plusDays(1)));
        list.sort(java.util.Comparator.comparing(AttRecord::getPunchTime));
        return list;
    }

    /** 查询某人某日是否还有快照卡（供撤销时判断是否需要恢复） */
    public boolean hasSnapshot(String attNumber, String date) {
        String v = configService.get(key(attNumber, date), null);
        return v != null && !v.isBlank();
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
