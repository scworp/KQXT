<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import api from '../api'
import { hasPerm } from '../utils/perm'
import PersonManagePanel from '../components/PersonManagePanel.vue'

/**
 * 部门管理：部门名称的唯一可信来源 + 所选部门的人员就地维护。
 * - 支持一级/二级两层：一级部门可展开显示其二级部门，二级部门不再允许建子部门
 * - 人员档案存叶子部门名称；点击一级部门时右侧显示「一级 + 其所有二级」人员
 * - 二级部门/改名/启停与规则适用范围、人员档案联动；有在职人员或子部门的部门禁止删除
 * - 历史记录部门校正：把已入库记录上的部门快照对齐到人员档案当前部门
 */
const loading = ref(false)
const list = ref([])
const allStats = ref(null)
const exemptPersons = ref([]) // 点击左侧统计条「免考勤」数字后加载的跨部门名单
const editVisible = ref(false)
const saving = ref(false)
const form = reactive({ id: null, name: '', sort: 0, enabled: 1, parentId: null, detachParent: false })
const editingRow = ref(null)
const parentLocked = ref(false)
const collapsed = ref({})
const selectedDept = ref('')
const personPanelRef = ref(null)

// 部门校正
const fixVisible = ref(false)
const fixDiff = ref([])
const fixLoading = ref(false)
const fixing = ref(false)

const tree = computed(() => {
  const childrenOf = (id) => list.value.filter(d => d.parentId === id)
  return list.value.filter(d => d.parentId == null).map(d => ({ ...d, children: childrenOf(d.id) }))
})
const rootOptions = computed(() => list.value.filter(d => d.parentId == null && d.enabled === 1))
const canDeptEdit = () => hasPerm('department.edit')
// 系统固定档案部门：不可编辑/停用/删除，人员转入即自动登记离职、不再纳入考勤统计（与后端 ARCHIVE_DEPT 一致）
const ARCHIVE_DEPT = '数据保留人员'
const isArchive = (row) => !!row && row.name === ARCHIVE_DEPT
const ARCHIVE_TIP = `「${ARCHIVE_DEPT}」为系统固定部门，不可编辑、停用或删除；人员转入后自动登记离职，不再纳入打卡考勤统计`
const selectedRow = computed(() => list.value.find(d => d.name === selectedDept.value) || null)
const expandable = (id) => !collapsed.value[id]

const toggleExpand = (id) => { collapsed.value = { ...collapsed.value, [id]: !collapsed.value[id] } }
const selectDept = (row) => { if (row) selectedDept.value = row.name }

const onDeptCommand = (cmd, row) => {
  if (isArchive(row)) { ElMessage.warning(ARCHIVE_TIP); return }
  if (cmd === 'child') openCreate(row.id)
  else if (cmd === 'edit') openEdit(row)
  else if (cmd === 'toggle') toggle(row)
  else if (cmd === 'remove') remove(row)
}

const onPersonChanged = () => load()

const load = async () => {
  loading.value = true
  try {
    list.value = await api.department.list()
    if (!list.value.some(d => d.name === selectedDept.value)) {
      selectedDept.value = list.value.length ? list.value[0].name : ''
    }
    if (hasPerm('person.view')) {
      try { allStats.value = await api.person.stats() } catch (e) { allStats.value = null }
    } else { allStats.value = null }
  } finally { loading.value = false }
}

const openCreate = (parentId = null) => {
  editingRow.value = null
  parentLocked.value = parentId != null
  const siblings = list.value.filter(d => (parentId == null ? d.parentId == null : d.parentId === parentId))
  const maxSort = siblings.reduce((m, d) => Math.max(m, Number(d.sort) || 0), 0)
  Object.assign(form, {
    id: null, name: '', sort: maxSort + 1, enabled: 1,
    parentId: parentId ?? '0', detachParent: false
  })
  editVisible.value = true
}
const openEdit = (row) => {
  if (isArchive(row)) { ElMessage.warning(ARCHIVE_TIP); return }
  editingRow.value = row
  parentLocked.value = false
  Object.assign(form, {
    id: row.id, name: row.name, sort: row.sort, enabled: row.enabled,
    parentId: row.parentId ?? '0', detachParent: false
  })
  editVisible.value = true
}

