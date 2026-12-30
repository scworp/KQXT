<template>
  <el-card shadow="never">
    <el-alert v-if="overview.uncoveredCount > 0" type="error" :closable="false" style="margin-bottom:12px"
      :title="'有 ' + overview.uncoveredCount + ' 人的考勤没有任何规则覆盖，这些人的每一天都会判为缺卡'">
      <div style="font-size:12px;line-height:1.7">
        规则缺失不会在考勤记录页显示成「规则问题」，只会表现为「这个人一直缺卡」，很难联想到原因。
        <el-link type="primary" style="font-size:12px;vertical-align:baseline" @click="showUncovered">查看名单</el-link>
        ，或新建一条全局规则兜底。
      </div>
    </el-alert>

    <el-alert v-if="overview.uncoveredCount === 0 && overview.totalPersons > 0" type="success" :closable="false"
      style="margin-bottom:12px;font-size:12px"
      :title="'当前 ' + overview.totalPersons + ' 名在职人员全部有规则覆盖'" />

    <el-alert type="warning" :closable="false" style="margin-bottom:16px;font-size:12px"
      title="修改时段会立即重判历史">
      <div style="font-size:12px;line-height:1.7">
        系统实时计算，不保存历史判定结果。调整签到/签退时段后，该规则范围内<b>所有历史日期</b>的迟到、缺卡状态都会按新时段重新判定。
        保存前会先算出「近 30 个工作日有多少条判定会变化」，确认后再落库。要保留旧口径，用「复制」新建一条规则挂到新范围。
      </div>
    </el-alert>

    <div class="filter-bar" style="margin-bottom:16px;display:flex;gap:8px;align-items:center;flex-wrap:wrap">
      <el-button v-perm="'rule.edit'" type="success" @click="openDialog()">新增规则</el-button>
      <el-button v-perm="'rule.view'" type="primary" plain @click="$router.push('/rule/sandbox')">规则沙盘试算</el-button>
      <el-button v-perm="'rule.edit'" @click="openDialog(null, 'GLOBAL')">新建全局兜底规则</el-button>
      <span style="font-size:12px;color:var(--el-text-color-secondary);margin-left:4px">
        优先级：单人规则 &gt; 部门规则 &gt; 全局规则
      </span>
    </div>

    <el-table :data="tableData" border stripe size="small" v-loading="loading">
      <el-table-column label="规则名称" min-width="160">
        <template #default="{row}">
          <div>{{ row.ruleName }}</div>
          <div v-if="row.effectiveFrom || row.effectiveTo" style="font-size:11px;color:var(--el-text-color-secondary)">
            生效 {{ row.effectiveFrom ? row.effectiveFrom.slice(0, 10) : '不限' }} ~ {{ row.effectiveTo ? row.effectiveTo.slice(0, 10) : '不限' }}
          </div>
        </template>
      </el-table-column>
      <el-table-column label="适用范围" min-width="170">
        <template #default="{row}">
          <el-tag size="small" :type="scopeTagType(row.scopeType)" style="margin-right:6px">{{ scopeTypeText(row.scopeType) }}</el-tag>
          <template v-if="row.scopeType !== 'GLOBAL'">
            <el-tag v-for="v in scopeValues(row)" :key="v" size="small" type="info" effect="plain"
              style="margin:0 4px 2px 0">{{ v }}</el-tag>
            <span v-if="scopeValues(row).length > 4" style="font-size:12px;color:var(--el-text-color-secondary)">
              等 {{ scopeValues(row).length }} 项
            </span>
          </template>
          <span v-else style="font-size:12px;color:var(--el-text-color-secondary)">未被专属规则覆盖的人员</span>
        </template>
      </el-table-column>
      <el-table-column label="时段" min-width="240">
        <template #default="{row}">
          <div v-for="p in visiblePeriods(row)" :key="p.periodNo" class="period-line">
            <span class="period-name">{{ p.periodName || ('时段' + p.periodNo) }}</span>
            <span v-if="p.noJudge === 1" class="period-muted">免打卡</span>
            <template v-else>
              <span v-if="p.inStart && p.inEnd">签到 {{ hhmm(p.inStart) }}–{{ hhmm(p.inEnd) }}</span>
              <span v-if="p.outStart && p.outEnd" class="period-gap">签退 {{ hhmm(p.outStart) }}–{{ hhmm(p.outEnd) }}</span>
              <span v-if="!p.inStart && !p.outStart" class="period-muted">未配置时间窗</span>
            </template>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="覆盖" width="110" align="center">
        <template #default="{row}">
          <el-tooltip v-if="row.coverage" placement="top"
            :content="'直接范围 ' + row.coverage.effectiveCount + ' 人'
              + (row.coverage.shadowedCount ? '；另有 ' + row.coverage.shadowedCount
                + ' 人落在范围内但被更高优先级的单人/部门规则接管' : '')">
            <span :style="row.coverage.effectiveCount === 0 ? 'color:var(--el-color-danger)' : ''">
              {{ row.coverage.effectiveCount }} 人
              <span v-if="row.coverage.shadowedCount" style="color:var(--el-text-color-secondary);font-size:11px">
                (+{{ row.coverage.shadowedCount }})
              </span>
            </span>
          </el-tooltip>
          <span v-else style="color:var(--el-text-color-secondary)">—</span>
        </template>
      </el-table-column>
      <el-table-column label="状态" width="90" align="center">
        <template #default="{row}">
          <el-switch :model-value="row.enabled === 1" size="small"
            :disabled="!canEdit" @change="v => toggleEnabled(row, v)" />
        </template>
      </el-table-column>
      <el-table-column label="操作" width="170" fixed="right">
        <template #default="{row}">
          <el-button size="small" @click="openDialog(row)">编辑</el-button>
          <el-button v-perm="'rule.edit'" size="small" @click="copyRule(row)">复制</el-button>
          <el-button v-perm="'rule.edit'" size="small" type="danger" @click="del(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="dialogVisible" :title="dialogTitle" width="min(880px, 96vw)" top="5vh" :close-on-click-modal="false">
      <el-form :model="form.rule" label-width="92px" label-position="right">
        <el-row :gutter="12">
          <el-col :xs="24" :sm="16">
            <el-form-item label="规则名称" required>
              <el-input v-model="form.rule.ruleName" maxlength="60" show-word-limit
                placeholder="如：大厅标准班、窗口延时服务班" />
            </el-form-item>
          </el-col>
          <el-col :xs="24" :sm="8">
            <el-form-item label-width="0">
              <el-button link type="primary" size="small" @click="applySuggestedName">用时间自动命名</el-button>
            </el-form-item>
          </el-col>
        </el-row>

        <el-form-item label="适用范围">
          <el-radio-group v-model="form.rule.scopeType" @change="onScopeTypeChange">
            <el-radio-button value="GLOBAL">全局（兜底）</el-radio-button>
            <el-radio-button value="DEPT">按部门</el-radio-button>
            <el-radio-button value="PERSON">按人员</el-radio-button>
          </el-radio-group>
        </el-form-item>

        <el-form-item v-if="form.rule.scopeType === 'DEPT'" label="选择部门" required>
          <el-select v-model="deptValues" multiple filterable clearable collapse-tags collapse-tags-tooltip
            placeholder="可多选，部门改名后规则会自动跟随" style="width:100%">
            <el-option v-for="d in departments" :key="d" :label="d" :value="d" />
          </el-select>
          <div class="field-hint">人员调动部门后自动适用新部门规则；部门改名时规则会同步改名，不会失配。</div>
        </el-form-item>

        <el-form-item v-if="form.rule.scopeType === 'PERSON'" label="选择人员" required>
          <el-select v-model="personValues" multiple filterable remote reserve-keyword clearable
            collapse-tags collapse-tags-tooltip :remote-method="searchPersons" :loading="personLoading"
            placeholder="输入姓名或考勤号搜索，可多选" style="width:100%">
            <el-option v-for="o in personOptions" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
          <div class="field-hint">单人规则的优先级最高，会覆盖该人所属部门的规则。</div>
        </el-form-item>

        <el-form-item v-if="form.rule.scopeType === 'GLOBAL'" label=" ">
          <div class="field-hint" style="margin-top:0">
            全局规则是所有未被单人/部门规则覆盖的人员的兜底，建议始终保留一条启用的全局规则。
          </div>
        </el-form-item>

        <el-form-item label="生效日期">
          <el-date-picker v-model="form.rule.effectiveFrom" type="date" value-format="YYYY-MM-DD"
            placeholder="不限" style="width:150px" />
          <span style="margin:0 8px;font-size:12px">至</span>
          <el-date-picker v-model="form.rule.effectiveTo" type="date" value-format="YYYY-MM-DD"
            placeholder="不限" style="width:150px" />
          <div class="field-hint">
            用于夏季/冬季两套作息并存：<b>新建</b>一条同范围规则并填生效开始日期，旧规则填结束日期即可。
            历史日期按当天命中的版本判定，不会因换季而篡改历史。
          </div>
        </el-form-item>
      </el-form>

      <el-divider content-position="left">时段配置</el-divider>
      <div v-for="(p, i) in form.periods" :key="i" class="period-card">
        <div class="period-card-head">
          <el-input v-model="p.periodName" placeholder="时段名，如 上午" size="small" style="width:150px" />
          <el-switch v-model="p.noJudge" :active-value="1" :inactive-value="0" size="small"
            active-text="免打卡（不判迟到）" style="margin-left:8px" />
          <div style="flex:1"></div>
          <el-button v-if="form.periods.length > 1" type="danger" size="small" link
            @click="form.periods.splice(i, 1)">删除时段</el-button>
        </div>
        <el-row :gutter="8" style="margin-top:8px">
          <el-col :xs="12" :sm="6">
            <div class="field-label">最早上班打卡</div>
            <el-time-picker v-model="p.inStart" format="HH:mm" value-format="HH:mm:ss" size="small"
              placeholder="不限" style="width:100%" :disabled="p.noJudge === 1" />
          </el-col>
          <el-col :xs="12" :sm="6">
            <div class="field-label">最晚上班打卡（迟到线）</div>
            <el-time-picker v-model="p.inEnd" format="HH:mm" value-format="HH:mm:ss" size="small"
              placeholder="不判定" style="width:100%" :disabled="p.noJudge === 1" />
          </el-col>
          <el-col :xs="12" :sm="6">
            <div class="field-label">最早下班打卡</div>
            <el-time-picker v-model="p.outStart" format="HH:mm" value-format="HH:mm:ss" size="small"
              placeholder="不判定" style="width:100%" :disabled="p.noJudge === 1" />
          </el-col>
          <el-col :xs="12" :sm="6">
            <div class="field-label">最晚下班打卡</div>
            <el-time-picker v-model="p.outEnd" format="HH:mm" value-format="HH:mm:ss" size="small"
              placeholder="不限" style="width:100%" :disabled="p.noJudge === 1" />
          </el-col>
        </el-row>
        <div class="field-hint" style="margin-top:6px">
          只判定上班的时段，把两个「下班」留空即可（例如上午只要求到岗签到）。
        </div>
      </div>
      <el-button size="small" style="margin-bottom:8px" @click="addPeriod">+ 添加时段</el-button>
      <div class="field-hint">当前判定模型支持最多 2 个时段（上午/下午）。</div>

      <el-divider content-position="left">缓冲与容错参数</el-divider>
      <div class="field-hint" style="margin-bottom:10px">
        缓冲时间等参数对所有时段生效，已按常见场景设好默认值，只有设备时钟偏差、单位有特殊宽限制度时才需要调整。
      </div>
      <el-row :gutter="12">
        <el-col :xs="24" :sm="8">
          <div class="field-label">迟到宽限（分钟）</div>
          <el-input-number v-model="lateGraceInput" :min="0" :max="240" :step="5" size="small"
            controls-position="right" style="width:100%" placeholder="0" />
          <div class="field-hint">例：截止 09:00、宽限 5 分钟，则 09:05 前不算迟到。</div>
        </el-col>
        <el-col :xs="24" :sm="8">
          <div class="field-label">超时打卡仍算上班的上限</div>
          <el-select v-model="lateMatchInput" size="small" clearable placeholder="120 分钟（默认）" style="width:100%">
            <el-option v-for="m in lateMatchOptions" :key="m" :label="m + ' 分钟'" :value="m" />
          </el-select>
          <div class="field-hint">例：填 120 表示截止 09:00 后、11:00 前的打卡仍算上班打卡（判迟到）；超过则不再计入，防止中午打卡被算成上午迟到。</div>
        </el-col>
        <el-col :xs="24" :sm="8">
          <div class="field-label">早于此时间视为设备脏数据</div>
          <el-time-picker :model-value="earliestText" format="HH:mm" value-format="HH:mm" size="small"
            style="width:100%" placeholder="04:00（默认）"
            @update:model-value="v => setEarliest(v)" />
          <div class="field-hint">默认 04:00。早于该时刻的打卡不参与判定，用于拦截设备时钟错乱。</div>
        </el-col>
      </el-row>

      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="uncoveredVisible" title="没有规则覆盖的人员" width="min(720px, 96vw)">
      <el-alert type="error" :closable="false" style="margin-bottom:12px;font-size:12px"
        title="以下人员查不到任何生效规则，其考勤会全部判为缺卡。请新建一条全局规则兜底，或为其部门/本人建规则。" />
      <el-table :data="overview.uncovered" size="small" border max-height="420">
        <el-table-column prop="personName" label="姓名" width="120" />
        <el-table-column prop="attNumber" label="考勤号" width="140" />
        <el-table-column prop="department" label="部门" />
      </el-table>
    </el-dialog>
  </el-card>

  <el-card shadow="never" style="margin-top:16px">
    <template #header>
      <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap">
        <span style="font-weight:600">规则与异常智能建议</span>
        <div style="display:flex;align-items:center;gap:8px">
          <el-select v-model="suggestDays" size="small" style="width:120px" @change="loadSuggestions">
            <el-option :value="30" label="最近 30 天" />
            <el-option :value="90" label="最近 90 天" />
            <el-option :value="180" label="最近 180 天" />
          </el-select>
          <el-button size="small" :loading="suggestLoading" @click="loadSuggestions">刷新</el-button>
        </div>
      </div>
    </template>
    <template v-if="suggestData">
      <div style="font-size:12px;color:var(--el-text-color-secondary);line-height:1.7;margin-bottom:8px">
        统计区间 {{ suggestData.fromDate }} ~ {{ suggestData.toDate }}，共 {{ suggestData.totalRecords }} 条打卡；
        参照默认规则时段：上午签到截止 {{ suggestData.rule.inEnd }}，下午签退开始 {{ suggestData.rule.outStart }}。
        仅基于历史分布给出核查建议，不自动修改规则。
      </div>
      <el-alert v-for="(s, i) in suggestData.suggestions" :key="i" :type="suggestLevelType(s.level)"
        :closable="false" show-icon style="margin-bottom:8px" :title="s.title">
        <div style="font-size:12px;line-height:1.8">
          {{ s.detail }}<br>
          <span style="color:var(--el-text-color-secondary)">建议动作：{{ s.action }}</span>
        </div>
      </el-alert>
    </template>
    <div v-else style="color:#909399;font-size:12px;padding:8px 0">正在加载建议…</div>
  </el-card>
