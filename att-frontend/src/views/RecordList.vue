<template>
  <el-card shadow="never">
    <!-- 查询条件：常用条件一行 + 操作按钮右对齐；低频条件收进「更多筛选」独立面板 -->
    <div class="rf-panel">
      <div class="rf-row">
        <div class="rf-item">
          <span class="rf-label">姓名</span>
          <el-input v-model="query.personName" placeholder="支持模糊查询" style="width:120px" clearable @keyup.enter="search" />
        </div>
        <div class="rf-item">
          <span class="rf-label">部门</span>
          <el-select v-model="query.department" placeholder="全部部门" clearable filterable style="width:140px">
            <el-option v-for="d in departments" :key="d" :label="d" :value="d" />
          </el-select>
        </div>
        <div class="rf-item">
          <el-tooltip content="日历中蓝色加粗的日期表示当天有考勤数据" placement="top">
            <span class="rf-label rf-label-help">日期</span>
          </el-tooltip>
          <div class="rf-date">
            <el-date-picker
              v-model="query.startDate"
              type="date"
              value-format="YYYY-MM-DD"
              placeholder="开始日期"
              style="width:120px"
              popper-class="att-date-popper"
              @panel-change="markCalendarBold"
              @visible-change="(v) => v && markCalendarBold()"
              @change="onDateChange"
            />
            <span class="rf-sep">至</span>
            <el-date-picker
              v-model="query.endDate"
              type="date"
              value-format="YYYY-MM-DD"
              placeholder="结束日期"
              style="width:120px"
              popper-class="att-date-popper"
              @panel-change="markCalendarBold"
              @visible-change="(v) => v && markCalendarBold()"
              @change="onDateChange"
            />
          </div>
        </div>
        <div class="rf-item">
          <span class="rf-label">快捷</span>
          <el-select :model-value="activePreset" placeholder="选择日期" clearable style="width:108px"
            @update:model-value="pickPreset">
            <el-option v-for="b in datePresets" :key="b.key" :label="b.label" :value="b.key" />
          </el-select>
        </div>
        <div class="rf-actions">
          <el-button type="primary" @click="search">查询</el-button>
          <el-button @click="reset">重置</el-button>
          <el-button v-perm="'record.export'" type="success" plain @click="exportVisible = true">导出Excel</el-button>
          <el-button link type="primary" class="rf-adv-toggle" :class="{ open: advOpen }" @click="advOpen = !advOpen">
            {{ advOpen ? '收起筛选' : '更多筛选' }}
            <el-icon class="rf-adv-arrow"><ArrowDown /></el-icon>
          </el-button>
        </div>
      </div>

      <div v-if="advOpen" class="rf-adv">
        <div class="rf-item">
          <span class="rf-label">考勤号码</span>
          <el-input v-model="query.attNumber" placeholder="精确查询" style="width:130px" clearable @keyup.enter="search" />
        </div>
        <div class="rf-item">
          <span class="rf-label">考勤动作</span>
          <el-select v-model="query.punchType" placeholder="全部动作" clearable style="width:130px">
            <el-option label="上午签到" value="MORNING_IN" />
            <el-option label="下午签到" value="AFTERNOON_IN" />
            <el-option label="下午下班" value="AFTERNOON_OUT" />
          </el-select>
        </div>
        <el-tooltip content="离职人员在其离职日期之后的打卡记录默认隐藏（历史数据仍保留）；打开后可查看全部" placement="top">
          <el-checkbox v-model="query.showDeparted" @change="search">显示离职后记录</el-checkbox>
        </el-tooltip>
        <el-tooltip content="免考勤人员默认不补「全天未打卡」缺卡行（与日汇总一致）；打开后可查看带「免考勤」标签与区间/说明的豁免记录" placement="top">
          <el-checkbox v-model="query.showExempt" @change="search">显示免考勤</el-checkbox>
        </el-tooltip>
      </div>
    </div>

    <!-- 同步延迟说明：轻量提示条（文案按当前生效配置动态生成） -->
    <div v-if="syncNotice" class="rf-sync">
      <el-icon><InfoFilled /></el-icon>
      <span>{{ syncNotice }}</span>
    </div>

    <!-- 表格工具栏：左=视图切换 + 筛选方案；右=表格密度 + 操作提示 -->
    <div class="list-toolbar record-toolbar">
      <div class="rt-left">
        <el-radio-group v-model="query.groupByDay" size="small" @change="search">
          <el-radio-button :value="true">按天合并</el-radio-button>
          <el-radio-button :value="false">逐条明细</el-radio-button>
        </el-radio-group>
        <span class="rt-divider"></span>
        <el-select v-model="schemeName" size="small" placeholder="筛选方案" clearable style="width:140px"
          @change="applyScheme">
          <el-option v-for="s in savedSchemes" :key="s.name" :label="s.name" :value="s.name" />
        </el-select>
        <el-button size="small" plain @click="saveScheme">保存当前筛选</el-button>
        <el-button v-if="schemeName" size="small" link type="danger" @click="removeScheme">删除方案</el-button>
      </div>
      <div class="rt-right">
        <span class="rt-muted">表格密度</span>
        <el-radio-group v-model="tableSize" size="small" @change="onTableSizeChange">
          <el-radio-button label="small">紧凑</el-radio-button>
          <el-radio-button label="default">宽松</el-radio-button>
        </el-radio-group>
        <el-button size="small" link type="primary" @click="showHelp = !showHelp">
          {{ showHelp ? '收起操作提示' : '操作提示' }}
        </el-button>
      </div>
    </div>

    <el-alert v-if="showHelp" type="info" closable style="margin-bottom:12px" @close="showHelp = false">
      <template #title>
        <span v-if="isSuper"><span style="color:#f56c6c;font-weight:500">缺卡行</span>可「补卡」；有打卡的记录，<span style="color:#409eff;font-weight:500">点击打卡时间</span>即可修改时间或设为缺卡（需管理员权限）。免考勤人员默认不补缺卡行，可在「更多筛选」中勾选「显示免考勤」查看区间与说明。更完整的异常列表请看「异常考勤」页。删除后的记录进入回收站，30 天内可恢复。</span>
        <span v-else><span style="color:#f56c6c;font-weight:500">缺卡 / 迟到</span>等异常记录请到「异常考勤」页处置；免考勤人员默认不补缺卡行，如需核对可在「更多筛选」中勾选「显示免考勤」查看区间与说明。记录按规则实时判定。</span>
      </template>
    </el-alert>

    <FilterChips :items="recordFilterChips" />

    <!-- 管理员批量操作（按各自权限点显隐，互不覆盖） -->
    <div v-if="hasPerm('record.delete') || hasPerm('record.restore') || canEditTime" style="margin-bottom:8px;display:flex;align-items:center;gap:10px;flex-wrap:wrap">
      <el-button v-perm="'record.delete'" type="danger" plain size="small" :disabled="!selectedRows.length" @click="deleteSelected">
        删除选中{{ selectedRows.length ? `（${selectedRows.length} 条）` : '' }}
      </el-button>
      <el-button v-perm="'record.delete'" type="danger" plain size="small" @click="deleteByFilter">按筛选条件批量删除</el-button>
      <el-button v-perm="'record.restore'" size="small" plain @click="openRecycle">回收站</el-button>
      <el-button v-if="hasPerm('record.time.edit')" type="warning" plain size="small" @click="recalcTypes">按当前规则重算打卡类型</el-button>
      <span style="color:#909399;font-size:12px">勾选仅对当前页有效；删除的记录先进入回收站（30 天内可恢复）</span>
    </div>

    <!-- 打卡时刻默认不显示：逐条点击按需查看，逐条留痕 -->
    <div v-if="canPeekTime" class="peek-hint">
      打卡时刻默认不显示，可点「查看」逐条获取；个人打卡时刻，请勿外传（每次查看都会记入操作审计）。
    </div>

    <el-table :data="tableData" border stripe :size="tableSize" v-loading="loading" @selection-change="onSelectionChange">
      <el-table-column v-if="hasPerm('record.delete')" type="selection" width="42" :selectable="(row) => !row.absent" />
      <el-table-column prop="personName" label="姓名" width="120" fixed>
        <template #default="{row}">
          <span>{{ row.personName }}</span>
          <!-- 打卡记录是历史事实，人员档案可能已删除：不标出来就会变成"查不到的人" -->
          <el-tooltip v-if="row.personState" :content="personStateTip(row)" placement="top">
            <el-tag size="small" style="margin-left:4px"
              :type="row.personState === 'MISSING' ? 'danger' : row.personState === 'DELETED' ? 'warning' : 'info'">
              {{ row.personStateText }}
            </el-tag>
          </el-tooltip>
          <el-tooltip v-if="row.exemptOnDay" :content="exemptTip(row)" placement="top">
            <el-tag size="small" type="info" effect="plain" style="margin-left:4px">免考勤</el-tag>
          </el-tooltip>
        </template>
      </el-table-column>
      <el-table-column prop="attNumber" label="考勤号码" width="84" />
      <el-table-column prop="department" label="部门" min-width="104" show-overflow-tooltip />
      <el-table-column v-if="query.groupByDay" label="日期" width="100" sortable prop="day">
        <template #default="{row}">
          <div>{{ row.day }}</div>
          <div style="font-size:11px;color:#909399;line-height:15px">{{ weekdayText(row.day) }}</div>
        </template>
      </el-table-column>
      <!-- 打卡明细（精确打卡时刻）仅超级管理员可见（2026-12-22）：普通角色看不到该列，
           状态列仅显示判定结论，避免从打卡时刻反推白名单人员 -->
      <el-table-column v-if="isSuper" :label="query.groupByDay ? '打卡明细' : '打卡时间'" :width="query.groupByDay ? 175 : 150" sortable>
        <template #default="{row}">
          <template v-if="query.groupByDay">
            <div v-if="row.absent">
              <el-tag v-if="row.exemptOnDay" type="info" size="small">免考勤</el-tag>
              <el-tag v-else type="danger" size="small">全天未打卡</el-tag>
            </div>
            <template v-else>
              <div v-for="p in row.punches || []" :key="p.id" class="punch-line">
                <span v-if="canEditTime" class="punch-time-editable"
                  title="点击修改打卡时间或设为缺卡"
                  @click="openPunchEdit(row.personName, row.attNumber, p)">{{ fmtHM2(p.time) }}</span>
                <template v-else>{{ fmtHM2(p.time) }}</template>
                <span :style="punchStyle(p.punchType)">{{ punchTypeText(p.punchType) }}</span>
              </div>
              <div v-if="!row.punches || !row.punches.length" style="color:#c0c4cc">-</div>
            </template>
          </template>
          <template v-else>
            <span v-if="canEditTime" class="punch-time-editable"
              title="点击修改打卡时间或设为缺卡"
              @click="openPunchEdit(row.personName, row.attNumber, { id: row.id, time: row.punchTime, punchType: row.punchType })">{{ fmtDateTime(row.punchTime) }}</span>
            <template v-else>{{ fmtDateTime(row.punchTime) }}</template>
          </template>
        </template>
      </el-table-column>
      <!-- 打卡时刻按需查看（仅考勤管理员且系统管理员已开启开关）：默认不显示精确时刻，
           点「查看」才按记录逐条调用单点接口取这一条的时刻，服务端二次校验开关与角色并写操作审计 -->
      <el-table-column v-if="canPeekTime" label="打卡时刻" :width="query.groupByDay ? 175 : 150">
        <template #default="{row}">
          <template v-if="query.groupByDay">
            <div v-if="row.absent" style="color:#c0c4cc">-</div>
            <template v-else>
              <div v-for="p in row.punches || []" :key="p.id" class="punch-line">
                <span v-if="revealedTimes[p.id]" class="peek-time">{{ fmtHM2(revealedTimes[p.id]) }}</span>
                <el-button v-else link type="primary" size="small" :loading="!!peekBusy[p.id]"
                  @click="peekPunchTime(p.id)">查看</el-button>
                <span :style="punchStyle(p.punchType)">{{ punchTypeText(p.punchType) }}</span>
              </div>
              <div v-if="!row.punches || !row.punches.length" style="color:#c0c4cc">-</div>
            </template>
          </template>
          <template v-else>
            <span v-if="revealedTimes[row.id]" class="peek-time">{{ fmtDateTime(revealedTimes[row.id]) }}</span>
            <el-button v-else-if="row.id" link type="primary" size="small" :loading="!!peekBusy[row.id]"
              @click="peekPunchTime(row.id)">查看</el-button>
            <span v-else style="color:#c0c4cc">-</span>
          </template>
        </template>
      </el-table-column>
      <el-table-column v-if="!query.groupByDay" label="考勤动作" width="95">
        <template #default="{row}">
          <span :style="punchStyle(row.punchType)">{{ punchTypeText(row.punchType) }}</span>
        </template>
      </el-table-column>
      <!-- 状态列：按考勤规则时段动态生成，每列独立状态并显示实际打卡时间 -->
      <el-table-column v-for="col in pointCols" :key="colKey(col)" min-width="118">
        <template #header>
          <div>{{ col.name }}</div>
          <div style="font-size:11px;color:#909399;font-weight:normal">{{ fmtHM(col.start) }} - {{ fmtHM(col.end) }}</div>
        </template>
        <template #default="{row}">
          <template v-if="ptOf(row, col)">
            <el-tooltip :disabled="!ptOf(row, col).fixed && ptOf(row, col).status !== 'EXEMPT'"
              :content="ptOf(row, col).status === 'EXEMPT' ? exemptTip(row) : fixTip(ptOf(row, col))" placement="top">
              <el-tag :type="ptTag(ptOf(row, col).status)" size="small" :effect="ptOf(row, col).fixed ? 'plain' : 'light'">
                {{ ptText(ptOf(row, col).status) }}{{ ptOf(row, col).fixed ? '·已修正' : '' }}
              </el-tag>
            </el-tooltip>
            <div class="pt-time">{{ ptOf(row, col).punchTime ? fmtHM2(ptOf(row, col).punchTime) : '' }}</div>
            <el-button v-if="canFix && !ptOf(row, col).fixed && isAbnormal(ptOf(row, col).status)" link type="primary" size="small" @click="openFix(row, col)">修正</el-button>
            <el-button v-else-if="canFix && ptOf(row, col).fixed" link type="info" size="small" @click="cancelFixPoint(row, col)">撤销</el-button>
          </template>
          <span v-else style="color:#c0c4cc">-</span>
        </template>
      </el-table-column>
      <!-- 超管专有：设备信息四字段合并为一列（2026-12-22 改版），避免 4 列定宽把表格挤出横向滚动 -->
      <el-table-column v-if="isSuper" label="设备信息" width="180">
        <template #default="{row}">
          <template v-if="row.source || row.rawStatus || row.machineNo || row.compareMethod">
            <div class="dev-line">
              <el-tag v-if="row.source" :type="sourceTag(row.source)" size="small" effect="plain">{{ sourceText(row.source) }}</el-tag>
              <span class="dev-sub">{{ row.rawStatus || '-' }}</span>
            </div>
            <div class="dev-sub">{{ row.machineNo || '-' }} · {{ row.compareMethod || '—' }}</div>
          </template>
          <span v-else style="color:#c0c4cc">-</span>
        </template>
      </el-table-column>
      <el-table-column v-if="hasPerm('record.delete') || canEditTime" label="操作" width="104" fixed="right">
        <template #default="{row}">
          <el-button v-if="row.absent && canEditTime" link type="success"
            size="small" @click="openSupplement(row)">补卡</el-button>
          <el-button v-if="!row.absent && hasPerm('record.delete')" link type="danger" size="small" @click="deleteRow(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-pagination style="margin-top:16px;justify-content:flex-end;display:flex"
      v-model:current-page="query.page" v-model:page-size="query.size"
      :page-sizes="[20, 50, 100, 200, 500]" :total="total"
      layout="total, sizes, prev, pager, next" @current-change="loadData" @size-change="onSizeChange" />

    <ExportDialog v-model="exportVisible" title="导出打卡记录"
      :scope-text="exportScopeText" :show-mode="true" :default-mode="query.groupByDay ? 'SIMPLE' : 'DAY'"
      :default-start="query.startDate" :default-end="query.endDate" :on-confirm="doExport" />

    <!-- 考勤修正弹窗：类型 + 原因（原因必填，留痕） -->
    <el-dialog v-model="fixVisible" title="考勤修正" width="440px">
      <div v-if="fixRow && fixCol" style="margin-bottom:12px;color:#606266;font-size:13px">
        {{ fixRow.personName }}（{{ fixRow.attNumber }}）
        {{ fixRow.day || String(fixRow.punchTime).slice(0, 10) }}
        「{{ fixCol.name }}」修正为正常
      </div>
      <el-form label-width="80px">
        <el-form-item label="修正类型">
          <el-radio-group v-model="fixForm.fixType">
            <el-radio v-for="t in fixTypes" :key="t" :value="t">{{ t }}</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="修正原因">
          <el-input v-model="fixForm.remark" type="textarea" :rows="3"
            placeholder="必填。如：外出开会，下班未回单位打卡 / 事假已批准 / 设备故障漏打卡，已核实" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="fixVisible = false">取消</el-button>
        <el-button type="primary" @click="submitFix">确认修正</el-button>
      </template>
    </el-dialog>

    <!-- 补卡（管理员）：给缺卡人员新增一条打卡记录。与「点击打卡时间编辑」互补——编辑要求原记录存在 -->
    <el-dialog v-model="suppVisible" title="补卡（新增打卡记录）" width="460px">
      <div v-if="suppRow" style="margin-bottom:12px;color:#606266;font-size:13px">
        {{ suppRow.personName }}（{{ suppRow.attNumber }}）{{ suppRow.day }}
        <span style="color:#f56c6c">当天无任何打卡</span>
      </div>
      <el-form label-width="90px">
        <el-form-item label="打卡时刻">
          <el-time-picker v-model="suppForm.time" format="HH:mm:ss" value-format="HH:mm:ss"
            placeholder="选择时刻" style="width:160px" />
          <span style="margin-left:8px;font-size:12px;color:#909399">需落在规则窗口内</span>
        </el-form-item>
        <el-form-item label="补卡原因">
          <el-input v-model="suppForm.reason" type="textarea" :rows="3"
            placeholder="必填。如：单位组织外出活动未回单位刷卡，已核实 / 设备漏采" />
        </el-form-item>
      </el-form>
      <el-alert type="info" :closable="false" style="font-size:12px"
        title="补卡会真实新增一条记录（来源标记为「补卡」），参与判定、日汇总与导出；窗口外的时刻不参与判定，会被拒绝。" />
      <template #footer>
        <el-button @click="suppVisible = false">取消</el-button>
        <el-button type="primary" :loading="suppSaving" @click="submitSupplement">确认补卡</el-button>
      </template>
    </el-dialog>

    <!-- 直接编辑：点修正即可同时改打卡时间与考勤状态 -->
    <el-dialog v-model="editVisible" title="编辑考勤（直接编辑）" width="480px">
      <div v-if="editRow && editCol" style="margin-bottom:12px;color:#606266;font-size:13px">
        {{ editRow.personName }}（{{ editRow.attNumber }}）
        {{ editRow.day || String((ptOf(editRow, editCol) || {}).punchTime || '').slice(0, 10) }}
        「{{ editCol.name }}」
        <span style="color:#909399">
          当前：{{ ptText((ptOf(editRow, editCol) || {}).status) }}
          {{ (ptOf(editRow, editCol) || {}).punchTime ? fmtHM2((ptOf(editRow, editCol) || {}).punchTime) : '无打卡' }}
        </span>
      </div>
      <el-form label-width="90px">
        <el-form-item label="打卡时间">
          <el-time-picker v-model="editForm.time" format="HH:mm:ss" value-format="HH:mm:ss"
            placeholder="留空则不改时间" clearable style="width:160px" />
          <span style="margin-left:8px;font-size:12px;color:#909399">无记录时自动补卡</span>
        </el-form-item>
        <el-form-item label="考勤状态">
          <el-select v-model="editForm.status" style="width:160px">
            <el-option label="正常" value="NORMAL" />
            <el-option label="外出" value="外出" />
            <el-option label="开会" value="开会" />
            <el-option label="请假" value="请假" />
            <el-option label="出差" value="出差" />
            <el-option label="缺卡" value="MISSING" />
          </el-select>
          <span style="margin-left:8px;font-size:12px;color:#909399">选「缺卡」会删除该点记录</span>
        </el-form-item>
        <el-form-item label="编辑原因">
          <el-input v-model="editForm.reason" type="textarea" :rows="3"
            placeholder="必填。如：外出活动未刷卡，已核实 / 设备故障漏采" />
        </el-form-item>
      </el-form>
      <el-alert type="warning" :closable="false" style="font-size:12px"
        title="直接编辑：时间会真实写入打卡记录，状态会写修正记录（判定视同出勤）；操作全部留审计。" />
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" :loading="editSaving" @click="submitEdit">保存</el-button>
      </template>
    </el-dialog>

    <!-- 编辑打卡记录（管理员）：点击打卡时间弹出，改时间或设为缺卡 -->
    <el-dialog v-model="timeVisible" title="编辑打卡记录" width="480px">
      <div v-if="timeRow" style="margin-bottom:12px;color:#606266;font-size:13px">
        {{ timeRow.personName }}（{{ timeRow.attNumber }}）
        <span style="color:#909399">当前：<b>{{ fmtDateTime(timeRow.punchTime) }}</b>（{{ punchTypeText(timeRow.punchType) }}）</span>
      </div>
      <el-form label-width="90px">
        <el-form-item label="处理方式">
          <el-radio-group v-model="timeForm.mode">
            <el-radio value="time">修改打卡时间</el-radio>
            <el-radio value="missing">设为缺卡（删除此条记录）</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item v-if="timeForm.mode === 'time'" label="新打卡时间">
          <el-date-picker v-model="timeForm.punchTime" type="datetime" value-format="YYYY-MM-DD HH:mm:ss"
            format="YYYY-MM-DD HH:mm:ss" placeholder="选择新的打卡时间" style="width:100%" />
        </el-form-item>
        <el-form-item label="原因">
          <el-input v-model="timeForm.reason" type="textarea" :rows="2"
            :placeholder="timeForm.mode === 'missing' ? '选填。如：设备故障重复采集，该条应作缺卡处理' : '选填，仅写入操作审计（如：设备时钟快 15 分钟，统一校正）'" />
        </el-form-item>
      </el-form>
      <el-alert :type="timeForm.mode === 'missing' ? 'warning' : 'warning'" :closable="false" style="font-size:12px"
        :title="timeForm.mode === 'missing'
          ? '设为缺卡将删除此条打卡记录，该时段按缺卡判定；如需恢复可用「补卡」。操作审计保留记录。'
          : '直接改写原始打卡时间：页面不留修改标记，日汇总按新时间重新判定（迟到/缺卡可能随之变化）。操作审计保留记录。'" />
      <template #footer>
        <el-button @click="timeVisible = false">取消</el-button>
        <el-button :type="timeForm.mode === 'missing' ? 'danger' : 'primary'"
          :loading="timeSaving" @click="submitTimeEdit">
          {{ timeForm.mode === 'missing' ? '确认设为缺卡' : '确认修改' }}
        </el-button>
      </template>
    </el-dialog>

    <!-- 按筛选条件删除前影响范围预览 -->
    <el-dialog v-model="delPreviewVisible" title="按筛选条件批量删除 · 影响范围预览" width="720px">
      <template v-if="delPreview">
        <el-alert type="warning" :closable="false" show-icon style="margin-bottom:10px"
          :title="`将删除 ${delPreview.total} 条记录（${delPreview.personCount} 人，${delPreview.minPunchTime || '-'} ~ ${delPreview.maxPunchTime || '-'}）；删除后进入回收站，30 天内可恢复。`" />
        <div style="display:flex;gap:8px;flex-wrap:wrap;margin-bottom:10px">
          <el-tag v-for="(cnt, src) in delPreview.bySource" :key="src" :type="String(src) === 'ZK_API' ? 'warning' : 'info'"
            size="small" effect="plain">
            {{ sourceLabel(src) }} {{ cnt }} 条
          </el-tag>
        </div>
        <div style="font-size:12px;color:#909399;margin-bottom:6px">样例（最多 10 条）：</div>
        <el-table :data="delPreview.samples" size="small" border max-height="260">
          <el-table-column prop="personName" label="姓名" width="100" show-overflow-tooltip />
          <el-table-column prop="attNumber" label="考勤号" width="90" />
          <el-table-column prop="punchTime" label="打卡时间" width="165" />
          <el-table-column label="来源" width="110">
            <template #default="{ row }">{{ sourceLabel(row.source) }}</template>
          </el-table-column>
          <el-table-column prop="punchType" label="类型" min-width="100" />
        </el-table>
        <el-alert v-if="delPreview.bySource && delPreview.bySource.ZK_API > 0" type="warning" :closable="false"
          style="margin-top:10px;font-size:12px"
          title="包含外部考勤投影记录：删除后镜像会标记为人工删除保留，普通同步不会复活；如需重新投影请到「外部考勤 → 同步配置」勾选本次恢复。" />
      </template>
      <template #footer>
        <el-button @click="delPreviewVisible = false">取消</el-button>
        <el-button type="danger" :loading="delDeleting" @click="confirmFilterDelete">
          确认删除 {{ delPreview ? delPreview.total : 0 }} 条
        </el-button>
      </template>
    </el-dialog>

    <!-- 回收站：删除的考勤记录 30 天内可恢复 -->
    <el-dialog v-model="recycleVisible" title="考勤记录回收站（保留 30 天）" width="880px">
      <div style="display:flex;gap:8px;align-items:center;flex-wrap:wrap;margin-bottom:10px">
        <el-input v-model="recycleKeyword" clearable placeholder="搜索姓名/考勤号/部门" style="width:240px"
          @keyup.enter="loadRecycle" />
        <el-button type="primary" plain :loading="recycleLoading" @click="recyclePage = 1; loadRecycle()">查询</el-button>
        <span style="font-size:12px;color:#909399">删除后 30 天内可恢复；恢复按原记录 ID，重复/冲突记录会自动跳过。</span>
      </div>
      <el-table :data="recycleRows" border stripe size="small" v-loading="recycleLoading" max-height="420">
        <el-table-column prop="personName" label="姓名" width="95" show-overflow-tooltip />
        <el-table-column prop="attNumber" label="考勤号" width="85" />
        <el-table-column prop="punchTime" label="打卡时间" width="165" />
        <el-table-column label="来源" width="105">
          <template #default="{ row }">{{ sourceLabel(row.source) }}</template>
        </el-table-column>
        <el-table-column prop="recycleTime" label="删除时间" width="160" />
        <el-table-column prop="deletedBy" label="删除人" width="85" />
        <el-table-column prop="deleteReason" label="原因" min-width="120" show-overflow-tooltip />
        <el-table-column label="操作" width="85" fixed="right">
          <template #default="{ row }">
            <el-button size="small" type="primary" link :loading="recycleRestoring === row.id"
              @click="restoreRecycleRow(row)">恢复</el-button>
          </template>
        </el-table-column>
      </el-table>
      <div style="display:flex;justify-content:flex-end;margin-top:10px">
        <el-pagination v-model:current-page="recyclePage" :page-size="recycleSize" :total="recycleTotal"
          layout="total, prev, pager, next" @current-change="loadRecycle" />
      </div>
    </el-dialog>
  </el-card>
