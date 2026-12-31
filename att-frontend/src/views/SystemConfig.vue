<template>
  <div>
    <el-alert type="info" :closable="false" style="margin-bottom:16px">
      <template #title>
        外部考勤同步、同步对账中心、准确性测试与人员匹配治理已独立为「数据采集 → 外部考勤」页面。
        <el-link type="primary" :underline="false" style="font-size:13px;vertical-align:baseline" @click="$router.push('/zk')">
          前往外部考勤
        </el-link>
      </template>
    </el-alert>
    <el-tabs v-model="activeSysTab" class="section-tabs" @tab-change="onSysTabChange">
      <el-tab-pane label="基础信息" name="basic">
            <el-card shadow="never">
              <template #header><span style="font-weight:600">系统设置</span></template>
              <el-form label-width="120px" class="stack-form" style="max-width:640px" v-loading="loading">
                <el-form-item label="系统名称">
                  <el-input v-model="systemName" maxlength="50" show-word-limit
                    placeholder="如：××单位考勤系统" />
                  <div style="color:#909399;font-size:12px;margin-top:4px">
                    保存后登录页、左侧栏、浏览器标签页标题全局生效
                  </div>
                </el-form-item>
                <el-form-item label="系统 LOGO">
                  <div class="logo-setting">
                    <div v-if="logo" class="logo-preview"><img :src="logo" alt="系统 LOGO" /></div>
                    <div v-else class="logo-preview logo-preview--empty">未设置</div>
                    <div>
                      <input ref="logoInput" type="file" accept="image/png,image/jpeg,image/webp"
                        style="display:none" @change="onLogoPicked" />
                      <el-button @click="pickLogo">选择图片</el-button>
                      <el-button v-if="logo" link type="danger" style="margin-left:8px" @click="clearLogo">移除 LOGO</el-button>
                      <div style="color:#909399;font-size:12px;margin-top:6px;line-height:1.6">
                        支持 PNG / JPEG / WebP，≤200KB；上传后自动去除白底并转为透明 PNG；显示在登录页、左侧栏与浏览器标签页图标；移除后仅显示文字
                      </div>
                    </div>
                  </div>
                </el-form-item>
                <el-form-item label="版权信息">
                  <el-input v-model="copyright" maxlength="100" show-word-limit clearable
                    placeholder="留空则默认显示：© 当前年份 + 系统名称 + 版权所有" />
                  <div style="color:#909399;font-size:12px;margin-top:4px">
                    显示在登录页与所有页面底部；留空保存即恢复默认（随系统名称与年份自动更新）
                  </div>
                </el-form-item>
                <el-form-item label="打卡时刻展示">
                  <el-switch v-model="punchTimeVisible" active-text="开启" inactive-text="关闭" />
                  <div style="color:#909399;font-size:12px;margin-top:6px;line-height:1.7">
                    默认关闭：考勤管理员在「考勤记录」页看不到每条打卡的精确时刻，导出文件也不含时刻。
                    开启后，考勤管理员可在记录页逐条点击「查看」按需获取单条打卡时刻（每次查看记入操作审计）；
                    只读账号与员工账号恒定不可查看（员工本人的「我的考勤」不受影响）。
                    批量接口与导出恒定不下发时刻，不随本开关放开。
                  </div>
                </el-form-item>
                <el-form-item>
                  <el-button type="primary" :loading="saving" @click="save">保存</el-button>
                </el-form-item>
              </el-form>
            </el-card>

            <el-card shadow="never" style="margin-top:16px">
              <template #header>
                <span style="font-weight:600">设备推送字段映射（可选，多品牌对接）</span>
              </template>
              <el-alert type="info" :closable="false" style="margin-bottom:12px">
                <template #title>
                  支持自定义 HTTP 上报的第三方考勤设备，在此把它的 JSON 字段映射到系统标准字段（JSON Pointer 格式）。
                  示例：<code>{"attNumber":"/staffId","name":"/personName","punchTime":"/time","department":"/dept","machineNo":"/sn"}</code>。
                  punchTime 支持 "2026-12-10 08:30:00" 与 ISO "2026-12-10T08:30:00" 两种格式；留空表示设备按标准字段上报。
                </template>
              </el-alert>
              <el-form label-width="120px" class="stack-form" style="max-width:640px" v-loading="loading">
                <el-form-item label="字段映射 JSON">
                  <el-input v-model="fieldMap" type="textarea" :rows="4" placeholder='{"attNumber":"/userId","name":"/userName","punchTime":"/checkTime"}' />
                </el-form-item>
                <el-form-item>
                  <el-button type="primary" :loading="savingMap" @click="saveMap">保存映射</el-button>
                  <el-button @click="fieldMap = ''">清空（恢复标准字段）</el-button>
                </el-form-item>
              </el-form>
            </el-card>
      </el-tab-pane>
      <el-tab-pane label="数据保留" name="retention">
            <el-card shadow="never" style="margin-top:16px">
              <template #header>
                <span style="font-weight:600">数据保留策略</span>
              </template>
              <el-form label-width="120px" class="stack-form" style="max-width:640px" v-loading="retentionLoading">
                <el-form-item label="审计日志保留">
                  <el-input-number v-model="oplogRetentionDays" :min="0" :max="oplogRetentionMax" />
                  <span style="margin-left:10px;color:#909399;font-size:12px">
                    天（0=不清理；每日 03:40 自动清理更早记录，清理前写入汇总审计）
                  </span>
                </el-form-item>
                <el-form-item>
                  <el-button type="primary" :loading="retentionSaving" @click="saveRetention">保存保留策略</el-button>
                </el-form-item>
              </el-form>
              <div style="color:#909399;font-size:12px">
                操作审计日志只增不删会让数据库与备份持续膨胀；默认保留 730 天。清理只影响「操作审计」页的历史记录，不影响考勤数据。
              </div>
            </el-card>
      </el-tab-pane>
      <el-tab-pane label="消息提醒" name="notify">
            <el-card shadow="never" style="margin-top:16px">
              <template #header>
                <span style="font-weight:600">消息提醒（Webhook）</span>
              </template>
              <el-alert type="info" :closable="false" style="margin-bottom:12px">
                <template #title>
                  定时任务失败（数据库备份、日终汇总、审计清理等）或外部考勤同步失败时，异步推送一条 Webhook 提醒。
                  同一事件 + 标题 60 秒内自动去重；发送失败只写日志，不影响主业务。
                </template>
              </el-alert>
              <el-form label-width="120px" class="stack-form" style="max-width:760px" v-loading="notifyLoading">
                <el-form-item label="启用提醒">
                  <el-switch v-model="notify.enabled" active-text="开启" inactive-text="关闭" />
                </el-form-item>
                <el-form-item label="Webhook 类型">
                  <el-radio-group v-model="notify.type">
                    <el-radio-button label="GENERIC">通用 JSON</el-radio-button>
                    <el-radio-button label="WECOM">企业微信群机器人</el-radio-button>
                  </el-radio-group>
                  <div style="color:#909399;font-size:12px;margin-top:4px">
                    企业微信：群设置 → 群机器人 → 添加机器人 → 复制 Webhook 地址；
                    通用 JSON：向地址 POST <code>{"source":"attendance","event":"...","title":"...","content":"...","time":"..."}</code>。
                  </div>
                </el-form-item>
                <el-form-item label="Webhook 地址">
                  <el-input v-model="notify.url" maxlength="500" clearable placeholder="https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=..." />
                </el-form-item>
                <el-form-item>
                  <el-button type="primary" :loading="notifySaving" @click="saveNotify">保存提醒配置</el-button>
                  <el-button :loading="notifyTesting" @click="testNotify">发送测试消息</el-button>
                </el-form-item>
              </el-form>
            </el-card>
      </el-tab-pane>
      <el-tab-pane label="备份与恢复" name="backup">
            <el-card shadow="never" style="margin-top:16px">
              <template #header>
                <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap">
                  <span style="font-weight:600">备份与恢复</span>
                  <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap">
                    <span style="color:#909399;font-size:12px">备份目录：{{ backupDir || '-' }}</span>
                    <el-button size="small" :loading="backupLoading" @click="loadBackups">刷新</el-button>
                    <el-button size="small" type="primary" :loading="backupRunning" @click="runBackupNow">立即备份</el-button>
                  </div>
                </div>
              </template>
              <el-alert type="info" :closable="false" style="margin-bottom:10px">
                <template #title>
                  每日 02:00 自动备份（VACUUM INTO 在线备份 + 完整性校验 + SHA-256 清单 + 副本目录）。
                  「校验」重新计算 SHA-256 并执行 integrity_check；「一键恢复」会先校验备份、保留当前库，再自动重启服务在无连接状态下安全覆盖数据库（中断约 10-30 秒），全程留审计。
                </template>
              </el-alert>
              <el-alert v-if="lastRestoreInfo && lastRestoreInfo.restored" :type="lastRestoreInfo.result && lastRestoreInfo.result.startsWith('FAIL|') ? 'error' : 'success'"
                show-icon style="margin-bottom:10px" @close="dismissLastRestore">
                <template #title>
                  本次服务由数据库恢复启动：{{ lastRestoreText }}
                </template>
              </el-alert>
              <el-table :data="backups" border stripe size="small" v-loading="backupLoading">
                <el-table-column prop="name" label="备份文件" min-width="185" show-overflow-tooltip />
                <el-table-column prop="sizeText" label="大小" width="90" />
                <el-table-column prop="lastModified" label="修改时间" width="165" />
                <el-table-column label="来源" width="110">
                  <template #default="{ row }">{{ row.trigger || '-' }}</template>
                </el-table-column>
                <el-table-column label="清单" width="130">
                  <template #default="{ row }">
                    <el-tag v-if="row.inManifest && row.manifestSizeMatch && row.manifestIntegrity === 'ok'" type="success" size="small" effect="plain">清单一致</el-tag>
                    <el-tag v-else-if="row.inManifest" type="warning" size="small" effect="plain">{{ row.manifestSizeMatch ? '清单标记异常' : '大小与清单不一致' }}</el-tag>
                    <el-tag v-else type="info" size="small" effect="plain">缺少清单记录</el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="操作" width="240">
                  <template #default="{ row }">
                    <el-button size="small" link type="primary" :loading="backupActing === 'verify|' + row.name" @click="verifyBackupRow(row)">校验</el-button>
                    <el-button size="small" link type="warning" :loading="backupActing === 'restore|' + row.name" @click="restorePreflightRow(row)">恢复预检</el-button>
                    <el-button size="small" link type="danger" :disabled="restoring" @click="openRestore(row)">一键恢复</el-button>
                    <el-button size="small" link type="primary" :loading="backupActing === 'download|' + row.name" @click="downloadBackupRow(row)">下载</el-button>
                  </template>
                </el-table-column>
              </el-table>
              <div v-if="!backupLoading && !backups.length" style="color:#909399;font-size:12px;padding:10px 0">
                备份目录暂无备份文件，可点击「立即备份」生成第一份。
              </div>

              <el-dialog v-model="backupDialogVisible" :title="backupDialogTitle" width="720px">
                <template v-if="backupVerifyResult">
                  <el-alert :type="backupVerifyResult.ok ? 'success' : 'error'" :closable="false" show-icon
                    :title="backupVerifyResult.message" style="margin-bottom:12px" />
                  <el-descriptions :column="1" border size="small">
                    <el-descriptions-item label="备份文件">{{ backupVerifyResult.name }}</el-descriptions-item>
                    <el-descriptions-item label="文件大小">{{ backupVerifyResult.sizeText }}（{{ backupVerifyResult.size }} 字节）</el-descriptions-item>
                    <el-descriptions-item label="完整性校验">
                      <el-tag :type="backupVerifyResult.integrityOk ? 'success' : 'danger'" size="small" effect="plain">
                        {{ backupVerifyResult.integrityOk ? 'integrity_check = ok' : '未通过' }}
                      </el-tag>
                    </el-descriptions-item>
                    <el-descriptions-item label="SHA-256">{{ backupVerifyResult.sha256 || '-' }}</el-descriptions-item>
                    <el-descriptions-item label="清单期望 SHA-256">{{ backupVerifyResult.expectedSha256 || '（清单缺失或未记录）' }}</el-descriptions-item>
                    <el-descriptions-item label="服务器路径">{{ backupVerifyResult.path }}</el-descriptions-item>
                  </el-descriptions>
                </template>
                <template v-if="backupGuide">
                  <div style="font-weight:600;margin:14px 0 6px">停服恢复步骤</div>
                  <ol style="font-size:13px;line-height:1.9;padding-left:20px;margin:0">
                    <li v-for="(s, i) in backupGuide.steps" :key="i">{{ s }}</li>
                  </ol>
                  <div style="margin-top:8px;font-size:12px;color:#909399">Windows 部署包恢复命令：</div>
                  <el-input :model-value="backupGuide.command" type="textarea" :rows="2" readonly style="margin-top:4px" />
                </template>
                <template #footer>
                  <el-button @click="backupDialogVisible = false">关闭</el-button>
                </template>
              </el-dialog>

              <!-- 一键恢复确认 -->
              <el-dialog v-model="restoreDialogVisible" title="一键恢复数据库" width="520px" :close-on-click-modal="false">
                <el-alert type="error" :closable="false" show-icon style="margin-bottom:14px"
                  title="警告：当前数据库将被备份文件完全覆盖，恢复点之后的考勤数据会丢失！" />
                <div style="font-size:13px;line-height:1.8">
                  即将用备份 <b>{{ restoreTarget && restoreTarget.name }}</b> 恢复数据库。
                  系统会先保留当前库副本，再自动重启服务完成恢复（中断约 10-30 秒），并写入审计日志。
                </div>
                <div style="margin-top:14px">
                  <el-checkbox v-model="restoreConfirmed">我已了解：当前数据将被覆盖，恢复后需核对考勤记录</el-checkbox>
                </div>
                <template #footer>
                  <el-button @click="restoreDialogVisible = false" :disabled="restoring">取消</el-button>
                  <el-button type="danger" :loading="restoring" :disabled="!restoreConfirmed" @click="doRestore">确认恢复并重启</el-button>
                </template>
              </el-dialog>

              <!-- 恢复进行中遮罩 -->
              <el-dialog v-model="restoreProgressVisible" title="正在恢复数据库" width="440px" :show-close="false" :close-on-click-modal="false" :close-on-press-escape="false">
                <div style="text-align:center;padding:10px 0">
                  <el-icon class="is-loading" :size="28" style="color:#409eff"><Loading /></el-icon>
                  <div style="margin-top:12px;font-size:13px;line-height:1.8">
                    {{ restoreProgress }}<br>
                    <span style="color:#909399;font-size:12px">恢复期间页面会断开，请等待服务自动重启后重新登录。</span>
                  </div>
                </div>
              </el-dialog>
            </el-card>
      </el-tab-pane>
      <el-tab-pane label="任务健康" name="tasks">
            <el-card shadow="never" style="margin-top:16px">
              <template #header>
                <span style="font-weight:600">后台任务健康</span>
                <el-button size="small" style="float:right" :loading="taskLoading" @click="loadTasks">刷新</el-button>
              </template>
              <el-alert type="info" :closable="false" style="margin-bottom:12px">
                <template #title>
                  记录定时任务最近执行结果（保留最近 30 天）。日终汇总、数据库备份、审计日志清理失败会写入操作审计并标红；
                  「超计划时间未执行」表示超过计划周期没有新的执行记录（例如 00:05 时服务未启动）；日终汇总会在启动时自动补算缺失日期。
                </template>
              </el-alert>
              <el-table :data="tasks" size="small" v-loading="taskLoading" style="width:100%">
                <el-table-column label="任务" min-width="130">
                  <template #default="{ row }">
                    <div>{{ row.name }}</div>
                    <div style="color:#909399;font-size:12px">{{ row.schedule }}</div>
                  </template>
                </el-table-column>
                <el-table-column label="最近执行" min-width="175">
                  <template #default="{ row }">
                    <template v-if="row.lastTime">
                      <el-tag :type="row.lastStatus === 'SUCCESS' ? 'success' : (row.lastStatus === 'FAILED' ? 'danger' : 'info')"
                        size="small" effect="plain">
                        {{ row.lastStatus === 'SUCCESS' ? '成功' : (row.lastStatus === 'FAILED' ? '失败' : '已跳过') }}
                      </el-tag>
                      <span style="margin-left:6px">{{ row.lastTime }}</span>
                    </template>
                    <span v-else style="color:#909399">尚无执行记录</span>
                  </template>
                </el-table-column>
                <el-table-column label="状态" min-width="150">
                  <template #default="{ row }">
                    <el-tag v-if="row.failStreak > 0" type="danger" size="small">连续失败 {{ row.failStreak }} 次</el-tag>
                    <el-tag v-else-if="row.stale" type="warning" size="small">超计划时间未执行</el-tag>
                    <el-tag v-else-if="!row.lastStatus" type="info" size="small">未运行</el-tag>
                    <el-tag v-else type="success" size="small">正常</el-tag>
                    <div v-if="row.note" style="color:#909399;font-size:12px;margin-top:2px">{{ row.note }}</div>
                  </template>
                </el-table-column>
                <el-table-column label="最近成功" min-width="150">
                  <template #default="{ row }">{{ row.lastSuccessTime || '—' }}</template>
                </el-table-column>
                <el-table-column prop="lastMessage" label="最近结果" min-width="220" show-overflow-tooltip />
              </el-table>
              <div style="color:#909399;font-size:12px;margin-top:10px">服务器时间：{{ taskServerTime || '—' }}</div>
            </el-card>
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import api from '../api'
import { LOGO_MAX_BYTES, LOGO_MIME_WHITELIST, removeLogoBackground, setCachedLogo } from '../utils/branding'