</template>

<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import api from '../api'
import { hasPerm } from '../utils/perm'

const canEdit = (() => {
  try {
    const u = JSON.parse(localStorage.getItem('att_user') || '{}')
    if (u.role === 'ADMIN') return true
    return Array.isArray(u.perms) && u.perms.includes('rule.edit')
  } catch (e) { return false }
})()

const loading = ref(false)
const saving = ref(false)
const tableData = ref([])
const departments = ref([])
const overview = ref({ totalPersons: 0, coveredPersons: 0, uncoveredCount: 0, uncovered: [], rules: [] })
const uncoveredVisible = ref(false)

const dialogVisible = ref(false)
const deptValues = ref([])
const personValues = ref([])
const personOptions = ref([])
const personLoading = ref(false)
const lateGraceInput = ref(null)
const lateMatchInput = ref(null)

const lateMatchOptions = [30, 60, 90, 120, 180, 240, 360]

const form = reactive({
  rule: {
    id: null, ruleName: '', scopeType: 'GLOBAL', scopeValue: '', enabled: 1, version: null,
    effectiveFrom: null, effectiveTo: null
  },
  periods: []
})

const dialogTitle = computed(() => (form.rule.id ? '编辑规则' : '新增规则'))

// ============ 展示辅助 ============

const scopeTypeText = (t) => ({ GLOBAL: '全局', DEPT: '部门', PERSON: '单人' }[t] || t)
const scopeTagType = (t) => ({ GLOBAL: '', DEPT: 'success', PERSON: 'warning' }[t] || 'info')

