package com.att.service;

import com.att.entity.AttDevice;
import com.att.mapper.AttDeviceMapper;
import com.att.util.CredentialCipher;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import org.springframework.stereotype.Service;
import java.time.LocalDateTime;
import java.util.List;

@Service
public class AttDeviceService {

    private final AttDeviceMapper deviceMapper;
    private final CredentialCipher cipher;

    public AttDeviceService(AttDeviceMapper deviceMapper, CredentialCipher cipher) {
        this.deviceMapper = deviceMapper;
        this.cipher = cipher;
    }

    public List<AttDevice> listAll() {
        List<AttDevice> list = deviceMapper.selectList(
            new LambdaQueryWrapper<AttDevice>().orderByAsc(AttDevice::getMachineNo)
        );
        list.forEach(this::fillFlags);
        return list;
    }

    /** 内部链路用：返回带解密凭据的完整设备列表（如健康探测按 IP 找通讯密码） */
    public List<AttDevice> listAllInternal() {
        List<AttDevice> list = deviceMapper.selectList(
            new LambdaQueryWrapper<AttDevice>().orderByAsc(AttDevice::getMachineNo));
        decryptList(list);
        return list;
    }

    /**
     * 前端接口用：默认脱敏（密码字段一律裁剪为 null，仅返回 xxxSet 标记）。
     */
    public AttDevice getById(Long id) {
        AttDevice d = deviceMapper.selectById(id);
        fillFlags(d);
        return d;
    }

    /**
     * 内部链路用（拉取/测试连接）：返回解密后的明文凭据，绝不可直接作为接口响应返回。
     */
    public AttDevice getByIdWithCreds(Long id) {
        return decryptCredentials(deviceMapper.selectById(id));
    }

    /** 回填"是否已设置"标记并裁剪明文密码（commKey / httpPass 都只写不读） */
    private void fillFlags(AttDevice d) {
        if (d == null) return;
        decryptCredentials(d);
        d.setCommKeySet(d.getCommKey() != null && !d.getCommKey().isBlank());
        d.setHttpPassSet(d.getHttpPass() != null && !d.getHttpPass().isBlank());
        d.setCommKey(null);
        d.setHttpPass(null);
    }

    private AttDevice decryptCredentials(AttDevice d) {
        if (d == null) return null;
        d.setCommKey(cipher.decrypt(d.getCommKey()));
        d.setHttpPass(cipher.decrypt(d.getHttpPass()));
        return d;
    }

    /** 写入前加密凭据（空值保持空，已加密值幂等不重复加密） */
    private void encryptCredentials(AttDevice d) {
        if (d == null) return;
        if (d.getCommKey() != null && !d.getCommKey().isBlank()) {
            d.setCommKey(cipher.encrypt(d.getCommKey()));
        }
        if (d.getHttpPass() != null && !d.getHttpPass().isBlank()) {
            d.setHttpPass(cipher.encrypt(d.getHttpPass()));
        }
    }

    private void decryptList(List<AttDevice> list) {
        if (list != null) list.forEach(this::decryptCredentials);
    }

    public AttDevice getByMachineNo(String machineNo) {
        return decryptCredentials(deviceMapper.selectOne(
            new LambdaQueryWrapper<AttDevice>().eq(AttDevice::getMachineNo, machineNo)
        ));
    }

    /**
     * 按中控SN序列号查找设备；未注册则自动创建（machine_no=SN）
     */
    public AttDevice getBySnAutoRegister(String sn, String deviceIp) {
        if (sn == null || sn.isBlank()) return null;
        AttDevice d = firstBySn(sn);
        if (d == null) {
            // 兼容早期手工录入：machine_no 恰好等于SN的设备直接补挂SN
            d = firstByMachineNo(sn);
        }
        if (d == null) {
            d = new AttDevice();
            d.setMachineNo(sn);
            d.setSn(sn);
            d.setDeviceIp(deviceIp);
            d.setModel("中控人脸考勤机(推送自动注册)");
            d.setOnline(1);
            // 标记为自动注册：便于管理员识别"未经审核接入"的设备，避免扫描/伪造SN污染设备表
            d.setAutoRegistered(1);
            d.setLastHeartbeat(LocalDateTime.now());
            deviceMapper.insert(d);
        } else {
            AttDevice up = new AttDevice();
            up.setId(d.getId());
            up.setLastHeartbeat(LocalDateTime.now());
            if (d.getSn() == null || d.getSn().isBlank()) up.setSn(sn);
            up.setOnline(1);
            deviceMapper.updateById(up);
        }
        return decryptCredentials(d);
    }

    /**
     * 只读查找 SN 或等价机器号对应的设备（D-8）：控制器据此判断本次 /iclock 请求是"新设备接入"
     * 还是"已登记设备心跳"，只有前者才需要审计与频控。
     */
    public AttDevice findBySnOrMachineNo(String sn) {
        if (sn == null || sn.isBlank()) return null;
        AttDevice d = firstBySn(sn);
        return decryptCredentials(d != null ? d : firstByMachineNo(sn));
    }

    /**
     * 按 SN 取一条设备。
     * 历史库的 sn 列没有唯一约束（SQLite 的 ALTER TABLE 无法加 UNIQUE），可能存在重复值，
     * 用 selectOne 会抛 TooManyResultsException 导致设备心跳 500，故取 id 最小的一条。
     */
    private AttDevice firstBySn(String sn) {
        List<AttDevice> list = deviceMapper.selectList(
            new LambdaQueryWrapper<AttDevice>().eq(AttDevice::getSn, sn)
                .orderByAsc(AttDevice::getId).last("LIMIT 1"));
        return list.isEmpty() ? null : list.get(0);
    }