// 分区标签：默认基础信息；切换时刷新对应分区最新状态
const activeSysTab = ref('basic')
const onSysTabChange = (name) => {
  if (name === 'basic') load()
  else if (name === 'retention') loadRetention()
  else if (name === 'notify') loadNotify()
  else if (name === 'backup') { loadBackups(); loadLastRestore() }
  else if (name === 'tasks') loadTasks()
}

const loading = ref(false)
const saving = ref(false)
const savingMap = ref(false)
const systemName = ref('')
const copyright = ref('')
// 系统 LOGO：选择图片后自动去白底转透明 PNG 并本地预览，随「保存」一起提交；移除后传空串清除
const logo = ref('')
const logoInput = ref(null)
const pickLogo = () => logoInput.value && logoInput.value.click()
const clearLogo = () => { logo.value = '' }
const onLogoPicked = (e) => {
  const file = e.target.files && e.target.files[0]
  e.target.value = ''
  if (!file) return
  if (!LOGO_MIME_WHITELIST.includes(file.type)) {
    ElMessage.warning('LOGO 仅支持 PNG / JPEG / WebP 格式'); return
  }
  if (file.size > LOGO_MAX_BYTES) {
    ElMessage.warning('LOGO 图片不能超过 200 KB'); return
  }
  const reader = new FileReader()
  reader.onload = async () => {
    const raw = String(reader.result || '')
    logo.value = await removeLogoBackground(raw)
  }
  reader.readAsDataURL(file)
}
// 版权初始值与是否为自定义：未改动且非自定义时保存回空串，保持「默认文案跟随系统名称/年份」
const copyrightInitial = ref('')
const copyrightCustom = ref(false)
// 打卡时刻按需查看开关（默认关闭）：随「保存」一起提交，见后端 record.punch.time.visible
const punchTimeVisible = ref(false)
const fieldMap = ref('')
const load = async () => {
  loading.value = true
  try {
    const s = await api.config.getSystem()
    systemName.value = s.systemName || ''
    copyright.value = s.copyright || ''
    copyrightInitial.value = s.copyright || ''
    copyrightCustom.value = !!s.copyrightCustom
    logo.value = s.logo || ''
    punchTimeVisible.value = !!s.punchTimeVisible
    fieldMap.value = (await api.config.getWebhookMap()).fieldMap || ''
  } catch (e) { /* 拦截器已提示 */ }
  finally { loading.value = false }
  loadNotify()
  loadBackups()
}