const scopeValues = (row) => {
  if (!row.scopeValue) return []
  return String(row.scopeValue).split(/[,，;；]/).map(s => s.trim()).filter(Boolean)
}

const hhmm = (v) => {
  if (!v) return ''
  const s = String(v)
  return s.length >= 5 ? s.slice(0, 5) : s
}

const visiblePeriods = (row) => (row.periods || []).slice(0, 2)

const minutesToText = (m) => {
  const v = (m === null || m === undefined || m < 0) ? 240 : m
  return String(Math.floor(v / 60)).padStart(2, '0') + ':' + String(v % 60).padStart(2, '0')
}

const earliestText = computed(() => {
  const p = form.periods[0]
  return p ? minutesToText(p.earliestPunch) : '04:00'
})

const setEarliest = (v) => {
  const p = form.periods[0]
  if (!p) return
  if (!v) { p.earliestPunch = null; return }
  const parts = String(v).split(':')
  p.earliestPunch = Number(parts[0]) * 60 + Number(parts[1] || 0)
}

// ============ 数据加载 ============

const loadOverview = async () => {
  try { overview.value = await api.rule.overview() } catch (e) { /* 权限不足时静默 */ }
}

const loadData = async () => {
  loading.value = true
  try {
    const list = await api.rule.list()
    tableData.value = await Promise.all((list || []).map(async (r) => {
      const [periods, coverage] = await Promise.all([
        api.rule.periods(r.id).catch(() => []),
        api.rule.coverage(r.id).catch(() => null)
      ])
      return { ...r, periods: periods || [], coverage }
    }))
  } finally {
    loading.value = false
  }
}