const parentSelectDisabled = computed(() => {
  if (!form.id || !editingRow.value) return parentLocked.value
  return (editingRow.value.childCount || 0) > 0
})

const save = async () => {
  if (!form.name.trim()) { ElMessage.error('部门名称不能为空'); return }
  const wasSelected = form.id && list.value.some(d => d.id === form.id && d.name === selectedDept.value)
  saving.value = true
  try {
    const targetParentId = form.parentId === '0' || form.parentId == null ? null : form.parentId
    const payload = {
      id: form.id, name: form.name.trim(), sort: form.sort, enabled: form.enabled,
      parentId: targetParentId,
      detachParent: !!(form.id && editingRow.value?.parentId != null && targetParentId == null)
    }
    await api.department.save(payload)
    ElMessage.success(form.id ? '已保存' : '已新增')
    editVisible.value = false
    await load()
    if (wasSelected) {
      // 部门改名后人员档案与规则范围已联动更新，右侧同步刷新
      selectedDept.value = form.name.trim()
      personPanelRef.value?.reload()
    }
  } finally { saving.value = false }
}

const remove = async (row) => {
  if (isArchive(row)) { ElMessage.warning(ARCHIVE_TIP); return }
  if ((row.childCount || 0) > 0) {
    ElMessage.warning(`「${row.name}」下还有 ${row.childCount} 个二级部门，请先删除或调整其上级部门`)
    return
  }
  const cnt = row.level === 2 ? (row.memberCount || 0) : (row.totalMemberCount || 0)
  if (cnt > 0) {
    ElMessage.warning(`「${row.name}」下还有 ${cnt} 名在职人员，不能删除；如需下线请改用「停用」`)
    return
  }
  await ElMessageBox.confirm(`确认删除部门「${row.name}」？`, '删除确认', { type: 'warning', confirmButtonText: '删除' })
  await api.department.delete(row.id)
  ElMessage.success('已删除')
  await load()
}

const toggle = async (row) => {
  if (isArchive(row)) { ElMessage.warning(ARCHIVE_TIP); return }
  await api.department.save({ id: row.id, name: row.name, sort: row.sort,
    enabled: row.enabled === 1 ? 0 : 1, parentId: row.parentId ?? null })
  ElMessage.success(row.enabled === 1 ? '已停用' : '已启用')
  if (row.enabled === 1 && (row.childCount || 0) > 0) {
    ElMessage.info('其下二级部门已一并停用')
  }
  load()
}

// —— 全局免考勤人员清单（点击左侧统计条数字展示跨部门名单及说明） ——
const exemptListVisible = ref(false)
const exemptListLoading = ref(false)
const openExemptList = async () => {
  exemptListVisible.value = true
  exemptListLoading.value = true
  try {
    const r = await api.person.page({ page: 1, size: 500, exempt: true })
    exemptPersons.value = (r && r.records) || []
  } catch (e) { exemptPersons.value = [] } finally { exemptListLoading.value = false }
}

// —— 历史记录部门校正 ——
const openFix = async () => {
  fixLoading.value = true
  fixVisible.value = true
  try { fixDiff.value = await api.department.fixPreview() } finally { fixLoading.value = false }
}
const totalDiff = () => fixDiff.value.reduce((s, x) => s + (x.cnt || 0), 0)

