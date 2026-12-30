<template>
  <div>
    <!-- 抓取与同步设置：开关 + 什么时候同步（仅持有 device.pull 的账号可见） -->
    <el-card v-if="hasPerm('device.pull')" shadow="never" style="margin-bottom:16px">
      <template #header>
        <div style="display:flex;align-items:center;justify-content:space-between">
          <span style="font-weight:600">抓取与同步设置</span>
          <div style="display:flex;align-items:center;gap:18px">
            <span class="cfg-hint" style="margin-left:0">抓取总开关</span>
            <el-tag :type="pullCfg.enabled ? 'success' : 'info'" size="small" effect="dark">
              {{ pullCfg.enabled ? '抓取已开启' : '抓取已关闭' }}
            </el-tag>
            <el-switch v-perm="'device.pull'" v-model="pullCfg.enabled" size="large" :loading="cfgSaving"
              inline-prompt active-text="开" inactive-text="关" @change="toggleEnabled" />
            <span style="width:1px;height:18px;background:var(--el-border-color)" />
            <span class="cfg-hint" style="margin-left:0">自动同步</span>
            <el-tag :type="!pullCfg.enabled ? 'info' : (pullCfg.autoEnabled ? 'success' : 'warning')" size="small" effect="dark">
              {{ !pullCfg.enabled ? '随总开关' : (pullCfg.autoEnabled ? '已开启' : '已暂停') }}
            </el-tag>
            <el-switch v-perm="'device.pull'" v-model="pullCfg.autoEnabled" size="large" :loading="cfgSaving"
              :disabled="!pullCfg.enabled" inline-prompt active-text="开" inactive-text="关"
              @change="toggleAutoEnabled" />
          </div>
        </div>
      </template>

      <el-alert type="warning" :closable="false" show-icon style="margin-bottom:16px"
        title="4370 模式的中控设备数据是「先到先得」：一旦被某台服务器抓取过，其他电脑可能就再也读不到那些历史流水"
        description="抓取总开关是所有拉取（手动+自动）的总闸，默认关闭：确认这些考勤机只由本系统采集后再打开，关闭期间本系统完全不连设备。打开总闸后，可用「自动同步」开关单独暂停定时抓取，此时仍可在下方手动拉取；若临时要让其他系统导数据，请把总开关关掉。" />

      <el-form :model="pullCfg" label-width="130px" size="small" :disabled="cfgLoading || !hasPerm('device.pull')">
        <el-form-item label="同步方式">
          <el-radio-group v-model="pullCfg.mode">
            <el-radio-button label="INTERVAL">按间隔自动同步</el-radio-button>
            <el-radio-button label="FIXED">每天固定时刻同步</el-radio-button>
          </el-radio-group>
        </el-form-item>

        <el-form-item v-if="pullCfg.mode === 'INTERVAL'" label="同步间隔">
          <el-input-number v-model="pullCfg.intervalMin" :min="1" :max="1440" controls-position="right" style="width:130px" />
          <span class="cfg-hint">分钟（默认 15）。单台设备可在下方列表里单独设间隔</span>
        </el-form-item>

        <el-form-item v-else label="同步时刻">
          <div style="display:flex;flex-wrap:wrap;gap:6px;align-items:center">
            <el-tag v-for="(t, i) in pullCfg.times" :key="t + '-' + i" closable size="large"
              @close="pullCfg.times.splice(i, 1)">{{ t }}</el-tag>
            <el-time-select :model-value="newTime" start="00:00" end="23:45" step="00:15"
              placeholder="选时刻" style="width:130px" @change="addTime" />
          </div>
          <div class="cfg-hint" style="width:100%">
            每天到点抓取一次，最多 12 个时刻；比按间隔更省设备连接，适合一天只看几次考勤的场景
          </div>
        </el-form-item>

        <el-form-item label="允许同步时段">
          <el-time-select v-model="pullCfg.windowStart" start="00:00" end="23:30" step="00:30"
            placeholder="开始" style="width:120px" clearable />
          <span style="margin:0 8px;color:#909399">—</span>
          <el-time-select v-model="pullCfg.windowEnd" start="00:00" end="23:30" step="00:30"
            placeholder="结束" style="width:120px" clearable />
          <span class="cfg-hint">留空=全天；也支持跨零点，如 22:00 — 06:00</span>
        </el-form-item>

        <el-form-item>
          <el-button v-perm="'device.pull'" type="primary" :loading="cfgSaving" @click="saveConfig">保存设置</el-button>
          <span class="cfg-hint" v-if="!pullCfg.enabled">抓取总开关关闭中，手动拉取与自动同步均不可用</span>
          <span class="cfg-hint" v-else-if="!pullCfg.autoEnabled">自动同步已暂停，仍可手动拉取；下方时刻/间隔设置暂不生效</span>
          <span class="cfg-hint" v-else-if="pullCfg.mode === 'FIXED' && pullCfg.nextRun">下次自动同步：{{ pullCfg.nextRun }}</span>
          <span class="cfg-hint" v-else-if="pullCfg.mode === 'INTERVAL'">
            各设备按自身间隔同步，默认每 {{ pullCfg.intervalMin }} 分钟
          </span>
        </el-form-item>

        <el-form-item label="设备状态">
          <span class="cfg-hint" style="margin-left:0">
            拉取设备 {{ pullCfg.deviceCount }} 台（4370/海康/大华）
            <template v-if="pullCfg.pausedCount > 0">
              ，其中 <b style="color:#e6a23c">{{ pullCfg.pausedCount }} 台已暂停抓取</b>
            </template>
          </span>
        </el-form-item>
      </el-form>
    </el-card>

    <!-- 对接配置说明（按品牌） -->
    <el-card shadow="never" style="margin-bottom:16px">
      <template #header>
        <div style="display:flex;align-items:center;justify-content:space-between">
          <span style="font-weight:600">考勤机对接方式（按品牌）</span>
          <el-button size="small" :loading="loading" @click="loadData">刷新状态</el-button>
        </div>
      </template>

      <el-tabs v-model="brandTab" style="margin-bottom:12px">
        <!-- ============ 中控 ZKTeco ============ -->
        <el-tab-pane label="中控 ZKTeco" name="zk">
          <el-tabs v-model="modeTab" type="card" style="margin-bottom:12px">
            <el-tab-pane label="方式一：ADMS 云推送（新固件）" name="push">
              <el-steps :active="pushStepsActive" align-center style="margin:12px 0 16px">
                <el-step title="设备联网" description="设备与考勤服务器在同一内网" />
                <el-step title="开启云考勤" description="设备菜单：云考勤/ADMS → 开启" />
                <el-step title="配置推送地址" description="填入下方对接地址" />
                <el-step title="自动对接" description="握手后自动注册并推送打卡" />
              </el-steps>
              <div style="display:flex;gap:12px;align-items:center;flex-wrap:wrap">
                <span style="font-size:13px;color:#606266">对接地址（ADMS 服务器地址）：</span>
                <el-tag type="primary" size="large" effect="dark" style="font-size:14px">{{ pushUrl }}</el-tag>
                <el-button size="small" @click="copyPushUrl">复制</el-button>
                <span style="font-size:12px;color:#909399">设备「云考勤/ADMS」菜单的服务器地址栏</span>
              </div>
              <el-alert type="info" :closable="false" style="margin-top:12px;font-size:12px">
                Push 协议：设备主动握手 → 心跳 → 上报打卡流水，支持断点续传；
                设备首次推送后自动注册到设备列表并更新在线状态；打卡类型（上午签到/下午签到/下班）由系统按时间窗判定，不依赖设备标签。
              </el-alert>
              <el-alert type="warning" :closable="false" style="margin-top:8px;font-size:12px">
                安全：中控固件通常无法携带密钥参数，系统默认放行内网私有网段（10.x / 172.16-31.x / 192.168.x / 本机）；
                若前置反向代理，系统按代理传递的真实来源 IP 判断，不会因代理地址是本机而误放行公网请求。
                如需额外网段，设置环境变量 <b>ATT_ICLOCK_ALLOW_PREFIXES</b>（IP 前缀逗号分隔）。
              </el-alert>
            </el-tab-pane>

            <el-tab-pane label="方式二：4370 主动拉取（老固件/xFace600）" name="pull">
              <el-steps :active="2" align-center style="margin:12px 0 16px">
                <el-step title="设备接网线" description="考勤机插网线，记下 IP" />
                <el-step title="设备同步时间" description="主菜单→系统设置→时间" />
                <el-step title="系统配置" description="下方新增/编辑设备时选 4370 模式" />
                <el-step v-if="hasPerm('device.pull')" title="打开总开关" description="上方开启抓取，按设定的时刻同步" />
              </el-steps>
              <el-alert type="info" :closable="false" style="font-size:12px">
                4370 协议：<b>服务器主动连考勤机拉取打卡数据</b>，无需设备任何云服务设置，适配 xFace600 Ver 9.01 等老固件。
                设备只需接上网线、同步时间。{{ hasPerm('device.pull') ? '是否抓取、什么时候抓，全部由上方「抓取与同步设置」控制；' : '' }}
                系统记录同步水位，重复拉取不会重复写库。
              </el-alert>
            </el-tab-pane>
          </el-tabs>
        </el-tab-pane>

        <!-- ============ 海康威视 ============ -->
        <el-tab-pane label="海康威视 ISAPI" name="hik">
          <el-steps :active="2" align-center style="margin:12px 0 16px">
            <el-step title="设备联网" description="考勤机插网线，记下 IP" />
            <el-step title="开启 ISAPI" description="设备 Web 管理 → 网络 → 高级 → 集成协议勾选 ISAPI" />
            <el-step title="系统配置" description="下方新增设备选「海康 ISAPI」，填 IP/Web 账号密码" />
            <el-step title="测试并拉取" description="先「测试连接」，再开总开关或立即拉取" />
          </el-steps>
          <el-alert type="info" :closable="false" style="font-size:12px">
            ISAPI 接口：HTTP + Digest 认证 + JSON，无需安装海康 SDK。默认取门禁考勤事件
            <b>/ISAPI/AccessControl/AcsEvent</b>（绝大多数考勤一体机支持）；纯考勤型号若拉取 404，
            在设备配置里把事件路径改为 <b>/ISAPI/Attendance/records</b>。按水位增量拉取，重复拉取不会重复写库。
          </el-alert>
          <el-alert type="warning" :closable="false" style="margin-top:8px;font-size:12px">
            <b>待真机验收</b>：不同固件字段/分页上限有差异，接入新机型时先用「测试连接」+「立即拉取」验证，失败信息会提示具体原因。
          </el-alert>
        </el-tab-pane>

        <!-- ============ 大华 ============ -->
        <el-tab-pane label="大华 CGI" name="dahua">
          <el-steps :active="2" align-center style="margin:12px 0 16px">
            <el-step title="设备联网" description="考勤机插网线，记下 IP" />
            <el-step title="开启网络服务" description="设备 Web 管理 → 网络 → 网络服务确认 CGI 已开启（默认 80 端口）" />
            <el-step title="系统配置" description="下方新增设备选「大华 CGI」，填 IP/Web 账号密码" />
            <el-step title="测试并拉取" description="先「测试连接」，再开总开关或立即拉取" />
          </el-steps>
          <el-alert type="info" :closable="false" style="font-size:12px">
            CGI 接口：HTTP + Digest 认证（大华标准），无需安装大华 SDK。默认取考勤记录
            <b>recordFinder.cgi（AttendanceRecord）</b>；门禁一体机若拉取 404，
            在设备配置里把记录查询改为 <b>action=doFindName&amp;name=AccessControlCardRec</b>。
            大华协议无进出方向字段，打卡类型由系统按时间窗判定。按水位增量拉取，重复拉取不会重复写库。
          </el-alert>
          <el-alert type="warning" :closable="false" style="margin-top:8px;font-size:12px">
            <b>待真机验收</b>：不同固件字段/分页上限有差异，接入新机型时先用「测试连接」+「立即拉取」验证，失败信息会提示具体原因。
          </el-alert>
        </el-tab-pane>
      </el-tabs>
    </el-card>

    <!-- 设备列表 -->
    <el-card shadow="never">
      <template #header><span style="font-weight:600">设备列表</span></template>
      <div style="margin-bottom:16px;display:flex;gap:8px;align-items:center;flex-wrap:wrap">
        <el-button v-perm="'device.edit'" type="success" @click="openDialog()">新增设备</el-button>
        <el-button v-perm="'device.pull'" size="small" :loading="pulling" @click="pullAllNow">立即拉取全部</el-button>
        <template v-if="hasPerm('device.pull')">
          <el-alert v-if="!pullCfg.enabled" type="info" :closable="false" show-icon
            style="padding:4px 10px;flex:1;min-width:260px"
            title="抓取总开关已关闭，定时同步与手动拉取都不会执行" />
          <el-alert v-else-if="!pullCfg.autoEnabled" type="warning" :closable="false" show-icon
            style="padding:4px 10px;flex:1;min-width:260px"
            title="自动同步已暂停，定时任务不会连接设备；仍可手动拉取" />
        </template>
      </div>
      <el-table :data="tableData" border stripe size="small" v-loading="loading">
        <el-table-column label="模式" width="110">
          <template #default="{row}">
            <el-tag v-if="row.pullMode === '4370'" type="warning" size="small">4370 拉取</el-tag>
            <el-tag v-else-if="row.pullMode === 'HIK'" type="success" size="small">海康 ISAPI</el-tag>
            <el-tag v-else-if="row.pullMode === 'DAHUA'" type="danger" size="small">大华 CGI</el-tag>
            <el-tag v-else type="primary" size="small">ADMS 推送</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="machineNo" label="机器号" width="120" show-overflow-tooltip>
          <template #default="{row}">
            {{ row.machineNo || '-' }}
            <el-tooltip v-if="row.autoRegistered === 1" content="设备首次推送时自动注册，未经审核" placement="top">
              <el-tag type="warning" size="small" effect="plain" style="margin-left:4px">自动</el-tag>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column label="SN序列号" width="150" show-overflow-tooltip>
          <template #default="{row}">
            <span v-if="row.sn" style="font-family:Consolas,monospace">{{ row.sn }}</span>
            <el-tooltip v-else :content="row.pullMode === 'push' ? '尚未握手' : '拉取模式不依赖 SN'" placement="top">
              <span style="color:#c0c4cc">—</span>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column prop="deviceIp" label="设备IP" width="140">
          <template #default="{row}">
            <span>{{ row.deviceIp || '-' }}</span>
            <el-button v-if="row.deviceIp" v-perm="'device.edit'" link size="small" type="primary" style="margin-left:4px" @click="testRow(row)">测试</el-button>
          </template>
        </el-table-column>
        <el-table-column prop="model" label="型号" min-width="120" show-overflow-tooltip>
          <template #default="{row}">{{ row.model || '-' }}</template>
        </el-table-column>
        <el-table-column v-if="hasPerm('device.pull')" label="自动抓取" width="100">
          <template #default="{row}">
            <el-switch v-if="isPullMode(row.pullMode)" v-perm="'device.pull'" size="small"
              :model-value="row.pullEnabled !== 0"
              :disabled="switchingId === row.id"
              @change="v => toggleDevice(row, v)" />
            <span v-else style="color:#c0c4cc">—</span>
          </template>
        </el-table-column>
        <el-table-column label="在线" width="80">
          <template #default="{row}">
            <el-tag :type="row.online === 1 ? 'success' : 'danger'" size="small">{{ row.online === 1 ? '在线' : '离线' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="最近心跳/拉取" width="160">
          <template #default="{row}">
            <div>{{ isPullMode(row.pullMode) ? (row.lastPullTime || '-') : (row.lastHeartbeat || '-') }}</div>
            <div v-if="isPullMode(row.pullMode) && row.pullIntervalMin" style="color:#909399;font-size:11px">间隔 {{ row.pullIntervalMin }}min</div>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="240">
          <template #default="{row}">
            <el-button v-perm="'device.edit'" size="small" @click="openDialog(row)">编辑</el-button>
            <el-button v-if="isPullMode(row.pullMode)" v-perm="'device.pull'" size="small" type="warning" :loading="pulling" @click="pullOne(row)">拉取</el-button>
            <el-button v-if="isPullMode(row.pullMode)" v-perm="'device.edit'" size="small" type="primary" plain @click="testOne(row)">测试连接</el-button>
            <el-button v-perm="'device.edit'" size="small" type="danger" @click="del(row)">删</el-button>
          </template>
        </el-table-column>
      </el-table>

      <el-dialog v-model="dialogVisible" :title="form.id ? '编辑设备' : '新增设备'" width="560px">
        <el-form :model="form" label-width="110px">
          <el-form-item label="对接模式">
            <el-radio-group v-model="form.pullMode">
              <el-radio-button label="push">ADMS 推送</el-radio-button>
              <el-radio-button label="4370">4370 拉取</el-radio-button>
              <el-radio-button label="HIK">海康 ISAPI</el-radio-button>
              <el-radio-button label="DAHUA">大华 CGI</el-radio-button>
            </el-radio-group>
            <div style="color:#909399;font-size:12px;margin-top:4px">
              ADMS=中控新固件云考勤推送；4370=服务器主动连中控拉数据（老固件/xFace600）；
              海康=海康威视考勤/门禁一体机 ISAPI 拉取；大华=大华考勤/门禁一体机 CGI 拉取
            </div>
          </el-form-item>
          <el-form-item label="机器号" required>
            <el-input v-model="form.machineNo" placeholder="自定义标识，如 XFace01" />
          </el-form-item>
          <el-form-item label="SN序列号" v-if="form.pullMode === 'push'">
            <el-input v-model="form.sn" placeholder="可留空，Push 模式设备首次推送自动识别" />
          </el-form-item>
          <el-form-item label="设备IP" :required="isPullMode(form.pullMode)">
            <el-input v-model="form.deviceIp" :placeholder="form.pullMode === 'push' ? '可留空' : '考勤机的内网 IP，如 192.0.2.88'" />
            <div style="color:#909399;font-size:12px;margin-top:4px">只接受 IP 地址（不支持域名）</div>
          </el-form-item>
          <el-form-item label="型号">
            <el-input v-model="form.model" placeholder="如 xFace600" />
          </el-form-item>
          <template v-if="isPullMode(form.pullMode)">
            <el-form-item label="参与自动抓取">
              <el-switch v-model="form.pullEnabled" :active-value="1" :inactive-value="0" />
              <span style="margin-left:8px;color:#909399;font-size:12px">关掉后这台设备不参与定时同步（列表里也能单独切换）</span>
            </el-form-item>
            <el-form-item label="拉取间隔">
              <el-input-number v-model="form.pullIntervalMin" :min="1" :max="1440" placeholder="默认 15" />
              <span style="margin-left:8px;color:#909399;font-size:12px">分钟，留空则用全局默认</span>
            </el-form-item>
          </template>
          <template v-if="form.pullMode === '4370'">
            <el-form-item label="通讯密码">
              <el-input v-model="form.commKey" type="password" show-password autocomplete="new-password"
                :placeholder="form.commKeySet ? '已设置，留空表示不修改' : '设备通讯密码（纯数字），无密码留空'" />
              <div style="color:#909399;font-size:12px;margin-top:4px">
                设备菜单「通讯设置 → 安全 → 通讯密码」中的数字；留空表示设备未设密码
              </div>
            </el-form-item>
          </template>
          <template v-if="form.pullMode === 'HIK' || form.pullMode === 'DAHUA'">
            <el-form-item :label="form.pullMode === 'HIK' ? 'HTTP 端口' : 'CGI 端口'">
              <el-input-number v-model="form.httpPort" :min="1" :max="65535" placeholder="默认 80" />
              <span style="margin-left:8px;color:#909399;font-size:12px">设备 Web 服务端口，默认 80</span>
            </el-form-item>
            <el-form-item label="Web 账号">
              <el-input v-model="form.httpUser" placeholder="设备 Web 登录账号，常见 admin" />
            </el-form-item>
            <el-form-item label="Web 密码">
              <el-input v-model="form.httpPass" type="password" show-password autocomplete="new-password"
                :placeholder="form.httpPassSet ? '已设置，留空表示不修改' : '设备 Web 登录密码'" />
            </el-form-item>
            <el-form-item v-if="form.pullMode === 'HIK'" label="事件路径">
              <el-input v-model="form.httpPath" placeholder="默认 /ISAPI/AccessControl/AcsEvent" />
              <div style="color:#909399;font-size:12px;margin-top:4px">
                考勤/门禁一体机保持默认；纯考勤型号若测试连接后拉取 404，改为 /ISAPI/Attendance/records
              </div>
            </el-form-item>
            <el-form-item v-else label="记录查询">
              <el-input v-model="form.httpPath" placeholder="默认 AttendanceRecord（考勤机）" />
              <div style="color:#909399;font-size:12px;margin-top:4px">
                填记录类型：<b>AttendanceRecord</b>（考勤机默认）；门禁一体机若拉取 404，改为
                action=doFindName&amp;name=AccessControlCardRec
              </div>
            </el-form-item>
          </template>
        </el-form>
        <template #footer>
          <el-button @click="dialogVisible = false">取消</el-button>
          <el-button v-perm="'device.edit'" type="primary" @click="save">保存</el-button>
        </template>
      </el-dialog>
    </el-card>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import api from '../api'
import { hasPerm } from '../utils/perm'

const loading = ref(false)
const pulling = ref(false)
const tableData = ref([])
const dialogVisible = ref(false)
const modeTab = ref('push')
const brandTab = ref('zk')
const switchingId = ref(null)

// 拉取模式统一判定（4370/海康/大华共用开关、间隔、拉取、测试连接等交互）
const isPullMode = (m) => m === '4370' || m === 'HIK' || m === 'DAHUA'

// ===== 抓取与同步设置 =====
const pullCfg = reactive({
  enabled: false, autoEnabled: true, mode: 'INTERVAL', times: [], windowStart: '', windowEnd: '',
  intervalMin: 15, nextRun: null, deviceCount: 0, pausedCount: 0
})
const cfgLoading = ref(false)
const cfgSaving = ref(false)
const newTime = ref('')

const form = reactive({
  id: null, machineNo: '', sn: '', deviceIp: '', model: '',
  pullMode: 'push', pullIntervalMin: null, pullEnabled: 1, commKey: '', commKeySet: false,
  httpPort: null, httpUser: '', httpPass: '', httpPath: '', httpPassSet: false
})

// 对接地址：同源部署时直接用当前地址；开发态(Vite 81/5173)后端在 8082
const pushUrl = computed(() => {
  const { protocol, hostname, port } = window.location
  const isDev = port === '81' || port === '5173'
  const finalPort = isDev ? '8082' : port
  return `${protocol}//${hostname}${finalPort ? ':' + finalPort : ''}/iclock/`
})

const pushStepsActive = computed(() => {
  if (!tableData.value.length) return 0
  const anyPush = tableData.value.some(d => !isPullMode(d.pullMode))
  return anyPush ? 4 : 2
})

const copyPushUrl = async () => {
  try { await navigator.clipboard.writeText(pushUrl.value); ElMessage.success('已复制') }
  catch (e) { ElMessage.info(pushUrl.value) }
}

const loadConfig = async () => {
  cfgLoading.value = true
  try {
    const c = await api.device.getPullConfig()
    Object.assign(pullCfg, {
      enabled: !!c.enabled,
      autoEnabled: c.autoEnabled !== false,
      mode: c.mode || 'INTERVAL',
      times: Array.isArray(c.times) ? c.times.slice() : [],
      windowStart: c.windowStart || '',
      windowEnd: c.windowEnd || '',
      intervalMin: c.intervalMin || 15,
      nextRun: c.nextRun || null,
      deviceCount: c.deviceCount || 0,
      pausedCount: c.pausedCount || 0
    })
  } catch (e) {
    if (!e || !e.msg) ElMessage.error('读取抓取设置失败：' + (e.message || ''))
  } finally { cfgLoading.value = false }
}

const buildPayload = () => ({
  enabled: pullCfg.enabled,
  autoEnabled: pullCfg.autoEnabled,
  mode: pullCfg.mode,
  times: pullCfg.times.slice(),
  windowStart: pullCfg.windowStart || '',
  windowEnd: pullCfg.windowEnd || '',
  intervalMin: pullCfg.intervalMin || 15
})

const saveConfig = async () => {
  if (pullCfg.mode === 'FIXED' && pullCfg.times.length === 0) {
    ElMessage.warning('请至少添加一个同步时刻，或切回「按间隔自动同步」')
    return
  }
  cfgSaving.value = true
  try {
    await api.device.savePullConfig(buildPayload())
    ElMessage.success('设置已保存')
    await loadConfig()
    await loadData()
  } catch (e) {
    if (!e || !e.msg) ElMessage.error('保存失败：' + (e.message || ''))
  } finally { cfgSaving.value = false }
}

// 开关立即生效（用户预期是"点一下就生效"，不该还要再点保存）
const toggleEnabled = async (v) => {
  cfgSaving.value = true
  try {
    await api.device.savePullConfig({ ...buildPayload(), enabled: v })
    ElMessage.success(v
      ? (pullCfg.autoEnabled ? '抓取总开关已开启，设备将按设置自动同步' : '抓取总开关已开启，手动拉取可用（自动同步仍暂停）')
      : '抓取总开关已关闭，本系统不再连接设备')
    await loadConfig()
  } catch (e) {
    pullCfg.enabled = !v   // 失败回滚开关状态
    if (!e || !e.msg) ElMessage.error('切换失败：' + (e.message || ''))
  } finally { cfgSaving.value = false }
}

// 自动同步开关立即生效（仅停/启定时任务，不影响手动拉取；总开关关闭时不可切换）
const toggleAutoEnabled = async (v) => {
  cfgSaving.value = true
  try {
    await api.device.savePullConfig({ ...buildPayload(), enabled: true, autoEnabled: v })
    ElMessage.success(v ? '自动同步已开启，定时任务将按设置抓取' : '自动同步已暂停，仍可手动拉取设备')
    await loadConfig()
  } catch (e) {
    pullCfg.autoEnabled = !v   // 失败回滚开关状态
    if (!e || !e.msg) ElMessage.error('切换失败：' + (e.message || ''))
  } finally { cfgSaving.value = false }
}

const addTime = (val) => {
  if (val && !pullCfg.times.includes(val)) {
    pullCfg.times.push(val)
    pullCfg.times.sort()
  }
  newTime.value = ''
}

const toggleDevice = async (row, v) => {
  switchingId.value = row.id
  try {
    await api.device.setPullEnabled(row.id, v)
    row.pullEnabled = v ? 1 : 0
    ElMessage.success(`「${row.machineNo}」${v ? '已恢复' : '已暂停'}自动抓取`)
    await loadConfig()
  } catch (e) {
    if (!e || !e.msg) ElMessage.error('切换失败：' + (e.message || ''))
    await loadData()
  } finally { switchingId.value = null }
}

const loadData = async () => {
  loading.value = true
  try { tableData.value = await api.device.list() } finally { loading.value = false }
}

const openDialog = (row) => {
  if (row) {
    // 只用白名单字段回填：避免把 online/lastHeartbeat/createTime 等运行时字段整包提交，
    // 否则编辑设备会把"最近心跳"回写成打开弹窗那一刻的旧值
    Object.assign(form, {
      id: row.id,
      machineNo: row.machineNo || '',
      sn: row.sn || '',
      deviceIp: row.deviceIp || '',
      model: row.model || '',
      pullMode: row.pullMode || 'push',
      pullIntervalMin: row.pullIntervalMin,
      pullEnabled: row.pullEnabled === 0 ? 0 : 1,
      commKey: '',
      commKeySet: !!row.commKeySet,
      httpPort: row.httpPort,
      httpUser: row.httpUser || '',
      httpPass: '',
      httpPath: row.httpPath || '',
      httpPassSet: !!row.httpPassSet
    })
  } else {
    Object.assign(form, {
      id: null, machineNo: '', sn: '', deviceIp: '', model: '',
      pullMode: 'push', pullIntervalMin: null, pullEnabled: 1, commKey: '', commKeySet: false,
      httpPort: null, httpUser: '', httpPass: '', httpPath: '', httpPassSet: false
    })
  }
  dialogVisible.value = true
}

const save = async () => {
  if (!form.machineNo) { ElMessage.warning('机器号必填'); return }
  if (isPullMode(form.pullMode) && !form.deviceIp) { ElMessage.warning('拉取模式必须填设备 IP'); return }
  if ((form.pullMode === 'HIK' || form.pullMode === 'DAHUA') && !form.httpUser) { ElMessage.warning('拉取模式必须填 Web 账号'); return }
  const isPull = isPullMode(form.pullMode)
  const isHttpPull = form.pullMode === 'HIK' || form.pullMode === 'DAHUA'
  const payload = {
    id: form.id || null,
    machineNo: form.machineNo.trim(),
    sn: isPull ? null : (form.sn || null),
    deviceIp: form.deviceIp ? form.deviceIp.trim() : null,
    model: form.model || null,
    pullMode: form.pullMode,
    pullIntervalMin: isPull ? form.pullIntervalMin : null,
    pullEnabled: isPull ? form.pullEnabled : 1,
    commKey: form.pullMode === '4370' && form.commKey && form.commKey.trim() ? form.commKey.trim() : null,
    httpPort: isHttpPull ? (form.httpPort || 80) : null,
    httpUser: isHttpPull ? (form.httpUser || null) : null,
    // 密码只写不读：编辑时留空=不修改（不传字段），填了=更新
    httpPass: isHttpPull && form.httpPass && form.httpPass.trim() ? form.httpPass.trim() : null,
    httpPath: isHttpPull ? (form.httpPath && form.httpPath.trim() ? form.httpPath.trim() : null) : null
  }
  try {
    if (form.id) await api.device.update(payload)
    else await api.device.save(payload)
    ElMessage.success('保存成功')
    dialogVisible.value = false
    loadData()
    loadConfig()
  } catch (e) {
    if (!e || !e.msg) ElMessage.error('保存失败：' + (e.message || ''))
  }
}

const del = async (row) => {
  try {
    await ElMessageBox.confirm(
      `确认删除设备「${row.machineNo}」？删除后若设备仍在推送会自动重新注册，历史打卡记录不受影响。`,
      '提示', { type: 'warning' })
    await api.device.delete(row.id)
    ElMessage.success('已删除')
    loadData()
  } catch (e) {
    if (e !== 'cancel' && (!e || !e.msg)) ElMessage.error('删除失败：' + (e.message || ''))
  }
}

const healthTest = async (row) => {
  try {
    const r = await api.device.healthCheck(row.deviceIp, 4370)
    if (r.ok) {
      ElMessage.success(`握手成功（${r.transport || 'UDP'}）固件版本: ${r.version || 'ok'}`)
    } else if (r.authRequired) {
      ElMessageBox.alert(
        `${r.error || '设备已启用通讯密码，当前密码不正确或未填写。'}\n\n请在设备菜单「通讯设置 → 安全 → 通讯密码」查看密码，并在本页编辑设备填入。`,
        '需要通讯密码', { type: 'warning', confirmButtonText: '知道了' })
    } else if (r.reachable === false) {
      ElMessage.error(`设备不可达（${r.error || '连接被拒绝'}）：请确认服务器与设备在同一网段、设备 4370 端口未被防火墙拦截`)
    } else {
      ElMessage.error(`握手失败${r.error ? '（' + r.error + '）' : ''}：设备可达但协议未通过，请检查固件/端口`)
    }
  } catch (e) { ElMessage.error('请求失败：' + (e.message || '')) }
}

// D-16：按对接模式选择测试入口——4370 才走 healthCheck（4370 端口握手），
// 海康/大华 HTTP 拉取走 /device/{id}/test（ISAPI/CGI 探测），避免对 HTTP 设备误报"4370 不可达"
const testRow = (row) => {
  if (row.pullMode === 'HIK' || row.pullMode === 'DAHUA') return testOne(row)
  return healthTest(row)
}

const pullOne = async (row) => {
  try {
    pulling.value = true
    const r = await api.device.pullNow(row.id)
    ElMessage.success(`拉取完成：新增 ${r.saved} 条，跳过 ${r.skipped} 条；${r.online ? '设备在线' : '设备离线'}`)
    loadData()
  } catch (e) {
    if (!e || !e.msg) ElMessage.error('拉取失败：' + (e.message || ''))
  } finally { pulling.value = false }
}

const testOne = async (row) => {
  try {
    const r = await api.device.test(row.id)
    if (r.ok) ElMessage.success('连接成功：' + (r.message || '设备可达'))
    else ElMessage.error('连接失败：' + (r.message || '未知原因'))
  } catch (e) {
    if (!e || !e.msg) ElMessage.error('请求失败：' + (e.message || ''))
  }
}

const pullAllNow = async () => {
  try {
    pulling.value = true
    const r = await api.device.pullAll()
    const saved = r.reduce((s, x) => s + x.saved, 0)
    const paused = r.filter(x => x.paused).length
    const failed = r.filter(x => !x.paused && !x.online).length
    ElMessage.success(`已处理 ${r.length} 台拉取设备，新增 ${saved} 条，离线 ${failed} 台${paused ? `，暂停 ${paused} 台` : ''}`)
    loadData()
  } catch (e) {
    if (!e || !e.msg) ElMessage.error('批量拉取失败：' + (e.message || ''))
  } finally { pulling.value = false }
}

onMounted(() => { loadConfig(); loadData() })
</script>

<style scoped>
.cfg-hint {
  color: #909399;
  font-size: 12px;
  margin-left: 8px;
}
</style>