const showUncovered = () => { uncoveredVisible.value = true }

// ============ 弹窗 ============

const defaultPeriods = () => ([
  { periodName: '上午', inStart: '08:00:00', inEnd: '09:00:00', outStart: null, outEnd: null, noJudge: 0, lateGraceMin: null, lateMatchMaxMin: null, earliestPunch: null },
  { periodName: '下午', inStart: '13:00:00', inEnd: '13:30:00', outStart: '17:00:00', outEnd: '18:00:00', noJudge: 0, lateGraceMin: null, lateMatchMaxMin: null, earliestPunch: null }
])

const searchPersons = async (keyword) => {
  if (!keyword) return
  personLoading.value = true
  try {
    const list = await api.rule.scopePersons({ keyword })
    const exists = new Set(personOptions.value.map(o => o.value))
    personOptions.value = [...personOptions.value, ...list.filter(o => !exists.has(o.value))]
  } finally {
    personLoading.value = false
  }
}

const loadSelectedPersons = async (values) => {
  if (!values.length) return
  try {
    const list = await api.rule.scopePersons({ attNumbers: values.join(',') })
    const exists = new Set(personOptions.value.map(o => o.value))
    personOptions.value = [...list.filter(o => !exists.has(o.value)), ...personOptions.value]
  } catch (e) { /* 回显失败不影响编辑 */ }
}