const save = async () => {
  if (!systemName.value.trim()) { ElMessage.warning('系统名称不能为空'); return }
  saving.value = true
  try {
    const cp = copyright.value.trim()
    const payload = { systemName: systemName.value.trim(), logo: logo.value.trim() }
    // 未改动时保留「默认/自定义」语义：默认态继续跟随系统名称自动生成
    payload.copyright = (cp === copyrightInitial.value && !copyrightCustom.value) ? '' : cp
    // 打卡时刻按需查看开关：按字符串 true/false 提交（后端只认 true/false/1/0）
    payload.punchTimeVisible = punchTimeVisible.value ? 'true' : 'false'
    const res = await api.config.saveSystem(payload)
    const savedName = (res && res.systemName) || systemName.value.trim()
    const savedCp = (res && res.copyright) || ''
    const savedLogo = (res && res.logo) || ''
    systemName.value = savedName
    copyright.value = savedCp
    copyrightInitial.value = savedCp
    copyrightCustom.value = !!(res && res.copyrightCustom)
    logo.value = savedLogo
    // 以后端返回值为准回填开关（避免前端状态与落库值不一致）
    if (res && typeof res.punchTimeVisible === 'boolean') punchTimeVisible.value = res.punchTimeVisible
    localStorage.setItem('att_system_name', savedName)
    localStorage.setItem('att_copyright', savedCp)
    setCachedLogo(savedLogo)
    document.title = savedName
    // 通知布局（页脚/标题/LOGO/favicon）即时刷新，无需整页刷新
    window.dispatchEvent(new Event('att-config-updated'))
    ElMessage.success('已保存，标题、LOGO 与页脚将即时生效')
  } catch (e) { /* 拦截器已提示 */ }
  finally { saving.value = false }
}

