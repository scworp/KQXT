<template>
  <div>
    <!-- 角色权限模板（仅拥有"维护角色权限模板"权限的账号可见） -->
    <el-card v-if="hasPerm('role.template.edit')" shadow="never" style="margin-bottom:16px">
      <template #header>
        <div style="display:flex;align-items:center;justify-content:space-between">
          <span style="font-weight:600">角色权限模板</span>
          <span style="font-size:12px;color:#909399">角色只是"常用权限组合"，账号可在模板基础上单独加授/禁止</span>
        </div>
      </template>
      <el-tabs v-model="activeRoleTab">
        <el-tab-pane v-for="r in templateRoles" :key="r.value" :name="r.value" :label="r.label" />
      </el-tabs>
      <div v-if="activeRoleTab" style="padding-top:4px">
        <div v-for="g in PERM_GROUPS" :key="g.title" style="margin-bottom:14px">
          <div style="font-size:13px;font-weight:600;color:#606266;margin-bottom:6px">{{ g.title }}</div>
          <el-checkbox-group v-model="rolePerms[activeRoleTab]">
            <el-checkbox v-for="c in g.codes" :key="c" :value="c" style="width:250px;margin-right:0">
              {{ PERM_LABELS[c] }}
            </el-checkbox>
          </el-checkbox-group>
        </div>
        <el-button type="primary" size="small" :loading="savingTemplate" @click="saveRoleTemplate">保存{{ roleLabel(activeRoleTab) }}模板</el-button>
        <el-button size="small" @click="loadRoleTemplates">重置</el-button>
        <el-alert type="info" :closable="false" style="margin-top:12px;font-size:12px">
          该角色固定拥有全部权限、不可配置；模板修改后立即对所有使用该模板的账号生效（刷新页面即可看到菜单变化）。
        </el-alert>
      </div>
    </el-card>

    <!-- 账号管理 -->
    <el-card shadow="never">
      <template #header><span style="font-weight:600">账号管理</span></template>
      <div class="filter-bar" style="display:flex;gap:12px;margin-bottom:16px;align-items:center;flex-wrap:wrap">
        <el-input v-model="query.keyword" placeholder="用户名/姓名" style="width:200px" clearable @keyup.enter="loadData" />
        <el-button type="primary" @click="loadData">查询</el-button>
        <el-button v-perm="'user.create'" type="success" @click="openDialog()">新增账号</el-button>
      </div>
      <el-table :data="tableData" border stripe size="small" v-loading="loading">
        <el-table-column label="ID" width="72">
          <template #default="{row}">
            <span v-if="row.displayNo != null">{{ row.displayNo }}</span>
            <el-tooltip content="超级管理员，不参与编号" placement="top" v-else>
              <span style="color:#909399">—</span>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column prop="username" label="用户名" min-width="120" show-overflow-tooltip />
        <el-table-column prop="displayName" label="姓名" min-width="100" show-overflow-tooltip />
        <el-table-column prop="attNumber" label="关联考勤号" min-width="110">
          <template #default="{row}">{{ row.attNumber || '-' }}</template>
        </el-table-column>
        <el-table-column label="角色" width="110">
          <template #default="{row}">
            <el-tag :type="roleTag(row.role)" size="small">{{ roleText(row.role) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="80">
          <template #default="{row}">
            <el-tag :type="row.enabled === 1 ? 'success' : 'info'" size="small">{{ row.enabled === 1 ? '启用' : '停用' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="createTime" label="创建时间" min-width="150" show-overflow-tooltip />
        <el-table-column label="操作" min-width="310">
          <template #default="{row}">
            <el-tooltip :disabled="canEditAccount(row)" content="仅管理员可维护考勤管理员账号（本人可改姓名/密码/关联考勤号）" placement="top">
              <span>
                <el-button v-perm="'user.edit'" size="small" :disabled="!canEditAccount(row)"
                  @click="openDialog(row)">编辑</el-button>
              </span>
            </el-tooltip>
            <el-button v-perm="'user.edit'" size="small" plain
              :disabled="!canResetPwd(row)" @click="openReset(row)">重置密码</el-button>
            <el-button v-if="row.role !== 'ADMIN'" v-perm="'user.grant'" size="small" type="warning"
              :disabled="!canGrantPerm(row)" @click="openPermDialog(row)">权限</el-button>
            <el-button v-perm="'user.delete'" size="small" type="danger"
              :disabled="!canDeleteAccount(row) || row.username === 'admin'" @click="del(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-pagination style="margin-top:16px;justify-content:flex-end;display:flex"
        v-model:current-page="query.page" :page-size="query.size" :total="total"
        layout="total, prev, pager, next" @current-change="loadData" />

      <el-dialog v-model="dialogVisible" :title="form.id ? '编辑账号' : '新增账号'" width="460px">
        <el-form :model="form" label-width="80px">
          <el-form-item label="用户名"><el-input v-model="form.username" :disabled="!!form.id" /></el-form-item>
          <el-form-item label="姓名"><el-input v-model="form.displayName" /></el-form-item>
          <el-form-item label="角色">
            <el-select v-model="form.role" style="width:100%"
              :disabled="!!form.id && !isSuperAdmin && dbRole === 'MANAGER'">
              <el-option v-for="r in roleOptions" :key="r.value" :label="r.label" :value="r.value" />
            </el-select>
            <div v-if="!!form.id && !isSuperAdmin && dbRole === 'MANAGER'" style="font-size:12px;color:#909399;margin-top:2px">
              考勤管理员角色仅管理员可调整；此处仅维护本人姓名、密码、关联考勤号与状态
            </div>
            <div v-else-if="roleChanged" style="font-size:12px;color:var(--el-color-danger);margin-top:4px">
              ⚠ 角色由「{{ roleText(originalRole) }}」改为「{{ roleText(form.role) }}」，保存后将改变其权限并强制重新登录，请确认不是误操作
            </div>
            <div v-else style="font-size:12px;color:#909399;margin-top:2px">角色提供默认权限组合，保存后可在「权限」里单独调整</div>
          </el-form-item>
          <el-form-item label="关联考勤号">
            <el-input v-model="form.attNumber" placeholder="人员档案中的考勤号码，选填" @blur="checkAttNumber" />
            <div v-if="attTip" :style="{fontSize:'12px',marginTop:'4px',color: attTipOk ? 'var(--el-color-success)' : 'var(--el-color-danger)'}">{{ attTip }}</div>
            <div v-else style="font-size:12px;color:#909399;margin-top:2px">
              任何角色都可关联，仅用于「我的考勤」自助查询本人记录，<b>不影响管理权限</b>{{ form.role === 'EMPLOYEE' ? '；员工角色必填' : '；管理员/考勤管理员选填' }}
            </div>
          </el-form-item>
          <el-form-item :label="form.id ? '新密码' : '密码'">
            <el-input v-model="form.password" type="password" show-password :placeholder="form.id ? '留空则不修改' : '请输入密码'" />
          </el-form-item>
          <el-form-item label="状态">
            <el-switch v-model="form.enabled" :active-value="1" :inactive-value="0" active-text="启用" inactive-text="停用" />
          </el-form-item>
        </el-form>
        <template #footer>
          <el-button @click="dialogVisible = false">取消</el-button>
          <el-button type="primary" @click="save">保存</el-button>
        </template>
      </el-dialog>

      <!-- 重置密码：员工忘密码时的标准动作，可一键生成随机密码并当场转告本人 -->
      <el-dialog v-model="resetVisible" title="重置密码" width="440px">
        <div style="margin-bottom:12px;font-size:13px;color:#606266">
          账号：<b>{{ resetRow.username }}</b>
          <span v-if="resetRow.displayName">（{{ resetRow.displayName }}）</span>
        </div>
        <el-alert type="warning" :closable="false" style="margin-bottom:14px;font-size:12px;line-height:1.7"
          title="重置后该账号在其他设备上已登录的会话会立即失效，需要用新密码重新登录。若本人正在使用系统，请先告知。" />

        <template v-if="!resetResult">
          <el-form label-width="80px">
            <el-form-item label="新密码">
              <div style="display:flex;gap:8px;width:100%">
                <el-input v-model="resetPwd" placeholder="留空则自动生成随机密码" show-password style="flex:1" />
                <el-button @click="genPassword">生成</el-button>
              </div>
              <div style="font-size:12px;color:#909399;margin-top:2px">长度 6~64 位；留空时生成 8 位随机密码</div>
            </el-form-item>
          </el-form>
        </template>

        <template v-else>
          <div style="text-align:center;padding:6px 0 2px">
            <div style="font-size:13px;color:#606266">账号 <b>{{ resetResult.username }}</b> 的新密码：</div>
            <div style="font-size:24px;font-family:monospace;letter-spacing:3px;margin:12px 0;color:#409eff">
              {{ resetResult.password }}
            </div>
            <div style="font-size:12px;color:#e6a23c;line-height:1.7">
              这个密码只显示这一次，关闭窗口后无法再查看，请立即告知本人。
            </div>
            <el-button style="margin-top:12px" @click="copyPassword">复制密码</el-button>
          </div>
        </template>

        <template #footer>
          <template v-if="!resetResult">
            <el-button @click="resetVisible = false">取消</el-button>
            <el-button type="primary" :loading="resetting" @click="submitReset">确认重置</el-button>
          </template>
          <el-button v-else type="primary" @click="resetVisible = false">完成</el-button>
        </template>
      </el-dialog>

      <!-- 账号权限配置 -->
      <el-drawer v-model="permVisible" :title="`权限配置 · ${permUser.displayName || permUser.username}`" size="620px">
        <div v-if="permData" v-loading="permLoading">
          <el-alert :closable="false" type="info" style="margin-bottom:12px;font-size:12px">
            当前角色「{{ roleText(permUser.role) }}」提供 {{ visibleTemplate.length }} 项默认权限（仅展示你拥有的
            {{ visiblePermGroups.reduce((n, g) => n + g.codes.length, 0) }} 项权限）；
            勾选/取消即为该账号单独加授或禁止，保存后立即生效。
          </el-alert>
          <el-alert v-if="permData.foreignCount" :closable="false" type="warning" style="margin-bottom:12px;font-size:12px">
            该账号另有 {{ permData.foreignCount }} 项权限差异属于你无权管理的范围，已隐藏且不会因保存而变动。
          </el-alert>
          <div v-for="g in visiblePermGroups" :key="g.title" style="margin-bottom:16px">
            <div style="font-size:13px;font-weight:600;color:#606266;margin-bottom:6px">{{ g.title }}</div>
            <div v-for="c in g.codes" :key="c" style="display:flex;align-items:center;height:30px">
              <el-checkbox :model-value="permChecked.includes(c)" @change="v => togglePerm(c, v)">
                {{ PERM_LABELS[c] }}
              </el-checkbox>
              <el-tag v-if="permData.template.includes(c)" size="small" type="info" style="margin-left:6px">模板</el-tag>
              <el-tag v-else-if="permChecked.includes(c)" size="small" type="success" style="margin-left:6px">单独加授</el-tag>
              <el-tag v-if="permData.denies.includes(c)" size="small" type="danger" style="margin-left:6px">禁止</el-tag>
            </div>
          </div>
          <div style="display:flex;gap:8px">
            <el-button type="primary" :loading="permSaving" @click="saveUserPerms">保存权限</el-button>
            <el-button @click="resetUserPerms">恢复为角色模板</el-button>
          </div>
        </div>
      </el-drawer>
    </el-card>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import api from '../api'
import { hasPerm, permsOf, PERM_LABELS, PERM_GROUPS } from '../utils/perm'

const loading = ref(false)
const tableData = ref([])
const total = ref(0)
const dialogVisible = ref(false)
const query = reactive({ page: 1, size: 20, keyword: '' })
const form = reactive({ id: null, username: '', displayName: '', role: 'VIEWER', password: '', enabled: 1, attNumber: '' })
// 打开编辑框时记录原始角色：用于「角色被改动」醒目提示与降权二次确认
const originalRole = ref('VIEWER')
// 记录账号在库里的真实角色（编辑时可能被下面"不在可分配列表"逻辑改写，用它复原并识别静默降权）
const dbRole = ref('VIEWER')
const roleChanged = computed(() => !!form.id && form.role !== dbRole.value)
// 角色下拉选项：后端可分配角色 + 账号当前角色（即使不在可分配列表也要保留，否则会被误改成第一项）
const roleOptions = computed(() => {
  const opts = assignableRoles.value.slice()
  if (form.id && dbRole.value && !opts.some(r => r.value === dbRole.value)) {
    opts.unshift({ value: dbRole.value, label: `${roleText(dbRole.value)}（当前角色，保留不变）` })
  }
  return opts
})

// —— 关联考勤号即时校验（失焦提示，保存时后端仍强校验） ——
const attTip = ref('')
const attTipOk = ref(false)
const checkAttNumber = async () => {
  const v = (form.attNumber || '').trim()
  attTip.value = ''
  attTipOk.value = false
  if (!v) return
  try {
    const r = await api.user.checkAtt(v, form.id || undefined)
    if (!r.exists) { attTip.value = `考勤号 ${v} 不存在于人员档案，请先到「人员管理」建档`; return }
    if (r.linkedBy) { attTip.value = `该考勤号已关联账号「${r.linkedBy}」，一个考勤号只能关联一个账号`; return }
    attTipOk.value = true
    attTip.value = `匹配到：${r.personName || '-'}（${r.department || '未设部门'}），可用于该员工登录查看本人记录`
  } catch (e) { /* 静默：保存时后端会强校验 */ }
}

// ---- 角色权限模板 ----
const templateRoles = [
  { value: 'MANAGER', label: '考勤管理员' },
  { value: 'VIEWER', label: '查看员' },
  { value: 'EMPLOYEE', label: '员工' }
]
const activeRoleTab = ref('MANAGER')
const savingTemplate = ref(false)
const rolePerms = reactive({ MANAGER: [], VIEWER: [], EMPLOYEE: [] })
const roleTemplates = reactive({ ADMIN: [], MANAGER: [], VIEWER: [], EMPLOYEE: [] })

const roleLabel = (r) => ({ ADMIN: '管理员', MANAGER: '考勤管理员', VIEWER: '查看员', EMPLOYEE: '员工' }[r] || r)

const loadRoleTemplates = async () => {
  // GET /api/perm/roles 需 role.template.edit（默认仅超管持有）。
  // 无权限时绝不发请求：全局 axios 拦截器会对 403 弹「权限不足」，而本页卡片已用
  // v-if="hasPerm('role.template.edit')" 隐藏，发请求只会制造一次误报弹窗。
  if (!hasPerm('role.template.edit')) return
  try {
    const data = await api.perm.roles()
    Object.keys(rolePerms).forEach(r => { rolePerms[r] = data[r] || [] })
    Object.keys(roleTemplates).forEach(r => { roleTemplates[r] = data[r] || [] })
  } catch (e) { /* 无权限/失败静默 */ }
}

const saveRoleTemplate = async () => {
  savingTemplate.value = true
  try {
    await api.perm.saveRole({ role: activeRoleTab.value, codes: rolePerms[activeRoleTab.value] })
    ElMessage.success('模板已保存，使用该角色的账号刷新页面后生效')
    loadRoleTemplates()
  } finally { savingTemplate.value = false }
}

// 可分配角色：由后端实时计算（GET /api/user/assignableRoles，与保存时校验同一口径）。
// 不再用登录快照+本地模板比对过滤——快照与库中模板可能漂移，曾导致角色下拉误滤
// （只剩"考勤管理员"，查看员/员工被滤掉）。
const assignableRoles = ref([
  { value: 'ADMIN', label: '管理员' },
  { value: 'MANAGER', label: '考勤管理员' },
  { value: 'VIEWER', label: '查看员' },
  { value: 'EMPLOYEE', label: '员工（仅自助查询）' }
])
const loadAssignable = async () => {
  // GET /api/user/assignableRoles 需 user.create。有「查看账号」但无「新增账号」权限的账号
  // （如被单独 DENY user.create）同样不能发此请求，否则进页面即弹 403。
  // 此时新增/编辑按钮已被 v-perm 移除，用不到该列表；保存时后端仍会拦截越权。
  if (!hasPerm('user.create')) return
  try {
    const list = await api.user.assignableRoles()
    if (Array.isArray(list) && list.length) assignableRoles.value = list
  } catch (e) { /* 拉取失败时保留默认全量，保存时后端仍会拦截越权 */ }
}

// ---- 账号权限抽屉 ----
const permVisible = ref(false)
const permLoading = ref(false)
const permSaving = ref(false)
const permUser = ref({})
const permData = ref(null)
const permChecked = ref([])

// 权限抽屉只展示「我自己拥有的」权限点：没拥有的权限既不该被看到，也不能被授出/收回
// （超管不受限展示全部；保存时后端再按同一红线兜底校验）
const myPermSet = computed(() => new Set(permsOf()))
const visiblePermGroups = computed(() =>
  PERM_GROUPS
    .map(g => ({ title: g.title, codes: g.codes.filter(c => myPermSet.value.has(c)) }))
    .filter(g => g.codes.length)
)
// 「我视角下」的目标角色模板快照：仅含我也拥有的模板权限，用于计算加授/禁止差异，
// 避免把目标身上我无权管理的权限（超管另行配置的）误算成禁止而提交
const visibleTemplate = computed(() =>
  permData.value ? permData.value.template.filter(c => myPermSet.value.has(c)) : []
)

const openPermDialog = async (row) => {
  permUser.value = row
  permVisible.value = true
  permLoading.value = true
  permData.value = null
  try {
    const d = await api.perm.ofUser(row.id)
    permData.value = d
    const mine = new Set(permsOf())
    const set = new Set(d.template.filter(c => mine.has(c)))
    d.grants.forEach(c => { if (mine.has(c)) set.add(c) })
    d.denies.forEach(c => set.delete(c))
    permChecked.value = [...set]
  } finally { permLoading.value = false }
}

const togglePerm = (code, val) => {
  const set = new Set(permChecked.value)
  if (val) set.add(code); else set.delete(code)
  permChecked.value = [...set]
}

const resetUserPerms = () => {
  if (!permData.value) return
  // 仅重置我拥有的权限；我无权管理的既有差异由后端保留
  permChecked.value = [...visibleTemplate.value]
}

const saveUserPerms = async () => {
  if (!permData.value) return
  // 差异 = 勾选集 vs 「我视角下的」角色模板：模板外多勾的=加授，模板内取消的=禁止。
  // 只提交我拥有的权限码，目标身上超管另行配置的权限不在我的展示/改动范围内。
  // 注意保存是「我可管理范围内的全量替换」：模板外既有 DENY 且仍未勾选的必须随 denies 提交，
  // 否则（admin 全量视角下）会被替换语义抹掉，意外恢复该账号本被禁止的权限
  const checked = new Set(permChecked.value)
  const template = new Set(visibleTemplate.value)
  const mine = myPermSet.value
  const grants = [...checked].filter(c => !template.has(c))
  const denies = new Set([...template].filter(c => !checked.has(c)))
  permData.value.denies.forEach(c => {
    if (mine.has(c) && !checked.has(c) && !template.has(c)) denies.add(c)
  })
  permSaving.value = true
  try {
    await api.perm.saveUser(permUser.value.id, { grants, denies: [...denies] })
    ElMessage.success('权限已保存，该账号刷新页面后生效')
    permVisible.value = false
    permData.value = null
  } finally { permSaving.value = false }
}

// ---- 账号管理 ----
const roleText = (r) => ({ ADMIN: '管理员', MANAGER: '考勤管理员', VIEWER: '查看员', EMPLOYEE: '员工' }[r] || r)
const roleTag = (r) => ({ ADMIN: 'danger', MANAGER: 'warning', VIEWER: 'info', EMPLOYEE: 'success' }[r] || 'info')

// 分级管控（与后端 PermService.canManageByRole 同口径）：
// 仅超管可维护 ADMIN / MANAGER；考勤管理员不可互改同级，只能维护本人资料与下级查看员/员工账号
const currentUser = (() => {
  try { return JSON.parse(localStorage.getItem('att_user') || '{}') } catch (e) { return {} }
})()
const isSuperAdmin = currentUser.role === 'ADMIN'
const currentUsername = currentUser.username || ''
const isSelf = (row) => !!currentUsername && row.username === currentUsername
const canEditAccount = (row) => isSuperAdmin || row.role !== 'MANAGER' || isSelf(row)
const canResetPwd = (row) => isSuperAdmin || (row.role !== 'ADMIN' && row.role !== 'MANAGER')
const canGrantPerm = (row) => isSuperAdmin || (row.role !== 'ADMIN' && row.role !== 'MANAGER')
const canDeleteAccount = (row) => isSuperAdmin || (row.role !== 'ADMIN' && row.role !== 'MANAGER')

const loadData = async () => {
  loading.value = true
  try {
    const res = await api.user.page(query)
    tableData.value = res.records
    total.value = res.total
  } finally { loading.value = false }
}

const openDialog = (row) => {
  if (row && !canEditAccount(row)) { ElMessage.warning('仅管理员可维护考勤管理员账号'); return }
  if (row) {
    Object.assign(form, { id: row.id, username: row.username, displayName: row.displayName, role: row.role, password: '', enabled: row.enabled, attNumber: row.attNumber || '' })
    // 编辑：以库中真实角色为准，绝不因"不在可分配列表"而静默改写（那会把 MANAGER 悄悄变成 EMPLOYEE 导致降权）
    dbRole.value = row.role
  } else {
    Object.assign(form, { id: null, username: '', displayName: '', role: assignableRoles.value[0]?.value || 'VIEWER', password: '', enabled: 1, attNumber: '' })
    dbRole.value = ''
  }
  originalRole.value = form.role
  attTip.value = ''
  attTipOk.value = false
  dialogVisible.value = true
}

const save = async () => {
  if (!form.id && (!form.username || !form.password)) { ElMessage.warning('用户名和密码必填'); return }
  if (form.username && /\s/.test(form.username)) { ElMessage.warning('用户名不能包含空格'); return }
  if (form.password && (form.password.length < 6 || form.password.length > 64)) {
    ElMessage.warning('密码长度需为 6~64 位'); return
  }
  if (form.role === 'EMPLOYEE' && !form.attNumber) { ElMessage.warning('员工角色必须关联考勤号码'); return }
  // 防呆：把管理类角色改成"员工（仅自助查询）"会丢失全部管理菜单，二次确认避免误操作
  if (form.id && roleChanged.value && (dbRole.value === 'ADMIN' || dbRole.value === 'MANAGER') && form.role === 'EMPLOYEE') {
    try {
      await ElMessageBox.confirm(
        `你正把账号「${form.username}」从「${roleText(dbRole.value)}」改为「员工」。保存后该账号将失去所有考勤管理菜单，只能看自己的考勤，并被强制重新登录。若只是想让他能查自己的考勤，保留原角色、在下方填写关联考勤号即可（不会影响管理权限）。确认要改吗？`,
        '角色变更确认', { type: 'warning', confirmButtonText: '仍要改为员工', cancelButtonText: '返回修改' }
      )
    } catch { return }
  }
  if (form.id) {
    await api.user.update(form)
  } else {
    await api.user.save(form)
  }
  ElMessage.success('保存成功')
  dialogVisible.value = false
  loadData()
}

const del = async (row) => {
  await ElMessageBox.confirm(`确认删除账号「${row.username}」？`, '提示', { type: 'warning' })
  await api.user.delete(row.id)
  ElMessage.success('已删除')
  loadData()
}

// —— 重置密码 ——
const resetVisible = ref(false)
const resetRow = ref({})
const resetPwd = ref('')
const resetResult = ref(null)
const resetting = ref(false)

const openReset = (row) => {
  resetRow.value = row
  resetPwd.value = ''
  resetResult.value = null
  resetting.value = false
  resetVisible.value = true
}

// 与后端同一套字符集：去掉 0/O、1/l/I 这类肉眼易混字符，避免口头转告时念错
const genPassword = () => {
  const pool = 'ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789'
  const rnd = new Uint32Array(8)
  crypto.getRandomValues(rnd)
  resetPwd.value = Array.from(rnd, n => pool[n % pool.length]).join('')
}

const submitReset = async () => {
  const pwd = (resetPwd.value || '').trim()
  if (pwd && pwd.length < 6) { ElMessage.warning('密码长度至少 6 位'); return }
  try {
    await ElMessageBox.confirm(
      `确认重置「${resetRow.value.username}」的密码？该账号当前的登录会话会立即失效。`,
      '重置密码', { type: 'warning', confirmButtonText: '确认重置', cancelButtonText: '取消' })
  } catch (e) { return }
  resetting.value = true
  try {
    resetResult.value = await api.user.resetPassword(resetRow.value.id, pwd || null)
    loadData()
  } catch (e) {
    // 拦截器已提示（超管账号保护 / 权限不足 / 长度不符等）
  } finally { resetting.value = false }
}

const copyPassword = async () => {
  const p = resetResult.value && resetResult.value.password
  if (!p) return
  try {
    await navigator.clipboard.writeText(p)
    ElMessage.success('已复制')
  } catch (e) {
    ElMessage.warning('复制失败，请手动选中密码文本')
  }
}

onMounted(() => { loadData(); loadRoleTemplates(); loadAssignable() })
</script>