const loadDepartments = async () => {
  if (departments.value.length) return
  // 次要下拉：无 person.view 权限不发请求（防 403 弹窗）
  if (!hasPerm('person.view')) return
  try { departments.value = await api.person.departments() } catch (e) { departments.value = [] }
}

const openDialog = async (row, forceType) => {
  personOptions.value = []
  deptValues.value = []
  personValues.value = []
  lateGraceInput.value = null
  lateMatchInput.value = null

  if (row) {
    Object.assign(form.rule, {
      id: row.id,
      ruleName: row.ruleName,
      scopeType: row.scopeType,
      scopeValue: row.scopeValue,
      enabled: row.enabled,
      version: row.version,
      effectiveFrom: row.effectiveFrom ? String(row.effectiveFrom).slice(0, 10) : null,
      effectiveTo: row.effectiveTo ? String(row.effectiveTo).slice(0, 10) : null
    })
    const periods = (row.periods && row.periods.length) ? row.periods : await api.rule.periods(row.id)
    form.periods = periods.map(p => ({ ...p }))
    lateGraceInput.value = form.periods[0] ? form.periods[0].lateGraceMin : null
    lateMatchInput.value = form.periods[0] ? form.periods[0].lateMatchMaxMin : null
  } else {
    Object.assign(form.rule, {
      id: null, ruleName: '', scopeType: forceType || 'GLOBAL', scopeValue: '', enabled: 1, version: null,
      effectiveFrom: null, effectiveTo: null
    })
    form.periods = defaultPeriods()
  }

  if (form.rule.scopeType === 'DEPT') {
    await loadDepartments()
    deptValues.value = scopeValues(form.rule)
  } else if (form.rule.scopeType === 'PERSON') {
    personValues.value = scopeValues(form.rule)
    await loadSelectedPersons(personValues.value)
  }
  dialogVisible.value = true
}