const saveMap = async () => {
  const v = fieldMap.value.trim()
  savingMap.value = true
  try {
    await api.config.saveWebhookMap({ fieldMap: v })
    ElMessage.success(v ? '字段映射已保存' : '已清空字段映射')
  } catch (e) { /* 拦截器已提示 */ }
  finally { savingMap.value = false }
}

// ===== 数据保留策略（操作审计日志保留天数） =====
const retentionLoading = ref(false)
const retentionSaving = ref(false)
const oplogRetentionDays = ref(730)
const oplogRetentionMax = ref(3650)

const applyRetention = (d) => {
  const x = d || {}
  oplogRetentionDays.value = x.oplogRetentionDays != null ? x.oplogRetentionDays : 730
  oplogRetentionMax.value = x.oplogRetentionMax != null ? x.oplogRetentionMax : 3650
}

const loadRetention = async () => {
  retentionLoading.value = true
  try {
    applyRetention(await api.config.getRetention())
  } catch (e) { /* 拦截器已提示 */ }
  finally { retentionLoading.value = false }
}

const saveRetention = async () => {
  if (oplogRetentionDays.value == null || oplogRetentionDays.value < 0) {
    ElMessage.warning('请填写 0 或正整数天数')
    return
  }
  retentionSaving.value = true
  try {
    applyRetention(await api.config.saveRetention({ oplogRetentionDays: oplogRetentionDays.value }))
    ElMessage.success('保留策略已保存，将在每日 03:40 自动清理')
  } catch (e) { /* 拦截器已提示 */ }
  finally { retentionSaving.value = false }
}