    private AttDevice firstByMachineNo(String machineNo) {
        List<AttDevice> list = deviceMapper.selectList(
            new LambdaQueryWrapper<AttDevice>().eq(AttDevice::getMachineNo, machineNo)
                .orderByAsc(AttDevice::getId).last("LIMIT 1"));
        return list.isEmpty() ? null : list.get(0);
    }

    /**
     * 管理员可编辑字段白名单。运行时字段（在线状态/心跳/创建时间/拉取时间与水位/自动注册标记）
     * 只能由内部链路（心跳、拉取、自动注册、定时离线）写入，绝不接受来自用户请求的整包实体覆盖。
     * 否则把 lastPullPunch 改成未来时间即可让该设备永久跳过拉取，造成静默漏采。
     *
     * <p>密码字段留空表示"不修改"：空串归一为 null，配合 MyBatis-Plus 的 NOT_NULL 更新策略不覆盖原值。
     */
    public static AttDevice editableFields(AttDevice src) {
        AttDevice d = new AttDevice();
        if (src == null) return d;
        d.setMachineNo(src.getMachineNo());
        d.setSn(src.getSn());
        d.setDeviceIp(src.getDeviceIp());
        d.setModel(src.getModel());
        d.setPullMode(src.getPullMode());
        d.setPullIntervalMin(src.getPullIntervalMin());
        d.setPullEnabled(src.getPullEnabled());
        d.setCommKey(blankToNull(src.getCommKey()));
        d.setHttpPort(src.getHttpPort());
        d.setHttpUser(src.getHttpUser());
        d.setHttpPass(blankToNull(src.getHttpPass()));
        d.setHttpPath(src.getHttpPath());
        return d;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    /** 新增设备：只接受白名单业务字段，忽略请求里夹带的运行时字段 */
    public boolean saveEditable(AttDevice device) {
        AttDevice safe = editableFields(device);
        encryptCredentials(safe);
        return deviceMapper.insert(safe) > 0;
    }

    /** 管理员编辑：只更新白名单业务字段，运行时字段保持原值 */
    public boolean updateEditable(AttDevice device) {
        AttDevice safe = editableFields(device);
        encryptCredentials(safe);
        safe.setId(device.getId());
        return deviceMapper.updateById(safe) > 0;
    }

    public boolean save(AttDevice device) {
        encryptCredentials(device);
        return deviceMapper.insert(device) > 0;
    }

    /** 内部链路专用（心跳/拉取水位/在线状态）；用户请求请走 updateEditable */
    public boolean update(AttDevice device) {
        // 前端不回显通信密码，留空即"不修改"；空串会被 MyBatis-Plus 当成新值覆盖，必须先归一为 null
        if (device.getCommKey() != null && device.getCommKey().isBlank()) {
            device.setCommKey(null);
        }
        if (device.getHttpPass() != null && device.getHttpPass().isBlank()) {
            device.setHttpPass(null);
        }
        encryptCredentials(device);
        return deviceMapper.updateById(device) > 0;
    }

    public boolean delete(Long id) {
        return deviceMapper.deleteById(id) > 0;
    }

    /**
     * 设备推送数据时刷新在线状态与心跳（D-13）：
     * 入参既可按机器号匹配，也可按 SN 匹配（部分推送设备只上报 SN），避免"数据入库但设备被判离线"。
     */
    public boolean touch(String key) {
        if (key == null || key.isBlank()) return false;
        String k = key.trim();
        AttDevice d = new AttDevice();
        d.setOnline(1);
        d.setLastHeartbeat(LocalDateTime.now());
        return deviceMapper.update(d,
            new LambdaUpdateWrapper<AttDevice>()
                .and(w -> w.eq(AttDevice::getMachineNo, k).or().eq(AttDevice::getSn, k))) > 0;
    }

    /** 列出所有 pullMode=4370 的拉取设备（内部链路，返回解密后的凭据） */
    public List<AttDevice> listPullMode4370() {
        List<AttDevice> list = deviceMapper.selectList(new LambdaQueryWrapper<AttDevice>()
            .eq(AttDevice::getPullMode, "4370"));
        decryptList(list);
        return list;
    }

    /** 按接入方式列出拉取设备（4370=中控直连 / HIK=海康ISAPI，多品牌适配），返回解密后的凭据 */
    public List<AttDevice> listByPullMode(String pullMode) {
        List<AttDevice> list = deviceMapper.selectList(new LambdaQueryWrapper<AttDevice>()
            .eq(AttDevice::getPullMode, pullMode));
        decryptList(list);
        return list;
    }

    /** 将 cutoff 之前无心跳的在线设备标记为离线，返回标记数 */
    public int markOfflineBefore(LocalDateTime cutoff) {
        AttDevice d = new AttDevice();
        d.setOnline(0);
        return deviceMapper.update(d, new LambdaUpdateWrapper<AttDevice>()
            .eq(AttDevice::getOnline, 1)
            .and(w -> w.isNull(AttDevice::getLastHeartbeat).or().lt(AttDevice::getLastHeartbeat, cutoff)));
    }
}