const onScopeTypeChange = async () => {
  form.rule.scopeValue = ''
  if (form.rule.scopeType === 'DEPT') await loadDepartments()
}

const copyRule = async (row) => {
  await openDialog(row)
  form.rule.id = null
  form.rule.ruleName = (row.ruleName || '规则') + '（副本）'
  // 副本不继承生效区间：那是"另起一个时期"的语义，复制出来应让用户自己决定从哪天开始
  form.rule.effectiveFrom = null
  form.rule.effectiveTo = null
  form.periods = form.periods.map(p => ({ ...p, id: null, ruleId: null }))
  ElMessage.info('已复制为新规则，修改名称与范围后保存')
}

const addPeriod = () => {
  form.periods.push({
    periodName: '时段' + (form.periods.length + 1),
    inStart: null, inEnd: null, outStart: null, outEnd: null,
    noJudge: 0, lateGraceMin: null, lateMatchMaxMin: null, earliestPunch: null
  })
}

const applySuggestedName = () => {
  const first = form.periods.find(p => p.inStart && p.inEnd)
  if (!first) { ElMessage.warning('请先填写时段'); return }
  const last = [...form.periods].reverse().find(p => (p.outEnd || p.inEnd))
  const range = form.rule.scopeType === 'GLOBAL' ? '全局'
    : form.rule.scopeType === 'DEPT' ? '部门班' : '单人班'
  const end = last ? hhmm(last.outEnd || last.inEnd) : hhmm(first.inEnd)
  form.rule.ruleName = `${range} ${hhmm(first.inStart)}–${end}`
}

// ============ 校验与保存 ============

const toSec = (t) => {
  if (!t) return null
  const p = String(t).split(':')
  return Number(p[0]) * 3600 + Number(p[1] || 0) * 60 + Number(p[2] || 0)
}