const doFix = async () => {
  await ElMessageBox.confirm(
    `确认把 ${totalDiff()} 条历史记录的部门对齐到人员档案当前部门？此操作不可撤销（可在操作审计中查到执行记录）。`,
    '校正确认', { type: 'warning', confirmButtonText: '执行校正' })
  fixing.value = true
  try {
    const r = await api.department.fixRecords()
    ElMessage.success(`校正完成：已修正 ${r.fixed} 条打卡记录` + (r.dailyFixed ? `、${r.dailyFixed} 条日汇总` : ''))
    fixVisible.value = false
    load()
  } finally { fixing.value = false }
}

onMounted(load)
</script>

<template>
  <div>
    <div class="page-top">
      <el-alert type="info" :closable="false" style="flex:1"
        title="部门清单是全系统的部门唯一来源：支持一级/二级两层，人员归口到具体部门（挂二级即存二级名）。点击左侧部门，即可在右侧直接维护该部门人员；选一级部门时自动包含其下所有二级部门。"
        description="二级部门下不能再建子部门；有在职人员或下级部门的不能删除，只能停用（停用一级会一并停用其下二级）。「数据保留人员」为系统固定部门，不可编辑、停用或删除；人员转入后自动登记离职，不再纳入打卡考勤统计（历史记录照常保留）。" />
      <el-button v-perm="'department.edit'" type="warning" plain class="fix-entry" @click="openFix">历史记录部门校正</el-button>
    </div>

    <div class="dept-layout">
      <!-- 左侧：部门树（一级 + 可展开的二级） -->
      <el-card shadow="never" class="dept-card">
        <template #header>
          <div class="dept-card__header">
            <span>部门清单（{{ list.length }} 个）</span>
            <el-button v-perm="'department.edit'" type="primary" size="small" @click="openCreate()">新增部门</el-button>
          </div>
        </template>
        <div v-if="allStats" class="dept-global-stats">
          <el-tooltip content="全系统在职在册人数，不含离职、停用、已删除，也不含已归入「数据保留人员」固定部门的人员（转入即自动登记离职）；总人数（在职） − 免考勤 = 当日应参与打卡人数" placement="top">
            <span>总人数（在职） <b>{{ allStats.active }}</b></span>
          </el-tooltip>
          · 免考勤 <b class="is-clickable" title="点击查看当前生效的免考勤人员" @click="openExemptList">{{ allStats.exempt || 0 }}</b>
        </div>
        <div v-loading="loading" class="dept-list">
          <template v-for="root in tree" :key="root.id">
            <div class="dept-item dept-item--root"
              :class="{ 'is-selected': root.name === selectedDept }"
              @click="selectDept(root)">
              <button v-if="root.children.length" type="button" class="dept-item__arrow"
                :aria-label="expandable(root.id) ? '收起二级部门' : '展开二级部门'"
                @click.stop="toggleExpand(root.id)">
                {{ expandable(root.id) ? '▾' : '▸' }}
              </button>
              <span v-else class="dept-item__arrow is-placeholder"></span>
              <div class="dept-item__main">
                <el-link type="primary" :underline="false" class="dept-item__name"
                  :title="root.name" @click.stop="selectDept(root)">{{ root.name }}</el-link>
                <span v-if="root.children.length" class="dept-item__sub" :title="`${root.children.length} 个二级部门`">
                  {{ root.children.length }} 个下级
                </span>
                <span v-if="isArchive(root)" class="dept-item__lock"
                  title="系统固定部门：不可编辑、停用或删除；人员转入后自动登记离职，不再纳入打卡考勤统计">固定</span>
                <span class="dept-item__count" :title="`含下级在职 ${root.totalMemberCount} 人`">{{ root.totalMemberCount }}</span>
                <span class="dept-item__dot" :class="root.enabled === 1 ? 'is-on' : 'is-off'"
                  :title="root.enabled === 1 ? '启用' : '停用'"></span>
              </div>
              <el-dropdown v-if="canDeptEdit() && !isArchive(root)" trigger="click" @command="cmd => onDeptCommand(cmd, root)">
                <button type="button" class="dept-item__more" aria-label="部门操作" @click.stop>···</button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item command="child" :disabled="root.enabled !== 1">新增二级部门</el-dropdown-item>
                    <el-dropdown-item command="edit">编辑</el-dropdown-item>
                    <el-dropdown-item command="toggle">{{ root.enabled === 1 ? '停用' : '启用' }}</el-dropdown-item>
                    <el-dropdown-item command="remove" divided :disabled="(root.childCount || 0) > 0 || (root.totalMemberCount || 0) > 0">删除</el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </div>
            <template v-if="expandable(root.id)">
              <div v-for="child in root.children" :key="child.id" class="dept-item dept-item--child"
                :class="{ 'is-selected': child.name === selectedDept }"
                @click="selectDept(child)">
                <span class="dept-item__branch">└</span>
                <div class="dept-item__main">
                  <el-link type="primary" :underline="false" class="dept-item__name"
                    :title="child.name" @click.stop="selectDept(child)">{{ child.name }}</el-link>
                  <span v-if="isArchive(child)" class="dept-item__lock"
                    title="系统固定部门：不可编辑、停用或删除；人员转入后自动登记离职，不再纳入打卡考勤统计">固定</span>
                  <span class="dept-item__count" :title="`在职 ${child.memberCount} 人`">{{ child.memberCount }}</span>
                  <span class="dept-item__dot" :class="child.enabled === 1 ? 'is-on' : 'is-off'"
                    :title="child.enabled === 1 ? '启用' : '停用'"></span>
                </div>
                <el-dropdown v-if="canDeptEdit() && !isArchive(child)" trigger="click" @command="cmd => onDeptCommand(cmd, child)">
                  <button type="button" class="dept-item__more" aria-label="部门操作" @click.stop>···</button>
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item command="edit">编辑 / 调整上级</el-dropdown-item>
                      <el-dropdown-item command="toggle">{{ child.enabled === 1 ? '停用' : '启用' }}</el-dropdown-item>
                      <el-dropdown-item command="remove" divided :disabled="(child.memberCount || 0) > 0">删除</el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
              </div>
            </template>
          </template>
          <el-empty v-if="!tree.length" description="暂无部门" :image-size="60" />
        </div>
      </el-card>

      <!-- 右侧：所选部门人员（就地编辑） -->
      <el-card shadow="never" class="person-card">
        <template #header>
          <div style="display:flex;justify-content:space-between;align-items:center;gap:10px">
            <span>{{ selectedDept ? `「${selectedDept}」人员维护` : '部门人员' }}</span>
            <span v-if="selectedRow && selectedRow.level === 1 && (selectedRow.childCount || 0) > 0"
              style="font-size:12px;color:#909399">
              含下级 {{ selectedRow.childCount }} 个二级部门（在职 {{ selectedRow.totalMemberCount }} 人）
            </span>
            <span v-else-if="selectedDept" style="font-size:12px;color:#909399">
              可直接编辑、离职/停用、启停与恢复，无需切换页面
            </span>
          </div>
        </template>
        <el-empty v-if="!selectedDept" description="请在左侧选择一个部门" />
        <PersonManagePanel v-else ref="personPanelRef" :department="selectedDept" @changed="onPersonChanged" />
      </el-card>
    </div>

    <!-- 全局免考勤人员清单：点击左侧统计条数字打开 -->
    <el-dialog v-model="exemptListVisible" title="当前免考勤人员" width="880px">
      <el-alert type="info" :closable="false" style="margin-bottom:12px;font-size:12px"
        title="以下为当前生效的免考勤人员（在职且今天落在免考勤区间内），直接列出每人的免考勤区间与批准说明；免考勤期间不计入应出勤与考核，在职身份与人数不变。" />
      <el-table :data="exemptPersons" border stripe size="small" v-loading="exemptListLoading" max-height="420">
        <el-table-column prop="name" label="姓名" width="100" />
        <el-table-column prop="attNumber" label="考勤号码" width="105" />
        <el-table-column prop="department" label="部门" min-width="130" />
        <el-table-column label="免考勤区间" min-width="180">
          <template #default="{row}">{{ (row.exemptStart || '不限') + ' ~ ' + (row.exemptEnd || '长期') }}</template>
        </el-table-column>
        <el-table-column label="免考勤说明" min-width="230">
          <template #default="{row}">
            <span class="exempt-reason-full">{{ row.exemptReason || '未填写说明' }}</span>
          </template>
        </el-table-column>
      </el-table>
      <template #footer>
        <el-button @click="exemptListVisible = false">关闭</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="editVisible" :title="form.id ? '编辑部门' : (form.parentId !== '0' ? '新增二级部门' : '新增部门')" width="440px">
      <el-form label-width="90px">
        <el-form-item label="名称" required>
          <el-input v-model="form.name" maxlength="50" placeholder="如：平台服务股" />
        </el-form-item>
        <el-form-item label="上级部门">
          <el-select v-model="form.parentId" :disabled="parentSelectDisabled" style="width:100%" placeholder="请选择">
            <el-option value="0" label="无（一级部门）" />
            <el-option v-for="d in rootOptions" :key="d.id" :value="d.id"
              :label="form.id === d.id ? `${d.name}（当前部门，不可选）` : d.name"
              :disabled="form.id === d.id" />
          </el-select>
          <div v-if="parentSelectDisabled" class="form-hint">
            {{ parentLocked ? '已指定上级部门' : '该部门下已有二级部门，不能改为二级（不支持三级）' }}
          </div>
          <div v-else-if="form.id && editingRow?.parentId != null && form.parentId === '0'" class="form-hint">
            保存后将转为一级部门
          </div>
        </el-form-item>
        <el-form-item label="排序">
          <el-input-number v-model="form.sort" :min="1" :max="999" />
          <div class="form-hint">数字越小越靠前，1 为最前；修改后同上级其余部门自动顺位，序号保持连续</div>
        </el-form-item>
        <el-form-item v-if="form.id" label="状态">
          <el-switch v-model="form.enabled" :active-value="1" :inactive-value="0" active-text="启用" inactive-text="停用" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="fixVisible" title="历史记录部门校正" width="560px">
      <div v-loading="fixLoading">
        <el-alert v-if="!fixDiff.length" type="success" :closable="false"
          title="没有需要校正的数据：所有历史记录的部门都已与人员档案一致。" />
        <template v-else>
          <el-alert type="warning" :closable="false" style="margin-bottom:10px"
            :title="`发现 ${totalDiff()} 条历史记录的部门与人员档案当前部门不一致，可一键对齐。`"
            description="档案仍在「数据保留人员」的归档人员不参与校正（归档不等于调岗，其历史记录保留原部门）。" />
          <el-table :data="fixDiff" border size="small" max-height="300">
            <el-table-column prop="recordDept" label="记录上现在的部门" min-width="150" />
            <el-table-column prop="personDept" label="档案部门（将改为）" min-width="150" />
            <el-table-column prop="cnt" label="记录条数" width="90" align="center" />
          </el-table>
          <el-button v-perm="'department.edit'" type="danger" style="margin-top:12px" :loading="fixing" @click="doFix">执行校正（{{ totalDiff() }} 条）</el-button>
        </template>
      </div>
    </el-dialog>
  </div>