// ===== 消息提醒（Webhook） =====
const notifyLoading = ref(false)
const notifySaving = ref(false)
const notifyTesting = ref(false)
const notify = reactive({ enabled: false, type: 'GENERIC', url: '', urlSet: false })
const applyNotify = (d) => {
  const x = d || {}
  notify.enabled = !!x.enabled
  notify.type = x.type === 'WECOM' ? 'WECOM' : 'GENERIC'
  notify.url = x.url || ''
  notify.urlSet = !!x.urlSet
}
const loadNotify = async () => {
  notifyLoading.value = true
  try { applyNotify(await api.config.getNotify()) }
  catch (e) { /* 拦截器已提示 */ }
  finally { notifyLoading.value = false }
}
const saveNotify = async () => {
  if (notify.enabled && !(notify.url || '').trim()) {
    ElMessage.warning('启用消息提醒前请填写 Webhook 地址')
    return
  }
  notifySaving.value = true
  try {
    applyNotify(await api.config.saveNotify({
      enabled: notify.enabled,
      type: notify.type,
      url: (notify.url || '').trim()
    }))
    ElMessage.success('提醒配置已保存')
  } catch (e) { /* 拦截器已提示 */ }
  finally { notifySaving.value = false }
}
const testNotify = async () => {
  if (!(notify.url || '').trim()) {
    ElMessage.warning('请先填写 Webhook 地址')
    return
  }
  notifyTesting.value = true
  try {
    const r = await api.config.testNotify({ type: notify.type, url: (notify.url || '').trim() })
    if (r && r.ok) ElMessage.success(r.message || '测试消息发送成功')
    else ElMessage.error((r && r.message) || '测试消息发送失败')
  } catch (e) { /* 拦截器已提示 */ }
  finally { notifyTesting.value = false }
}