</template>

<script setup>
import { ref, reactive, computed, onMounted, nextTick } from 'vue'
import { useRoute } from 'vue-router'
const route = useRoute()
import { ElMessage, ElMessageBox } from 'element-plus'
import api from '../api'
import { hasPerm } from '../utils/perm'
import dayjs from 'dayjs'
import ExportDialog from '../components/ExportDialog.vue'
import FilterChips from '../components/FilterChips.vue'

const loading = ref(false)
const tableData = ref([])
const total = ref(0)
const departments = ref([])
const availableDates = ref([])
const availableSet = ref(new Set())
const pointCols = ref([])
const activePreset = ref('last7')
const query = reactive({ page: 1, size: 20, groupByDay: true, showDeparted: false, showExempt: false, personName: '', attNumber: '', department: '', punchType: '', startDate: '', endDate: '' })
// 低频筛选（考勤号码/动作/显示离职）默认收起
const advOpen = ref(false)
// 列表规范：操作提示默认收起、表格密度记忆、筛选方案、已选条件标签
const showHelp = ref(false)
const syncNotice = ref('')
const tableSize = ref(localStorage.getItem('att_record_table_size') || 'small')
const onTableSizeChange = (v) => localStorage.setItem('att_record_table_size', v)
const schemeName = ref('')
const savedSchemes = ref([])
try { savedSchemes.value = JSON.parse(localStorage.getItem('att_record_filter_schemes') || '[]') || [] } catch (e) { savedSchemes.value = [] }
const persistSchemes = () => {
  try { localStorage.setItem('att_record_filter_schemes', JSON.stringify(savedSchemes.value)) } catch (e) { /* ignore */ }
}
const applyScheme = (name) => {
  const s = savedSchemes.value.find(x => x.name === name)
  if (!s) return
  Object.assign(query, s.query || {}, { page: 1 })
  activePreset.value = ''
  search()
}
const saveScheme = async () => {
  let value = ''
  try {
    const r = await ElMessageBox.prompt('保存当前筛选条件为方案（不含页码，可反复一键套用）', '保存筛选方案', {
      confirmButtonText: '保存', cancelButtonText: '取消',
      inputValue: schemeName.value || '',
      inputValidator: (v) => !!(v && v.trim()) || '请输入方案名称'
    })
    value = (r && r.value ? r.value : '').trim()
  } catch (e) { return }
  if (value.length > 30) { ElMessage.warning('方案名称不超过 30 个字'); return }
  const snap = { ...query, page: 1 }
  savedSchemes.value = [...savedSchemes.value.filter(x => x.name !== value), { name: value, query: snap }]
  persistSchemes()
  schemeName.value = value
  ElMessage.success(`已保存筛选方案「${value}」`)
}
const removeScheme = async () => {
  const name = schemeName.value
  if (!name) return
  try {
    await ElMessageBox.confirm(`删除筛选方案「${name}」？`, '删除方案', { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
  } catch (e) { return }
  savedSchemes.value = savedSchemes.value.filter(x => x.name !== name)
  persistSchemes()
  schemeName.value = ''
  ElMessage.success('已删除筛选方案')
}
const recordFilterChips = computed(() => {
  const items = []
  const q = query
  if (q.personName) items.push({ label: '姓名', value: q.personName })
  if (q.attNumber) items.push({ label: '考勤号', value: q.attNumber })
  if (q.department) items.push({ label: '部门', value: q.department })
  if (q.punchType) items.push({ label: '动作', value: punchTypeText(q.punchType) })
  if (q.startDate || q.endDate) items.push({ label: '日期', value: `${q.startDate || '不限'} ~ ${q.endDate || '不限'}` })
  if (q.showDeparted) items.push({ label: '范围', value: '含离职后记录', type: 'warning' })
  if (q.showExempt) items.push({ label: '范围', value: '含免考勤', type: 'info' })
  // 视图已固定在表格工具栏展示，不再重复进「当前条件」
  return items
})
const sourceLabel = (src) => ({
  DEVICE: '设备推送', AUTO: '定时自动', MANUAL: '手动补录', SUPPLEMENT: '补卡',
  EXEMPT: '免打卡', ZK_API: '外部考勤', IMPORT: '手动导入', UNKNOWN: '未知来源'
}[src] || src || '未知来源')

// 危险操作预览与删除确认
const delPreviewVisible = ref(false)
const delPreview = ref(null)
const delDeleting = ref(false)
const recycleVisible = ref(false)
const recycleLoading = ref(false)
const recycleRows = ref([])
const recycleKeyword = ref('')
const recyclePage = ref(1)
const recycleSize = ref(20)
const recycleTotal = ref(0)
const recycleRestoring = ref(null)

const openRecycle = async () => {
  recycleVisible.value = true
  recyclePage.value = 1
  await loadRecycle()
}
const loadRecycle = async () => {
  recycleLoading.value = true
  try {
    const r = await api.record.recycle({ keyword: (recycleKeyword.value || '').trim(), page: recyclePage.value, size: recycleSize.value })
    recycleRows.value = r.rows || []
    recycleTotal.value = (r.pageInfo && r.pageInfo.total) || 0
  } catch (e) { /* 拦截器已提示 */ }
  finally { recycleLoading.value = false }
}
const restoreRecycleRow = async (row) => {
  try {
    await ElMessageBox.confirm(
      `恢复 ${row.personName}（${row.attNumber}）${row.punchTime} 的打卡记录？\n\n若同人同时间已有记录会跳过，避免覆盖现有数据。`,
      '从回收站恢复', { type: 'warning', confirmButtonText: '确认恢复', cancelButtonText: '取消' })
  } catch (e) { return }
  recycleRestoring.value = row.id
  try {
    const r = await api.record.restoreRecycle([row.id])
    if (r && r.restored > 0) {
      ElMessage.success('已恢复 1 条记录')
      await Promise.all([loadRecycle(), loadData()])
    } else {
      ElMessage.warning('未恢复：同人同时间已有记录或原记录已不存在')
    }
  } catch (e) { /* 拦截器已提示 */ }
  finally { recycleRestoring.value = null }
}

// 快捷日期按钮
const datePresets = [
  { key: 'yesterday',  label: '昨天' },
  { key: 'last7',      label: '近7天' },
  { key: 'thisMonth',  label: '本月' },
  { key: 'lastMonth',  label: '上月' },
  { key: 'last3m',     label: '近3月' },
  { key: 'last6m',     label: '近半年' },
  { key: 'ytd',        label: '本年至今' },
  { key: 'lastYear',   label: '近1年' },
  { key: 'all',        label: '全部' }
]

// 快捷日期下拉：清空仅取消高亮，不改动已选日期；选中则套用区间并查询
const pickPreset = (key) => {
  if (!key) { activePreset.value = ''; return }
  applyPreset(key)
}
// 手动改日期后，快捷下拉回到「未选择」高亮（避免显示与实际区间不符的快捷名）
const onDateChange = () => { activePreset.value = '' }

const applyPreset = (key, silent = false) => {
  const now = dayjs()
  activePreset.value = key
  switch (key) {
    case 'yesterday':
      query.startDate = now.subtract(1, 'day').format('YYYY-MM-DD')
      query.endDate   = now.subtract(1, 'day').format('YYYY-MM-DD')
      break
    case 'last7':
      query.startDate = now.subtract(6, 'day').format('YYYY-MM-DD')
      query.endDate   = now.format('YYYY-MM-DD')
      break
    case 'thisMonth':
      query.startDate = now.startOf('month').format('YYYY-MM-DD')
      query.endDate   = now.format('YYYY-MM-DD')
      break
    case 'lastMonth':
      query.startDate = now.subtract(1, 'month').startOf('month').format('YYYY-MM-DD')
      query.endDate   = now.subtract(1, 'month').endOf('month').format('YYYY-MM-DD')
      break
    case 'last3m':
      query.startDate = now.subtract(3, 'month').format('YYYY-MM-DD')
      query.endDate   = now.format('YYYY-MM-DD')
      break
    case 'last6m':
      query.startDate = now.subtract(6, 'month').format('YYYY-MM-DD')
      query.endDate   = now.format('YYYY-MM-DD')
      break
    case 'ytd':
      query.startDate = now.startOf('year').format('YYYY-MM-DD')
      query.endDate   = now.format('YYYY-MM-DD')
      break
    case 'lastYear':
      query.startDate = now.subtract(1, 'year').format('YYYY-MM-DD')
      query.endDate   = now.format('YYYY-MM-DD')
      break
    case 'all':
      query.startDate = ''
      query.endDate   = ''
      break
  }
  if (!silent) search()
}

const punchTypeText = (t) => ({ MORNING_IN: '上午签到', MORNING_OUT: '上午下班', AFTERNOON_IN: '下午签到', AFTERNOON_OUT: '下午下班' }[t] || (t ? t : '-'))
const punchStyle = (t) => t === 'MORNING_IN' ? 'color:#2563eb;font-weight:600' : t === 'AFTERNOON_IN' ? 'color:#7c3aed;font-weight:600' : t === 'AFTERNOON_OUT' ? 'color:#059669;font-weight:600' : ''
const ptText = (s) => ({ NORMAL: '正常', LATE: '迟到', MISSING: '缺卡', REST: '休息', PENDING: '待打卡', EXEMPT: '免考勤' }[s] || s || '-')
const ptTag = (s) => ({ NORMAL: 'success', LATE: 'warning', MISSING: 'info', REST: 'info', PENDING: 'info', EXEMPT: 'info' }[s] || 'info')
const isAbnormal = (s) => ['LATE', 'MISSING'].includes(s)
// 免考勤标签与状态点悬停说明：生效区间 + 批准说明（exempt_reason），便于甄别
const exemptTip = (row) => {
  const range = row.exemptRange || '长期（不限起止日期）'
  const reason = row.exemptReason ? `；说明：${row.exemptReason}` : ''
  return `免考勤（${range}），不参与打卡考核${reason}`
}
// 人员档案状态说明：打卡保留但档案没了，必须讲清楚"为什么记录页有、人员管理里搜不到"
const personStateTip = (row) => ({
  DELETED: `该人员档案已被删除，打卡记录作为历史存档保留。部门汇总与出勤率不再包含此人的新记录。`,
  MISSING: `考勤号「${row.attNumber}」在人员档案中已不存在（历史遗留数据）。记录保留供对账，不参与部门汇总。`,
  LEFT: `该人员已离职或停用，这些是离职日期（含）之前的记录；离职之后的记录默认隐藏（可用上方「显示离职」开关查看）。`
}[row.personState] || '')

const sourceText = (s) => ({ DEVICE: '设备', EXEMPT: '视同出勤', AUTO: '自动(历史)', MANUAL: '手动导入', SUPPLEMENT: '补卡', ZK_API: '外部考勤' }[s] || (s ? s : '-'))
const sourceTag = (s) => ({ DEVICE: '', EXEMPT: 'danger', AUTO: 'success', MANUAL: 'warning', SUPPLEMENT: 'success', ZK_API: 'primary' }[s] || 'info')

const colKey = (c) => `${c.periodNo}_${c.kind}`
const ptOf = (row, col) => (row._pm || {})[colKey(col)]
const fmtHM = (t) => t ? String(t).substring(0, 5) : ''
const fmtHM2 = (t) => t ? String(t).replace('T', ' ').substring(11, 19) : ''
const fmtDateTime = (t) => t ? String(t).replace('T', ' ') : '-'
const weekdayText = (d) => {
  if (!d) return ''
  const names = ['周日', '周一', '周二', '周三', '周四', '周五', '周六']
  return names[dayjs(d).day()] || ''
}

// 状态点修正与撤销：以 exception.fix 权限点为准（超管固定拥有全部权限点）
const canFix = hasPerm('exception.fix')
// 设备技术字段四列（设备原始状态/机器号/比对方式/来源）：仅超级管理员可见
// 2026-12-10 用户拍板，其他权限一律不展示；属数据分级（内部技术字段）而非功能开关，故按角色判定
const attUserInfo = (() => {
  try { return JSON.parse(localStorage.getItem('att_user') || '{}') || {} } catch (e) { return {} }
})()
const isSuper = (attUserInfo.role || '') === 'ADMIN'
// 打卡时刻「按需查看」入口：仅考勤管理员（MANAGER）且系统管理员已在系统设置中开启开关时显示。
// 批量接口对非超管恒定不下发时刻，点「查看」才走单点接口取当条时刻（服务端二次校验开关+角色并留痕）。
const canPeekTime = attUserInfo.role === 'MANAGER' && attUserInfo.punchTimeVisible === true
// 改打卡时间：独立权限点 record.time.edit，默认仅超管持有
const canEditTime = hasPerm('record.time.edit')

// ===== 打卡时刻按需查看（仅 MANAGER + 开关已开启）：一次只取一条，结果只留在当前页面内存 =====
// 列表/按天等批量接口对非超管恒定为 null；这里点「查看」才走单点接口向服务端取当条时刻（服务端二次校验开关+角色并留痕）
const revealedTimes = reactive({})
const peekBusy = reactive({})
const peekPunchTime = async (id) => {
  if (!id) { ElMessage.warning('缺少记录标识，请刷新后重试'); return }
  peekBusy[id] = true
  try {
    const r = await api.record.punchTime(id)
    const t = (r && r.punchTime) || ''
    if (!t) { ElMessage.warning('该条记录没有可查看的打卡时刻'); return }
    revealedTimes[id] = t
  } finally { peekBusy[id] = false }
}
// 重新取数即清空已展开的时刻：翻页/换筛选后不复用旧值，避免与最新数据错位
const clearRevealed = () => {
  Object.keys(revealedTimes).forEach(k => { delete revealedTimes[k] })
  Object.keys(peekBusy).forEach(k => { delete peekBusy[k] })
}

// 表格勾选（管理员批量删除用）
const selectedRows = ref([])
const onSelectionChange = (rows) => { selectedRows.value = rows }

// ===== 编辑打卡记录（点击打卡时间弹出）：改时间 或 设为缺卡 =====
const timeVisible = ref(false)
const timeSaving = ref(false)
const timeRow = ref(null)
const timeForm = reactive({ id: null, mode: 'time', punchTime: '', reason: '' })

// punch: { id, time, punchType }；day 由调用方上下文决定（合并视图 row.day / 明细视图取时间前段）
const openPunchEdit = (personName, attNumber, punch, day) => {
  timeRow.value = {
    id: punch.id,
    personName, attNumber,
    punchTime: String(punch.time || '').replace('T', ' '),
    punchType: punch.punchType,
    day: day || String(punch.time || '').slice(0, 10)
  }
  Object.assign(timeForm, { id: punch.id, mode: 'time', punchTime: String(punch.time || '').replace('T', ' '), reason: '' })
  timeVisible.value = true
}

const submitTimeEdit = async () => {
  if (!timeForm.id) { ElMessage.warning('缺少记录标识，请刷新后重试'); return }
  timeSaving.value = true
  try {
    if (timeForm.mode === 'missing') {
      await api.record.delete(timeForm.id)
      timeVisible.value = false
      ElMessage.success('已设为缺卡（该条打卡记录已删除）')
      loadData()
      return
    }
    if (!timeForm.punchTime) { ElMessage.warning('请选择新的打卡时间'); return }
    const oldLabel = fmtDateTime(timeRow.value && timeRow.value.punchTime)
    if (timeForm.punchTime === oldLabel) { ElMessage.info('时间未变化'); return }
    const r = await api.record.updateTime(timeForm.id, {
      punchTime: timeForm.punchTime, reason: timeForm.reason
    })
    timeVisible.value = false
    if (r && r.punchType) {
      ElMessage.success(`已改为 ${String(r.punchTime).replace('T', ' ')}（判定为${punchTypeText(r.punchType)}）`)
    } else if (r && r.changed) {
      ElMessage.warning('已改时间，但新时间不在任何打卡窗口内，该时段将按缺卡处理')
    } else {
      ElMessage.success('时间未变化')
    }
    loadData()
  } finally { timeSaving.value = false }
}

// 补卡（缺卡行新增记录）
const suppVisible = ref(false)
const suppSaving = ref(false)
const suppRow = ref(null)
const suppForm = reactive({ time: '', reason: '' })

const openSupplement = (row) => {
  suppRow.value = row
  suppForm.time = ''
  suppForm.reason = ''
  suppVisible.value = true
}

const submitSupplement = async () => {
  if (!suppForm.time) { ElMessage.warning('请选择打卡时刻'); return }
  if (!suppForm.reason.trim()) { ElMessage.warning('补卡原因必填'); return }
  const punchTime = `${suppRow.value.day} ${suppForm.time}`
  suppSaving.value = true
  try {
    const r = await api.record.supplement({
      attNumber: suppRow.value.attNumber, punchTime, reason: suppForm.reason.trim()
    })
    suppVisible.value = false
    ElMessage.success(`已补卡：${punchTime}（判定为${punchTypeText(r && r.punchType)}）`)
    loadData()
  } finally { suppSaving.value = false }
}

// 删除单条（仅管理员）
const deleteRow = async (row) => {  // 按天合并视图：一行代表当天全部打卡，删除时整组删除
  const ids = query.groupByDay && row.ids && row.ids.length ? row.ids : [row.id]
  // 非超管 punchTime 被裁剪为 null，逐条视图用 day 兜底显示日期
  const label = query.groupByDay ? row.day : (row.day || fmtDateTime(row.punchTime))
  try {
    await ElMessageBox.confirm(
      `确认删除 ${row.personName}（${label}）的 ${ids.length} 条打卡记录？\n\n删除后记录会进入「回收站」，30 天内可恢复；期间该时段按缺卡处理（也可用「补卡」立即补录）。`,
      '删除确认', { type: 'warning', confirmButtonText: '移入回收站', cancelButtonText: '取消' })
  } catch (e) { return }
  const res = ids.length > 1 ? await api.record.deleteBatch(ids) : await api.record.delete(ids[0])
  ElMessage.success(res || '删除成功')
  selectedRows.value = []
  loadData()
}

// 批量删除（仅管理员）
const deleteSelected = async () => {
  if (!selectedRows.value.length) return
  const ids = query.groupByDay
    ? selectedRows.value.flatMap(r => r.ids || [r.id])
    : selectedRows.value.map(r => r.id)
  if (!ids.length) return
  try {
    await ElMessageBox.confirm(
      `确认删除选中的 ${ids.length} 条打卡记录？\n\n删除后进入「回收站」，30 天内可恢复；若包含外部考勤投影记录，将标记为人工删除保留，普通同步不会复活。`,
      '批量删除确认', { type: 'warning', confirmButtonText: `移入回收站（${ids.length} 条）`, cancelButtonText: '取消' })
  } catch (e) { return }
  const res = await api.record.deleteBatch(ids)
  ElMessage.success(res || '删除成功')
  selectedRows.value = []
  loadData()
}

// 按当前筛选条件批量删除：先拉取影响范围预览（按来源/人数/日期/样例），确认后再删除
const deleteByFilter = async () => {
  const hasFilter = query.personName || query.attNumber || query.department || query.punchType || query.startDate || query.endDate
  if (!hasFilter) {
    ElMessage.warning('请先设置筛选条件，禁止无条件清空全部记录')
    return
  }
  try {
    const p = await api.record.deletePreview(query)
    if (!p || !p.total) { ElMessage.info('当前筛选条件下没有记录'); return }
    delPreview.value = p
    delPreviewVisible.value = true
  } catch (e) { /* 拦截器已提示 */ }
}

const confirmFilterDelete = async () => {
  if (!delPreview.value || !delPreview.value.total) return
  delDeleting.value = true
  try {
    const res = await api.record.deleteByFilter(query)
    selectedRows.value = []
    delPreviewVisible.value = false
    ElMessage.success(res || '删除成功')
    loadData()
  } catch (e) { /* 拦截器已提示 */ }
  finally { delDeleting.value = false }
}

// 按当前规则重算打卡类型：punch_type 入库时固化，规则修订后历史记录不会自动更新，
// 这里对当前日期筛选范围执行一次重算（需先设置日期范围，防止误扫全库）
const recalcTypes = async () => {
  if (!query.startDate || !query.endDate) {
    ElMessage.warning('请先设置开始/结束日期，重算只作用于该日期范围')
    return
  }
  try {
    await ElMessageBox.confirm(
      `将按当前规则重算 ${query.startDate} ~ ${query.endDate} 内全部打卡记录的类型（视同出勤记录除外）。类型有变化的记录会写入操作审计。确认继续？`,
      '重算打卡类型', { type: 'warning', confirmButtonText: '开始重算', cancelButtonText: '取消' })
    const res = await api.record.recalcType({ startDate: query.startDate, endDate: query.endDate })
    const d = res || {}
    const changed = d.changed || 0
    if (changed) {
      const detail = (d.samples || []).slice(0, 5)
        .map(s => `${s.personName || s.attNumber} ${String(s.punchTime).slice(5, 16)}：${s.oldType || '空'} → ${s.newType || '未匹配'}`)
        .join('；')
      ElMessageBox.alert(
        `扫描 ${d.scanned} 条，变更 ${changed} 条（其中置为「未匹配」${d.cleared || 0} 条）。` +
        (detail ? `\n变更样例：${detail}${changed > 5 ? ' 等' : ''}` : ''),
        '重算完成', { confirmButtonText: '知道了' })
      loadData()
    } else {
      ElMessage.success(`扫描 ${d.scanned} 条，全部记录类型与当前规则一致，无需变更`)
    }
  } catch (e) { /* 取消或接口错误已由拦截器提示 */ }
}

// 修正单个统计点（时段×方向）：表单弹窗填写修正类型与原因（原因必填，留痕可查）
const fixVisible = ref(false)
const fixRow = ref(null)
const fixCol = ref(null)
const fixForm = reactive({ fixType: '外出', remark: '' })
const fixTypes = ['外出', '开会', '请假', '出差', '其他']

const fixTip = (pt) => pt.fixType || pt.fixRemark
  ? `修正：${pt.fixType || '其他'}${pt.fixRemark ? '，原因：' + pt.fixRemark : ''}${pt.fixUser ? '（' + pt.fixUser + '）' : ''}`
  : ''

// 超管「直接编辑」：改时间 + 改状态（与考勤管理员的「修正」区分）
const editVisible = ref(false)
const editSaving = ref(false)
const editRow = ref(null)
const editCol = ref(null)
const editForm = reactive({ time: '', status: 'NORMAL', reason: '' })

const openFix = (row, col) => {
  fixRow.value = row
  fixCol.value = col
  if (isSuper) {
    // 超管：直接编辑（时间可改、状态可选、无记录自动补卡）
    const pt = ptOf(row, col) || {}
    Object.assign(editForm, {
      time: pt.punchTime ? String(pt.punchTime).replace('T', ' ').slice(11, 19) : '',
      status: 'NORMAL',
      reason: ''
    })
    editRow.value = row
    editCol.value = col
    editVisible.value = true
    return
  }
  Object.assign(fixForm, { fixType: '外出', remark: '' })
  fixVisible.value = true
}

const submitEdit = async () => {
  if (!editForm.reason.trim()) { ElMessage.warning('编辑原因必填'); return }
  const row = editRow.value, col = editCol.value
  const pt = ptOf(row, col) || {}
  const date = row.day || String(pt.punchTime || '').slice(0, 10)
  if (!date) { ElMessage.warning('无法确定日期，请切换到逐条明细视图再试'); return }
  const body = {
    attNumber: row.attNumber, date,
    periodNo: col.periodNo, kind: col.kind,
    status: editForm.status, reason: editForm.reason.trim()
  }
  if (editForm.time) body.punchTime = `${date} ${editForm.time}`
  editSaving.value = true
  try {
    const r = await api.fix.adminEdit(body)
    editVisible.value = false
    ElMessage.success((r && r.message) || '已保存')
    loadData()
  } catch (e) { /* 拦截器已提示 */ } finally { editSaving.value = false }
}

const submitFix = async () => {
  if (!fixForm.remark.trim()) { ElMessage.warning('请填写修正原因（如：外出开会，下班未回）'); return }
  const row = fixRow.value, col = fixCol.value
  const date = row.day || String(row.punchTime).slice(0, 10)
  try {
    const res = await api.fix.add({
      attNumber: row.attNumber, date,
      periodNo: col.periodNo, kind: col.kind,
      fixType: fixForm.fixType, remark: fixForm.remark.trim()
    })
    ElMessage.success(res || '修正成功')
    fixVisible.value = false
    loadData()
  } catch (e) { /* 拦截器已提示 */ }
}

// 撤销修正
const cancelFixPoint = async (row, col) => {
  const date = row.day || String(row.punchTime).slice(0, 10)
  try {
    await ElMessageBox.confirm(`确认撤销「${col.name}」的修正，恢复原始判定状态？`, '撤销修正', { type: 'warning' })
  } catch (e) { return }
  await api.fix.cancel(row.attNumber, date, col.periodNo, col.kind)
  ElMessage.success('已撤销')
  loadData()
}

const appliedFilterText = computed(() => {
  const parts = []
  if (query.personName) parts.push(`姓名含「${query.personName}」`)
  if (query.attNumber) parts.push(`考勤号码=${query.attNumber}`)
  if (query.department) parts.push(`部门=${query.department}`)
  if (query.punchType) parts.push(`动作=${punchTypeText(query.punchType)}`)
  if (query.startDate || query.endDate) parts.push(`日期 ${query.startDate || '…'} ~ ${query.endDate || '…'}`)
  return parts.join('；')
})

/**
 * 日历面板内有数据的日期加粗
 */
const markCalendarBold = () => {
  nextTick(() => {
    document.querySelectorAll('.att-date-popper').forEach(popper => {
      const labels = popper.querySelectorAll('.el-date-picker__header-label')
      if (!labels || labels.length < 2) return
      const titleText = labels[0].textContent + labels[1].textContent
      const m = titleText.match(/(\d{4})\s*年\s*(\d{1,2})\s*月/)
      if (!m) return
      const year = m[1]
      const month = m[2].padStart(2, '0')
      popper.querySelectorAll('.el-date-table td').forEach(td => {
        const span = td.querySelector('.el-date-table-cell__text')
        if (!span || !td.classList.contains('available')) return
        const dayNum = parseInt(span.textContent.trim())
        if (isNaN(dayNum) || dayNum <= 0) return
        const dateStr = `${year}-${month}-${String(dayNum).padStart(2, '0')}`
        if (availableSet.value.has(dateStr)) {
          span.style.fontWeight = 'bold'
          span.style.color = '#409eff'
        } else {
          span.style.fontWeight = ''
          span.style.color = ''
        }
      })
    })
  })
}

const search = () => { query.page = 1; loadData() }
const onSizeChange = () => { query.page = 1; loadData() }

const loadData = async () => {
  loading.value = true
  try {
    const res = await api.record.page(query)
    clearRevealed()
    tableData.value = res.records.map(r => {
      const pm = {}
      for (const p of (r.points || [])) pm[`${p.periodNo}_${p.kind}`] = p
      return { ...r, _pm: pm }
    })
    total.value = res.total
  } finally { loading.value = false }
}

const loadPointColumns = async () => {
  try { pointCols.value = await api.status.points() } catch (e) { pointCols.value = [] }
}

const initDefaults = async () => {
  // 日历加粗数据（保留）
  try {
    availableDates.value = await api.record.dates()
    availableSet.value = new Set(availableDates.value)
  } catch (e) { /* ignore */ }
  // 默认查询：有数据 → 最新数据所在月第一天~最新数据日（覆盖导入/设备历史数据）；无数据 → 近7天
  if (availableDates.value.length) {
    const latest = dayjs(availableDates.value[0])
    const monthFirst = latest.startOf('month').format('YYYY-MM-DD')
    query.startDate = monthFirst
    query.endDate = latest.format('YYYY-MM-DD')
    activePreset.value = ''   // 不是任何快捷按钮
  } else {
    applyPreset('last7', true)
  }
}

const loadDepartments = async () => {
  // 次要下拉：无 person.view 权限不发请求（防 403 弹窗）
  if (!hasPerm('person.view')) return
  try { departments.value = await api.person.departments() } catch (e) { /* ignore */ }
}

const exportVisible = ref(false)
const exportScopeText = computed(() => appliedFilterText.value || '当前无筛选，将导出全部数据（分类方式在下方选择）')

// 下载文件统一入口：后端已在 Content-Disposition 中给出带分类的文件名
const saveBlob = (blob, fallbackName) => {
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = fallbackName
  a.click()
  URL.revokeObjectURL(url)
}

const doExport = async (opts) => {
  try {
    // FLOW（逐条流水）口径已隐藏（2026-12-23），UI 选不出该值；兜底取 DAY
    const mode = ['DAY', 'SIMPLE'].includes(opts.mode) ? opts.mode : 'DAY'
    // DAY/SIMPLE 口径用弹窗选择的区间
    const params = {
      personName: query.personName, attNumber: query.attNumber,
      department: query.department, punchType: query.punchType,
      groupBy: opts.groupBy, mode
    }
    params.startDate = opts.startDate
    params.endDate = opts.endDate
    const sd = params.startDate || '全部', ed = params.endDate || '全部'
    const modeText = ({ DEPARTMENT: '按部门', PERSON: '按人员' })[opts.groupBy] || ''
    const calText = mode === 'SIMPLE' ? '考勤一览' : mode === 'DAY' ? '按天汇总（含考勤状态）' : '逐条流水'
    const blob = await api.export.record(params)
    saveBlob(blob, `打卡记录${modeText ? '_' + modeText : ''}_${sd}_${ed}.xlsx`)
    ElMessage.success(`导出成功（${calText}${modeText ? '，' + modeText : ''}）`)
  } catch (e) { if (!e || !e.handled) ElMessage.error('导出失败：' + (e && (e.msg || e.message) ? (e.msg || e.message) : '请检查筛选条件')) }
}

const reset = () => {
  // 清筛选条件 + 重置到近 7 天
  Object.assign(query, { page: 1, personName: '', attNumber: '', department: '', punchType: '' })
  applyPreset('last7')
}

onMounted(async () => {
  try { syncNotice.value = (await api.record.syncNotice())?.text || '' } catch (e) { syncNotice.value = '' }
  await Promise.all([loadPointColumns(), initDefaults()])
  // 支持从导入结果页跳转：/record?startDate=YYYY-MM-DD&endDate=YYYY-MM-DD
  // 导入历史数据后若仍按默认"近7天"查询，页面会显示为空，容易被误判为导入失败
  const qs = route.query.startDate
  if (qs) {
    query.startDate = String(qs)
    query.endDate = route.query.endDate ? String(route.query.endDate) : String(qs)
    activePreset.value = ''
  }
  await Promise.all([loadDepartments(), loadData()])
})
</script>

<style>
.att-date-popper .el-date-table td.available .el-date-table-cell__text.has-data {
  font-weight: bold;
  color: #409eff;
}
.dev-line {
  display: flex;
  align-items: center;
  gap: 6px;
}
.dev-sub {
  font-size: 11px;
  color: #909399;
  line-height: 16px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.pt-time {
  font-size: 11px;
  color: #909399;
  line-height: 16px;
  margin-top: 2px;
}
.punch-line {
  font-size: 11px;
  line-height: 16px;
  white-space: nowrap;
}
.punch-time-editable {
  color: #2563eb;
  cursor: pointer;
  border-bottom: 1px dashed #94bfff;
  margin-right: 4px;
}
.punch-time-editable:hover {
  color: #1d4ed8;
  border-bottom: 1px solid #1d4ed8;
}
/* 打卡时刻按需查看：提示条 + 已展开的时刻（等宽数字便于逐位核对） */
.peek-hint {
  margin: 0 0 8px;
  padding: 6px 10px;
  background: #fdf6ec;
  border: 1px solid #faecd8;
  border-radius: 4px;
  font-size: 12px;
  line-height: 1.6;
  color: #8a6d3b;
}
.peek-time {
  color: #303133;
  font-variant-numeric: tabular-nums;
  margin-right: 4px;
}

/* ===== 顶部查询区（2026-12-24 布局整理）=====
 * 一行主条件（标签固定宽度右对齐）+ 右侧操作组；更多筛选收进独立浅底面板；
 * 同步说明改为轻量提示条；视图切换/筛选方案/密度/操作提示统一进表格工具栏。 */
.rf-panel { margin-bottom: 2px; }
.rf-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px 14px;
}
.rf-item { display: flex; align-items: center; gap: 8px; }
.rf-label {
  flex: none;
  width: 26px;
  text-align: right;
  font-size: 13px;
  color: #606266;
  line-height: 32px;
}
.rf-date { display: flex; align-items: center; }
.rf-sep { margin: 0 6px; color: #a8abb2; font-size: 12px; }
.rf-actions {
  margin-left: auto;
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.rf-adv-toggle { padding: 0 2px; }
.rf-adv-arrow { margin-left: 2px; font-size: 12px; transition: transform .2s ease; }
.rf-adv-toggle.open .rf-adv-arrow { transform: rotate(180deg); }
.rf-adv {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px 18px;
  margin-top: 10px;
  padding: 10px 12px;
  background: #f8fafc;
  border: 1px solid #edf0f5;
  border-radius: 6px;
}
.rf-adv .rf-label { width: auto; }
.rf-adv .el-checkbox { margin-right: 0; height: 32px; }
.rf-label-help { border-bottom: 1px dashed #c0c4cc; cursor: help; line-height: 1.4; padding-bottom: 1px; }

/* 同步延迟提示：轻量单行提示条，替代醒目 alert */
.rf-sync {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  margin: 10px 0 12px;
  padding: 6px 10px;
  background: #f4f8ff;
  border: 1px solid #e3edfb;
  border-radius: 4px;
  font-size: 12px;
  line-height: 1.6;
  color: #6b7a90;
}
.rf-sync .el-icon { margin-top: 3px; flex: none; color: #7aa7e8; }

/* 表格工具栏：左=视图+筛选方案，右=密度+操作提示 */
.record-toolbar .rt-left,
.record-toolbar .rt-right { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.record-toolbar .rt-divider { width: 1px; height: 16px; background: #dcdfe6; margin: 0 4px; }
.record-toolbar .rt-muted { font-size: 12px; color: #909399; }
</style>