</template>

<style scoped>
.page-top { display:flex;gap:12px;align-items:flex-start;margin-bottom:12px; }
.fix-entry { flex:none;margin-top:3px; }
.dept-layout { display:flex;gap:14px;align-items:flex-start; }
.dept-card { width:340px;flex:none; }
.dept-card__header { display:flex;justify-content:space-between;align-items:center;gap:8px; }
.person-card { flex:1;min-width:0; }

.dept-global-stats {
  font-size:11px;line-height:1.5;color:var(--el-text-color-secondary);
  background-color:var(--el-fill-color-light);border-radius:5px;padding:5px 8px;margin-bottom:8px;
}
.dept-global-stats b { color:var(--el-text-color-primary);font-weight:600; }
.dept-global-stats b.is-clickable { color:var(--el-color-primary);cursor:pointer;text-decoration:underline dotted;text-underline-offset:2px; }
.dept-global-stats b.is-clickable:hover { color:var(--el-color-primary-light-3); }
.exempt-reason-full { white-space:normal;word-break:break-word;line-height:1.5; }
.dept-list { max-height:calc(100vh - 230px);overflow-y:auto;margin:0 -16px;padding:0 8px; }
.dept-item {
  display:flex;align-items:center;gap:4px;min-height:40px;padding:0 8px 0 6px;
  border-left:3px solid transparent;border-radius:6px;cursor:pointer;
  transition:background-color 150ms ease;
}
.dept-item:hover { background-color:var(--el-fill-color-light); }
.dept-item.is-selected {
  background-color:var(--el-color-primary-light-9);
  border-left-color:var(--el-color-primary);
}
.dept-item--child { padding-left:14px;min-height:36px; }
.dept-item__arrow {
  flex:none;width:18px;height:22px;border:0;background:transparent;cursor:pointer;
  color:var(--el-text-color-secondary);font-size:12px;line-height:1;padding:0;
}
.dept-item__arrow.is-placeholder { cursor:default; }
.dept-item__branch { flex:none;width:16px;text-align:center;color:var(--el-text-color-placeholder);font-size:12px; }
.dept-item__main { flex:1;min-width:0;display:flex;align-items:center;gap:6px; }
.dept-item--child .dept-item__name { font-weight:400;color:var(--el-text-color-regular); }
.dept-item__name {
  flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;
  font-weight:500;font-size:13px;
}
.dept-item__name :deep(.el-link__inner) { display:block;overflow:hidden;text-overflow:ellipsis;white-space:nowrap; }
.dept-item__sub {
  flex:none;font-size:11px;color:var(--el-text-color-secondary);
  background-color:var(--el-fill-color-light);border-radius:8px;padding:0 5px;line-height:17px;
}
.dept-item__lock {
  flex:none;font-size:11px;line-height:17px;padding:0 5px;border-radius:8px;
  color:var(--el-color-warning);background-color:var(--el-color-warning-light-9);
  border:1px solid var(--el-color-warning-light-5);cursor:default;
}
.dept-item__count {
  flex:none;min-width:22px;text-align:center;padding:1px 6px;border-radius:10px;
  background-color:var(--el-fill-color-light);color:var(--el-text-color-secondary);
  font-size:12px;line-height:18px;
}
.dept-item.is-selected .dept-item__count {
  background-color:var(--el-color-primary-light-8);color:var(--el-color-primary);
}
.dept-item__dot { flex:none;width:7px;height:7px;border-radius:50%; }
.dept-item__dot.is-on { background-color:var(--el-color-success); }
.dept-item__dot.is-off { background-color:var(--el-text-color-placeholder); }
.dept-item__more {
  flex:none;width:24px;height:24px;border:0;background:transparent;cursor:pointer;
  color:var(--el-text-color-secondary);border-radius:4px;opacity:0;line-height:1;
}
.dept-item:hover .dept-item__more,
.dept-item.is-selected .dept-item__more,
.dept-item__more:focus-visible { opacity:1; }
.dept-item__more:hover { background-color:var(--el-fill-color);color:var(--el-color-primary); }
.form-hint { font-size:12px;color:var(--el-text-color-secondary);line-height:1.4;margin-top:4px; }

@media (max-width:900px) {
  .dept-layout { flex-direction:column; }
  .dept-card { width:100%; }
  .dept-list { max-height:260px; }
}
</style>