// ===== 备份与恢复 =====
const backupLoading = ref(false)
const backupRunning = ref(false)
const backups = ref([])
const backupDir = ref('')
const backupActing = ref('')
const backupDialogVisible = ref(false)
const backupDialogTitle = ref('备份详情')
const backupVerifyResult = ref(null)
const backupGuide = ref(null)
// 一键恢复
const restoreDialogVisible = ref(false)
const restoreTarget = ref(null)
const restoreConfirmed = ref(false)
const restoring = ref(false)
const restoreProgressVisible = ref(false)
const restoreProgress = ref('')
const lastRestoreInfo = ref(null)
const lastRestoreText = computed(() => {
  const r = lastRestoreInfo.value && lastRestoreInfo.value.result
  if (!r) return ''
  const f = r.split('|')
  if (f[0] === 'FAIL') return `恢复失败：${f[3] || '未知原因'}`
  return `已从备份 ${f[1] || '-'} 恢复（发起人 ${f[2] || '-'}，备份时间 ${f[3] || '-'}）`
})
const loadLastRestore = async () => {
  try { lastRestoreInfo.value = await api.config.lastRestore() } catch (e) { /* 静默 */ }
}
const dismissLastRestore = async () => {
  lastRestoreInfo.value = null
  try { await api.config.clearLastRestore() } catch (e) { /* 静默 */ }
}
const openRestore = (row) => {
  restoreTarget.value = row
  restoreConfirmed.value = false
  restoreDialogVisible.value = true
}
const doRestore = async () => {
  if (!restoreConfirmed.value || !restoreTarget.value) return
  // 记录恢复前的进程启动指纹：只有 startedAt 变化（确实重启过）才算恢复完成，
  // 避免后端延迟退出前旧进程仍返回 ready 导致误判。
  let oldStartedAt = ''
  try {
    const lr = await fetch('/api/health/live', { cache: 'no-store' })
    if (lr.ok) oldStartedAt = ((await lr.json()).data || {}).startedAt || ''
  } catch (e) { /* 取不到就放宽为只看恢复结果 */ }
  restoring.value = true
  restoreDialogVisible.value = false
  restoreProgressVisible.value = true
  restoreProgress.value = '正在校验备份并写入恢复标记…'
  try {
    await api.config.restoreBackup(restoreTarget.value.name)
    restoreProgress.value = '恢复标记已写入，服务正在重启并执行恢复…'
  } catch (e) {
    // 后端可能在退出前已返回；若确实失败则提示并关闭遮罩
    restoreProgressVisible.value = false
    restoring.value = false
    ElMessage.error((e && e.response && e.response.data && e.response.data.msg) || '恢复请求失败，请查看审计与后台日志')
    return
  }
  // 轮询：服务确实重启（startedAt 变化）且恢复结果出现，才算完成。
  let waited = 0
  const tick = async () => {
    waited += 2
    restoreProgress.value = `等待服务重启并恢复数据…（已等待 ${waited} 秒）`
    try {
      const lr = await fetch('/api/health/live', { cache: 'no-store' })
      if (lr.ok) {
        const live = await lr.json()
        const startedAt = ((live && live.data) || {}).startedAt || ''
        const restarted = oldStartedAt ? (startedAt && startedAt !== oldStartedAt) : true
        if (restarted) {
          const h = await fetch('/api/health/ready', { cache: 'no-store' })
          if (h.ok) {
            await loadLastRestore()
            const info = lastRestoreInfo.value
            if (info && info.restored) {
              restoreProgressVisible.value = false
              restoring.value = false
              const failed = info.result && info.result.startsWith('FAIL|')
              if (failed) ElMessage.error('数据库恢复未成功，请查看备份页提示与审计日志')
              else ElMessage.success('数据库恢复完成，服务已重启。请核对考勤记录。')
              loadBackups()
              return
            }
          }
        }
      }
    } catch (e) { /* 服务未就绪，继续等 */ }
    if (waited < 180) setTimeout(tick, 2000)
    else {
      restoreProgressVisible.value = false
      restoring.value = false
      ElMessage.warning('等待超时，请手动刷新页面确认服务是否已恢复')
    }
  }
  setTimeout(tick, 3000)
}