const validateForm = () => {
  if (!form.rule.ruleName || !form.rule.ruleName.trim()) return '请填写规则名称'
  if (form.rule.scopeType === 'DEPT' && deptValues.value.length === 0) return '请至少选择一个部门'
  if (form.rule.scopeType === 'PERSON' && personValues.value.length === 0) return '请至少选择一名人员'
  if (!form.periods.length) return '至少配置一个时段'
  if (form.periods.length > 2) return '当前最多支持 2 个时段（上午/下午）'

  for (let i = 0; i < form.periods.length; i++) {
    const p = form.periods[i]
    const tag = `第 ${i + 1} 个时段`
    if (p.noJudge === 1) continue
    const hasIn = p.inStart || p.inEnd
    const hasOut = p.outStart || p.outEnd
    if (!hasIn && !hasOut) return `${tag}：至少填一对「上班打卡」或「下班打卡」时间`
    if (hasIn && (!p.inStart || !p.inEnd)) return `${tag}：上班打卡的起止时间要同时填写`
    if (hasOut && (!p.outStart || !p.outEnd)) return `${tag}：下班打卡的起止时间要同时填写`
    if (hasIn && toSec(p.inStart) >= toSec(p.inEnd)) return `${tag}：上班「最早」要早于「最晚」`
    if (hasOut && toSec(p.outStart) >= toSec(p.outEnd)) return `${tag}：下班「最早」要早于「最晚」`
    if (hasIn && hasOut && toSec(p.outStart) < toSec(p.inEnd)) return `${tag}：下班打卡不能早于上班打卡截止时间`
  }

  for (let i = 1; i < form.periods.length; i++) {
    const prev = form.periods[i - 1]
    const cur = form.periods[i]
    // 前段取最晚终点（有签退窗用 outEnd）、后段取最早起点（签到/签退取较早者），
    // 后段只配签退窗时也要校验重叠——与后端 AttRuleService.validatePeriods 同口径
    const prevEnd = toSec(prev.outEnd || prev.inEnd)
    const curStarts = [cur.inStart, cur.outStart].filter(Boolean).map(toSec)
    const curStart = curStarts.length ? Math.min(...curStarts) : null
    if (prevEnd !== null && curStart !== null && curStart < prevEnd) {
      return `第 ${i} 与第 ${i + 1} 个时段时间重叠，请调整`
    }
  }
  return null
}

const buildPayload = () => {
  const scopeValue = form.rule.scopeType === 'DEPT' ? deptValues.value.join(',')
    : form.rule.scopeType === 'PERSON' ? personValues.value.join(',')
      : null
  const rule = {
    id: form.rule.id,
    ruleName: (form.rule.ruleName || '').trim(),
    scopeType: form.rule.scopeType,
    scopeValue,
    enabled: form.rule.enabled === 0 ? 0 : 1,
    version: form.rule.version,
    effectiveFrom: form.rule.effectiveFrom || null,
    effectiveTo: form.rule.effectiveTo || null
  }
  const periods = form.periods.map((p) => ({
    periodName: p.periodName,
    inStart: p.noJudge === 1 ? null : p.inStart,
    inEnd: p.noJudge === 1 ? null : p.inEnd,
    outStart: p.noJudge === 1 ? null : p.outStart,
    outEnd: p.noJudge === 1 ? null : p.outEnd,
    noJudge: p.noJudge === 1 ? 1 : 0,
    lateGraceMin: p.lateGraceMin === undefined ? null : p.lateGraceMin,
    lateMatchMaxMin: p.lateMatchMaxMin === undefined ? null : p.lateMatchMaxMin,
    earliestPunch: p.earliestPunch === undefined ? null : p.earliestPunch
  }))
  return { rule, periods }
}

// 影响面确认框使用 dangerouslyUseHTMLString，所有动态字段必须先转义，
// 防止人员姓名等库内文本携带 HTML/脚本造成存储型 XSS
const escHtml = (v) => String(v == null ? '' : v)
  .replace(/&/g, '&amp;')
  .replace(/</g, '&lt;')
  .replace(/>/g, '&gt;')
  .replace(/"/g, '&quot;')
  .replace(/'/g, '&#39;')

const confirmImpact = async (payload) => {
  let impact
  try {
    impact = await api.rule.impact(payload)
  } catch (e) {
    return true
  }
  if (!impact || !impact.changedPoints) {
    ElMessage.success(`影响 ${impact ? impact.targetCount : 0} 人，近 ${impact ? impact.days : 30} 天判定结果没有变化`)
    return true
  }
  const lines = (impact.breakdown || []).slice(0, 5)
    .map(b => `<span style="display:inline-block;min-width:150px">${escHtml(b.change)}</span> ${escHtml(b.count)} 条`).join('<br>')
  const detail = (impact.samples || []).slice(0, 3)
    .map(s => `${escHtml(s.personName)}（${escHtml(s.attNumber)}）${escHtml(s.date)} ${escHtml(s.point)}：${escHtml(s.from || '新增')} → ${escHtml(s.to)}`).join('<br>')
  try {
    await ElMessageBox.confirm(
      `<div style="font-size:13px;line-height:1.9">
        <div>将影响 <b>${escHtml(impact.targetCount)}</b> 人${impact.truncated ? '（仅统计前 600 人）' : ''}，
        近 ${escHtml(impact.days)} 天（${escHtml(impact.workdays)} 个工作日）有 <b style="color:var(--el-color-danger)">${escHtml(impact.changedPoints)}</b> 条判定会变化，
        涉及 ${escHtml(impact.changedDays)} 个「人·天」。</div>
        <div style="margin:8px 0;padding:8px 10px;background:var(--el-fill-color-light);border-radius:6px">${lines}</div>
        <div style="font-size:12px;color:var(--el-text-color-secondary)">示例：<br>${detail}</div>
        <div style="margin-top:8px">确认按新时段保存吗？保存后历史判定会立即按新口径重算。</div>
      </div>`,
      '保存前确认影响面',
      { dangerouslyUseHTMLString: true, confirmButtonText: '确认保存', cancelButtonText: '再看看', type: 'warning' }
    )
    return true
  } catch (e) {
    return false
  }
}

const save = async () => {
  const err = validateForm()
  if (err) { ElMessage.warning(err); return }

  // 缓冲参数对所有时段生效（此前只写 periods[0]，下午时段永远不生效）
  for (const p of form.periods) {
    p.lateGraceMin = lateGraceInput.value ?? null
    p.lateMatchMaxMin = lateMatchInput.value ?? null
  }

  const payload = buildPayload()
  const go = await confirmImpact(payload)
  if (!go) return

  saving.value = true
  try {
    await api.rule.save(payload)
    ElMessage.success('保存成功，历史判定已按新口径生效')
    dialogVisible.value = false
    await Promise.all([loadData(), loadOverview()])
  } finally {
    saving.value = false
  }
}

const toggleEnabled = async (row, v) => {
  try {
    await api.rule.setEnabled(row.id, v)
    row.enabled = v ? 1 : 0
    ElMessage.success(v ? '已启用' : '已停用')
    loadOverview()
  } catch (e) {
    // 拦截器已提示原因（如停用唯一全局规则被拒），这里保持原状态
  }
}

const del = async (row) => {
  try {
    await ElMessageBox.confirm(
      `确认删除规则「${row.ruleName}」？删除后其范围内的人员会回退到上一级规则（部门规则或全局规则）。`,
      '删除规则', { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
  } catch (e) { return }
  await api.rule.delete(row.id)
  ElMessage.success('已删除')
  await Promise.all([loadData(), loadOverview()])
}

// ===== 规则与异常智能建议 =====
const suggestLoading = ref(false)
const suggestDays = ref(90)
const suggestData = ref(null)
const suggestLevelType = (l) => ({ PASS: 'success', WARN: 'warning', INFO: 'info' }[l] || 'info')
const loadSuggestions = async () => {
  if (!hasPerm('rule.view')) return
  suggestLoading.value = true
  try { suggestData.value = await api.rule.suggestions(suggestDays.value) }
  catch (e) { /* 拦截器已提示 */ }
  finally { suggestLoading.value = false }
}

onMounted(async () => {
  await loadData()
  await loadOverview()
  loadSuggestions()
})
</script>

<style scoped>
.period-line { font-size: 12px; line-height: 1.7; }
.period-name { display: inline-block; min-width: 44px; color: var(--el-text-color-regular); font-weight: 500; }
.period-gap { margin-left: 8px; }
.period-muted { color: var(--el-text-color-secondary); margin-left: 6px; }
.period-card { border: 1px solid var(--el-border-color-lighter); border-radius: 8px; padding: 12px; margin-bottom: 12px; }
.period-card-head { display: flex; align-items: center; }
.field-label { font-size: 12px; color: var(--el-text-color-regular); margin-bottom: 4px; }
.field-hint { font-size: 11px; color: var(--el-text-color-secondary); line-height: 1.6; margin-top: 4px; }
</style>