const loadBackups = async () => {
  backupLoading.value = true
  try {
    const r = await api.config.getBackups()
    backups.value = (r && r.backups) || []
    backupDir.value = (r && r.dir) || ''
  } catch (e) { /* 拦截器已提示 */ }
  finally { backupLoading.value = false }
}
const runBackupNow = async () => {
  backupRunning.value = true
  try {
    const r = await api.config.runBackup()
    if (r && r.ok) ElMessage.success(r.message || '备份完成')
    else ElMessage.error((r && r.message) || '备份失败')
    if (r && r.backups) backups.value = r.backups
  } catch (e) { /* 拦截器已提示 */ }
  finally { backupRunning.value = false }
}
const verifyBackupRow = async (row) => {
  backupActing.value = 'verify|' + row.name
  try {
    const r = await api.config.verifyBackup(row.name)
    backupVerifyResult.value = r
    backupGuide.value = null
    backupDialogTitle.value = '备份校验：' + row.name
    backupDialogVisible.value = true
  } catch (e) { /* 拦截器已提示 */ }
  finally { backupActing.value = '' }
}
const restorePreflightRow = async (row) => {
  try {
    await ElMessageBox.confirm(
      `恢复预检会校验备份「${row.name}」的完整性与 SHA-256，并给出停服恢复步骤；不会修改当前数据库。是否继续？`,
      '恢复预检', { type: 'warning', confirmButtonText: '开始预检', cancelButtonText: '取消' }
    )
  } catch (e) { return }
  backupActing.value = 'restore|' + row.name
  try {
    const r = await api.config.restorePreflight(row.name)
    backupVerifyResult.value = r.verified
    backupGuide.value = r
    backupDialogTitle.value = '恢复预检：' + row.name
    backupDialogVisible.value = true
  } catch (e) { /* 拦截器已提示 */ }
  finally { backupActing.value = '' }
}
const downloadBackupRow = async (row) => {
  backupActing.value = 'download|' + row.name
  try {
    const blob = await api.config.downloadBackup(row.name)
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = row.name
    document.body.appendChild(a)
    a.click()
    a.remove()
    URL.revokeObjectURL(url)
  } catch (e) { /* 拦截器已提示 */ }
  finally { backupActing.value = '' }
}

// ===== 后台任务健康 =====
const taskLoading = ref(false)
const tasks = ref([])
const taskServerTime = ref('')

const loadTasks = async () => {
  taskLoading.value = true
  try {
    const r = (await api.config.getTaskStatus()) || {}
    tasks.value = r.tasks || []
    taskServerTime.value = r.serverTime || ''
  } catch (e) { /* 拦截器已提示 */ }
  finally { taskLoading.value = false }
}

onMounted(() => {
  load()
  loadRetention()
  loadTasks()
})
</script>

<style scoped>
.section-tabs :deep(.el-tabs__content) { padding-top: 14px; }
.section-tabs :deep(.el-tab-pane > .el-card:first-child) { margin-top: 0 !important; }
.logo-setting { display: flex; align-items: flex-start; gap: 14px; }
.logo-preview {
  width: 64px; height: 64px; flex: none;
  border: 1px dashed var(--el-border-color); border-radius: 8px;
  display: flex; align-items: center; justify-content: center;
  background: var(--el-fill-color-lighter);
}
.logo-preview img { max-width: 100%; max-height: 100%; object-fit: contain; }
.logo-preview--empty { color: var(--el-text-color-placeholder); font-size: 12px; }
</style>

