<template>
  <div>
    <el-tabs v-model="activeZkTab" class="section-tabs" @tab-change="onZkTabChange">
      <el-tab-pane label="同步配置" name="sync">
            <el-card shadow="never">
              <template #header>
                <span style="font-weight:600">外部考勤同步（中控智慧云考勤接口）</span>
              </template>
              <el-alert type="info" :closable="false" style="margin-bottom:12px">
                <template #title>
                  定时只读拉取外部考勤记录：数据先按外部记录 ID 完整落镜像表，再把有效实际打卡按本系统规则投影到「考勤记录」
                  （来源标记为「外部考勤」）。外部工号需与本系统考勤号一致，未匹配时自动建立占位人员档案（不覆盖已有姓名/部门）。
                  关闭开关时不会发起任何外部请求。
                </template>
              </el-alert>
              <el-form label-width="120px" class="stack-form" style="max-width:640px" v-loading="zkLoading">
                <el-form-item label="同步总开关">
                  <el-switch v-model="zk.enabled" active-text="开启" inactive-text="关闭" />
                  <span style="margin-left:10px;color:#909399;font-size:12px">开启并保存后按所选拉取方式自动同步</span>
                </el-form-item>
                <el-form-item label="接口地址">
                  <el-input v-model="zk.baseUrl" maxlength="200" placeholder="http://192.0.2.10:5016" />
                </el-form-item>
                <el-form-item label="登录账号">
                  <el-input v-model="zk.username" maxlength="64" placeholder="JG0012_admin" />
                </el-form-item>
                <el-form-item label="登录密码">
                  <el-input v-model="zkPassword" type="password" show-password maxlength="256" autocomplete="new-password"
                    :placeholder="zk.passwordSet ? '已设置密码，留空表示不修改' : '请填写密码'" />
                  <div style="color:#909399;font-size:12px;margin-top:4px">
                    密码使用 AES-GCM 加密保存，保存后不再回显；当前状态：{{ zk.passwordSet ? '已设置' : '未设置' }}。
                    修改接口地址或登录账号时请重新填写密码，旧密码不会发往新地址。
                  </div>
                </el-form-item>
                <el-form-item label="访问令牌">
                  <el-input v-model="zkToken" type="password" show-password maxlength="2048" autocomplete="off"
                    :placeholder="zk.tokenSet ? '已设置令牌，留空不修改；填 NEW 更新' : '可选：浏览器 F12 抓包获取的 Bearer Token'" />
                  <div style="color:#909399;font-size:12px;margin-top:4px">
                    当前鉴权方式：<b>{{ zk.authMode === 'token' ? '静态令牌' : '账号密码自动登录' }}</b>。
                    令牌有效期约 10 小时，过期需重新抓取；填 <code>CLEAR</code> 可清除令牌改回密码登录。
                    {{ zk.tokenSet ? '令牌已设置（加密保存，不回显）。' : '一般留空即可，仅在密码方式无法登录时使用。' }}
                  </div>
                </el-form-item>
                <el-form-item label="回看天数">
                  <el-input-number v-model="zk.lookbackDays" :min="0" :max="30" />
                  <span style="margin-left:10px;color:#909399;font-size:12px">每次拉取 [今天 - N 天, 今天]（0 表示仅今天）</span>
                </el-form-item>
                <el-form-item label="拉取方式">
                  <el-radio-group v-model="zk.mode">
                    <el-radio-button label="INTERVAL">按间隔自动同步</el-radio-button>
                    <el-radio-button label="FIXED">每天定时同步</el-radio-button>
                  </el-radio-group>
                </el-form-item>
                <el-form-item v-if="zk.mode === 'INTERVAL'" label="拉取间隔">
                  <el-input-number v-model="zk.intervalMin" :min="1" :max="1440" />
                  <span style="margin-left:10px;color:#909399;font-size:12px">分钟（开启后等待一个完整间隔再自动同步）</span>
                </el-form-item>
                <el-form-item v-else label="定时拉取时刻">
                  <div style="display:flex;flex-wrap:wrap;gap:6px;align-items:center">
                    <el-tag v-for="(t, i) in zk.times" :key="t + '-' + i" closable size="large"
                      @close="zk.times.splice(i, 1)">{{ t }}</el-tag>
                    <el-time-picker v-model="zkNewTime" format="HH:mm" value-format="HH:mm"
                      placeholder="选时刻" style="width:130px" @change="zkAddTime" />
                  </div>
                  <div style="color:#909399;font-size:12px;margin-top:4px;width:100%">
                    每天到点自动同步一次，可添加多个时刻（最多 12 个，如 10:10、14:40）；选择定时拉取后「拉取间隔」不生效
                  </div>
                </el-form-item>
                <el-form-item label="镜像保留">
                  <el-input-number v-model="zk.retentionDays" :min="0" :max="3650" />
                  <span style="margin-left:10px;color:#909399;font-size:12px">天（按最近同步时间清理外部镜像表，0=不清理；只清镜像，不删除考勤记录）</span>
                </el-form-item>
                <el-form-item>
                  <el-button type="primary" :loading="zkSaving" @click="saveZk">保存配置</el-button>
                  <el-button :loading="zkTesting" @click="testZk">测试连接</el-button>
                  <el-button type="warning" plain :loading="zkSyncing" :disabled="zkSyncing || !zk.enabled" @click="runZk">立即同步</el-button>
                  <el-checkbox v-model="zkRestoreThisRun" :disabled="zkSyncing || !zk.enabled" style="margin-left:8px">
                    本次同步恢复已删除记录（{{ zk.manualDeletedCount || 0 }} 条）
                  </el-checkbox>
                  <span v-if="zk.running" style="margin-left:8px;color:#e6a23c;font-size:12px">同步执行中…</span>
                </el-form-item>
              </el-form>
              <div style="color:#909399;font-size:12px;margin-bottom:12px">
                「立即同步」使用已保存配置，且需开启同步总开关；「测试连接」优先使用当前表单中的地址/账号/密码，
                仅当地址与账号均未变化时，密码留空才会使用已保存密码。同步可能需要数分钟，请耐心等待。<br>
                勾选「本次同步恢复已删除记录」后，本次立即同步会先清除镜像表中的「人工删除」标记，再重新投影外部打卡记录；
                该勾选<b>仅对本次同步生效</b>，完成后自动取消，不会保存为配置，也不会影响自动同步。操作会写入操作审计。
              </div>
              <el-alert v-if="zkTestResult" :type="zkTestResult.ok ? 'success' : 'error'" :closable="false"
                style="margin-bottom:12px;max-width:760px"
                :title="zkTestResult.message + (zkTestResult.durationMs != null ? `（耗时 ${zkTestResult.durationMs} ms）` : '')" />
              <el-alert v-if="zkTestResult && !zkTestResult.ok && zkTestResult.diagnosis" type="warning" :closable="false"
                style="margin-bottom:12px;max-width:760px">
                <template #title>
                  诊断建议：{{ zkTestResult.diagnosis.title }}（阶段：{{ zkTestResult.diagnosis.stage }}）
                </template>
                <div style="font-size:12px;line-height:1.8">
                  <div v-for="(s, i) in zkTestResult.diagnosis.suggestions" :key="i">{{ i + 1 }}. {{ s }}</div>
                </div>
              </el-alert>
              <el-descriptions
                v-if="zk.lastRun || zk.lastResult || zk.enabled || zk.running"
                :column="1" border size="small" style="max-width:760px;margin-top:8px">
                <el-descriptions-item label="最近同步时间">{{ zk.lastRun || '-' }}</el-descriptions-item>
                <el-descriptions-item label="最近成功时间">{{ zk.lastSuccess || '-' }}</el-descriptions-item>
                <el-descriptions-item label="下次自动同步">
                  {{ zk.enabled ? (zk.nextRun || '待调度') : '未启用自动同步' }}
                </el-descriptions-item>
                <el-descriptions-item label="同步进度">
                  <template v-if="zk.running">
                    <el-progress :percentage="zk.progress ? zk.progress.percent : 0" :stroke-width="10"
                      style="max-width:420px;margin-bottom:4px" />
                    <span style="font-size:12px;color:#606266">
                      已拉取 {{ zk.progress ? zk.progress.pages : 0 }} / {{ (zk.progress && zk.progress.totalPages) || '?' }} 页，
                      共 {{ zk.progress ? zk.progress.fetched : 0 }} 条
                    </span>
                  </template>
                  <span v-else style="color:#909399">空闲</span>
                </el-descriptions-item>
                <el-descriptions-item label="最近同步结果">
                  <div v-if="zk.lastResult">
                    <el-tag :type="zk.lastResult.ok ? 'success' : 'danger'" size="small" effect="plain">
                      {{ zk.lastResult.ok ? '成功' : '失败' }}
                    </el-tag>
                    <span style="margin-left:8px">{{ zk.lastResult.message || '-' }}</span>
                    <div v-if="zk.lastResult.fetched != null" style="color:#606266;font-size:12px;margin-top:4px">
                      拉取 {{ zk.lastResult.fetched }} 条 · 镜像新增 {{ zk.lastResult.mirrorNew }} / 更新 {{ zk.lastResult.mirrorUpdated }} ·
                      投影新增 {{ zk.lastResult.projectedNew }} / 更新 {{ zk.lastResult.projectedUpdated }} / 移除 {{ zk.lastResult.removed }} ·
                      未打卡 {{ zk.lastResult.noPunch }} · 重复 {{ zk.lastResult.duplicate }} · 冲突 {{ zk.lastResult.conflict }} · 异常 {{ zk.lastResult.error }}
                      <template v-if="zk.lastResult.manualKept != null"> · 人工保留 {{ zk.lastResult.manualKept }}</template>
                      <template v-if="zk.lastResult.restoredDeleted > 0"> · 恢复删除 {{ zk.lastResult.restoredDeleted }}</template>
                      <el-tooltip placement="top">
                        <template #content>
                          拉取=中控云接口返回的原始行（人×天×时段，每人每天 3 行，含未打卡），不是打卡次数；<br>
                          投影新增/更新=实际写入「考勤记录」的条数；人工保留=人工删除/修改过、普通同步不覆盖的记录。<br>
                          按日期范围查看逐项拆解，请用下方「同步对账中心」。
                        </template>
                        <el-icon style="margin-left:4px;vertical-align:-2px;color:#909399;cursor:pointer"><InfoFilled /></el-icon>
                      </el-tooltip>
                    </div>
                  </div>
                  <span v-else>-</span>
                </el-descriptions-item>
              </el-descriptions>
            </el-card>
      </el-tab-pane>
      <el-tab-pane label="同步对账" name="reconcile">
            <el-card shadow="never" style="margin-top:16px">
              <template #header>
                <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap">
                  <span style="font-weight:600">同步对账中心</span>
                  <div style="display:flex;align-items:center;gap:8px">
                    <span style="color:#909399;font-size:12px">口径：原始行 = 未打卡 + 有效打卡；有效打卡 = 已投影 + 人工保留 + 重复 + 冲突 + 异常 + 其他</span>
                    <el-button size="small" @click="resetReconcileRange">最近同步窗口</el-button>
                    <el-button size="small" :loading="recLoading" @click="loadReconcile">刷新</el-button>
                  </div>
                </div>
              </template>
              <el-alert type="info" :closable="false" style="margin-bottom:12px">
                <template #title>
                  原始行按“人 × 天 × 时段”统计（每人每天固定 3 行：上午上班/下午上班/下午下班，包含未打卡），不是打卡次数。
                  对账数据由数据库按所选日期范围实时计算；与上方“最近同步摘要”数字可能因日期范围不同而不同，以本表口径为准。
                </template>
              </el-alert>
              <el-form :inline="true" size="small" style="margin-bottom:8px">
                <el-form-item label="日期">
                  <el-date-picker v-model="recQuery.startDate" type="date" value-format="YYYY-MM-DD"
                    placeholder="开始日期" style="width:145px" />
                  <span style="margin:0 6px;color:#909399">~</span>
                  <el-date-picker v-model="recQuery.endDate" type="date" value-format="YYYY-MM-DD"
                    placeholder="结束日期" style="width:145px" />
                </el-form-item>
                <el-form-item label="状态">
                  <el-select v-model="recQuery.state" style="width:150px" @change="onReconcileSearch">
                    <el-option v-for="o in recStateOptions" :key="o.value" :label="o.label" :value="o.value" />
                  </el-select>
                </el-form-item>
                <el-form-item label="关键词">
                  <el-input v-model="recQuery.keyword" clearable placeholder="姓名/考勤号/部门/记录ID" style="width:210px"
                    @keyup.enter="onReconcileSearch" />
                </el-form-item>
                <el-form-item>
                  <el-button type="primary" @click="onReconcileSearch">查询</el-button>
                </el-form-item>
              </el-form>

              <template v-if="recData">
                <div class="rec-summary-grid">
                  <el-tooltip :content="recDef.total || ''" placement="top">
                    <div class="rec-stat">
                      <div class="rec-stat-num">{{ recSummary.total }}</div>
                      <div class="rec-stat-label">拉取原始行 <el-icon><InfoFilled /></el-icon></div>
                    </div>
                  </el-tooltip>
                  <el-tooltip :content="recDef.noPunch || ''" placement="top">
                    <div class="rec-stat">
                      <div class="rec-stat-num">{{ recSummary.noPunch }}</div>
                      <div class="rec-stat-label">未打卡 <el-icon><InfoFilled /></el-icon></div>
                    </div>
                  </el-tooltip>
                  <el-tooltip :content="recDef.effective || ''" placement="top">
                    <div class="rec-stat">
                      <div class="rec-stat-num">{{ recSummary.effective }}</div>
                      <div class="rec-stat-label">有效打卡 <el-icon><InfoFilled /></el-icon></div>
                    </div>
                  </el-tooltip>
                  <el-tooltip :content="recDef.projected || ''" placement="top">
                    <div class="rec-stat">
                      <div class="rec-stat-num">{{ recSummary.projected }}</div>
                      <div class="rec-stat-label">已投影 <el-icon><InfoFilled /></el-icon></div>
                      <div class="rec-stat-sub">本地外部记录 {{ recSummary.localProjected }} 条</div>
                    </div>
                  </el-tooltip>
                  <el-tooltip :content="recDef.manualKept || ''" placement="top">
                    <div class="rec-stat">
                      <div class="rec-stat-num">{{ recSummary.manualKept }}</div>
                      <div class="rec-stat-label">人工保留 <el-icon><InfoFilled /></el-icon></div>
                      <div class="rec-stat-sub">删除 {{ recSummary.manualDeleted }} / 修改 {{ recSummary.manualEdited }}</div>
                    </div>
                  </el-tooltip>
                  <el-tooltip :content="(recDef.duplicate || '') + ' ' + (recDef.conflict || '')" placement="top">
                    <div class="rec-stat">
                      <div class="rec-stat-num">{{ recSummary.duplicate + recSummary.conflict }}</div>
                      <div class="rec-stat-label">重复 / 冲突 <el-icon><InfoFilled /></el-icon></div>
                      <div class="rec-stat-sub">重复 {{ recSummary.duplicate }} / 冲突 {{ recSummary.conflict }}</div>
                    </div>
                  </el-tooltip>
                  <el-tooltip :content="(recDef.error || '') + ' ' + (recDef.other || '')" placement="top">
                    <div class="rec-stat">
                      <div class="rec-stat-num">{{ recSummary.error + recSummary.other }}</div>
                      <div class="rec-stat-label">异常 / 其他 <el-icon><InfoFilled /></el-icon></div>
                      <div class="rec-stat-sub">异常 {{ recSummary.error }} / 其他 {{ recSummary.other }}</div>
                    </div>
                  </el-tooltip>
                </div>

                <el-alert v-if="!recSummary.balanced" type="warning" :closable="false" show-icon style="margin-bottom:10px"
                  title="对账恒等式未配平：可能存在未知投影状态，请查看下方“其他”明细或联系管理员。" />
                <el-alert v-if="recSummary.projected !== recSummary.localProjected" type="warning" :closable="false" show-icon style="margin-bottom:10px"
                  :title="`镜像已投影 ${recSummary.projected} 条，但本地来源=外部考勤的实际记录为 ${recSummary.localProjected} 条，请重点核对是否有记录被修改/删除或状态未同步。`" />

                <div style="font-weight:600;margin:10px 0 6px">按日对账</div>
                <el-table :data="recData.byDay" border stripe size="small" style="cursor:pointer" @row-click="pickReconcileDay">
                  <el-table-column prop="day" label="日期" width="105" />
                  <el-table-column prop="total" label="原始行" width="85" />
                  <el-table-column prop="noPunch" label="未打卡" width="85" />
                  <el-table-column prop="effective" label="有效打卡" width="90" />
                  <el-table-column prop="projected" label="已投影" width="85" />
                  <el-table-column prop="manualDeleted" label="人工删除保留" width="115" />
                  <el-table-column prop="manualEdited" label="人工修改保留" width="115" />
                  <el-table-column prop="duplicate" label="重复" width="75" />
                  <el-table-column prop="conflict" label="冲突" width="75" />
                  <el-table-column prop="error" label="异常" width="75" />
                  <el-table-column prop="other" label="其他" width="75" />
                </el-table>
                <div style="color:#909399;font-size:12px;margin-top:4px">点击某一天可把明细筛选到该日期</div>

                <div style="font-weight:600;margin:14px 0 6px">明细（共 {{ recPage.total }} 条）</div>
                <el-table :data="recData.rows" border stripe size="small" v-loading="recLoading">
                  <el-table-column label="对账状态" width="120">
                    <template #default="{ row }">
                      <el-tag :type="recStateTag(recRowState(row))" size="small" effect="plain">{{ recStateText(recRowState(row)) }}</el-tag>
                    </template>
                  </el-table-column>
                  <el-table-column prop="userName" label="姓名" width="90" show-overflow-tooltip />
                  <el-table-column prop="userCode" label="考勤号" width="80" />
                  <el-table-column prop="departmentName" label="部门" min-width="110" show-overflow-tooltip />
                  <el-table-column label="考勤日期" width="150">
                    <template #default="{ row }">{{ recDateOnly(row.attendanceDate) }}</template>
                  </el-table-column>
                  <el-table-column label="实际打卡时间" width="160">
                    <template #default="{ row }">{{ recWorkTime(row) }}</template>
                  </el-table-column>
                  <el-table-column prop="checkTypeName" label="时段" width="85" />
                  <el-table-column prop="attendanceStatusName" label="外部状态" width="80" />
                  <el-table-column label="投影记录ID" width="95">
                    <template #default="{ row }">{{ row.projectedRecordId || '-' }}</template>
                  </el-table-column>
                  <el-table-column prop="projectNote" label="备注" min-width="180" show-overflow-tooltip />
                </el-table>
                <div style="display:flex;justify-content:flex-end;margin-top:10px">
                  <el-pagination v-model:current-page="recQuery.page" v-model:page-size="recQuery.size"
                    :page-sizes="[20, 50, 100, 200]" :total="recPage.total"
                    layout="total, sizes, prev, pager, next" @current-change="loadReconcile" @size-change="onReconcileSizeChange" />
                </div>

                <el-collapse style="margin-top:12px">
                  <el-collapse-item title="口径说明（点击展开）" name="defs">
                    <div v-for="(txt, key) in recDef" :key="key" style="font-size:12px;color:#606266;line-height:1.9">
                      <b>{{ recDefLabel(key) }}：</b>{{ txt }}
                    </div>
                  </el-collapse-item>
                </el-collapse>
              </template>
              <div v-else style="color:#909399;font-size:12px;padding:12px 0">暂无对账数据，点击「刷新」加载。</div>
            </el-card>
      </el-tab-pane>
      <el-tab-pane label="准确性测试" name="accuracy">
            <el-card shadow="never" style="margin-top:16px">
              <template #header>
                <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap">
                  <span style="font-weight:600">数据准确性测试工作台</span>
                  <div style="display:flex;align-items:center;gap:8px">
                    <span style="color:#909399;font-size:12px">日期范围与「同步对账中心」一致（{{ recQuery.startDate }} ~ {{ recQuery.endDate }}）</span>
                    <el-button size="small" type="primary" plain :loading="accLoading" @click="runAccuracy">运行准确性检查</el-button>
                  </div>
                </div>
              </template>
              <el-alert type="info" :closable="false" style="margin-bottom:10px">
                <template #title>
                  自动检查 6 项：对账恒等式、镜像投影 vs 本地外部记录、打卡时间一致性、外部工号人员匹配、有效打卡是否已投影/人工保留、本地外部记录能否回溯镜像。
                  点击每行左侧箭头可展开问题样例（最多 20 条），用于快速定位原始行 / 本地记录。
                </template>
              </el-alert>
              <template v-if="accData">
                <el-alert :type="accOverallType(accData.overall)" :closable="false" show-icon style="margin-bottom:10px"
                  :title="`检查结果：${accOverallText(accData.overall)}（${accData.startDate} ~ ${accData.endDate}，运行时间 ${accData.runAt}）`" />
                <el-table :data="accData.checks" border stripe size="small" row-key="key">
                  <el-table-column type="expand">
                    <template #default="{ row }">
                      <div v-if="row.samples && row.samples.length" style="padding:4px 12px">
                        <div v-for="(s, i) in row.samples" :key="i" style="font-size:12px;line-height:1.9">
                          <b>{{ s.title }}</b>：{{ s.detail }}
                        </div>
                        <div v-if="row.count > row.samples.length" style="color:#909399;font-size:12px;margin-top:4px">
                          仅显示前 {{ row.samples.length }} 条样例，共 {{ row.count }} 条
                        </div>
                      </div>
                      <div v-else style="color:#909399;font-size:12px;padding:4px 12px">此项无问题样例</div>
                    </template>
                  </el-table-column>
                  <el-table-column prop="name" label="检查项" width="230" />
                  <el-table-column label="结果" width="95">
                    <template #default="{ row }">
                      <el-tag :type="row.status === 'PASS' ? 'success' : (row.status === 'WARN' ? 'warning' : 'danger')"
                        size="small" effect="plain">
                        {{ row.status === 'PASS' ? '通过' : (row.status === 'WARN' ? '需关注' : '未通过') }}
                      </el-tag>
                    </template>
                  </el-table-column>
                  <el-table-column label="问题数量" width="90">
                    <template #default="{ row }">{{ row.count }}</template>
                  </el-table-column>
                  <el-table-column prop="message" label="检查说明" min-width="320" show-overflow-tooltip />
                </el-table>
              </template>
              <div v-else style="color:#909399;font-size:12px;padding:10px 0">点击「运行准确性检查」开始检查。</div>
            </el-card>
      </el-tab-pane>
      <el-tab-pane label="人员匹配" name="person">
            <el-card shadow="never" style="margin-top:16px">
              <template #header>
                <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap">
                  <span style="font-weight:600">外部人员匹配治理</span>
                  <div style="display:flex;align-items:center;gap:8px">
                    <el-radio-group v-model="pmStatus" size="small" @change="onPersonMapSearch">
                      <el-radio-button label="UNMATCHED">未匹配（{{ pmUnmatchedCount }}）</el-radio-button>
                      <el-radio-button label="MAPPED">已绑定（{{ pmMappedCount }}）</el-radio-button>
                    </el-radio-group>
                    <el-button size="small" :loading="pmLoading" @click="loadPersonMap">刷新</el-button>
                  </div>
                </div>
              </template>
              <el-alert type="info" :closable="false" style="margin-bottom:10px">
                <template #title>
                  外部工号默认按本系统人员的考勤号（att_number）匹配；未匹配时可在下方绑定到已有人员（不修改人员考勤号，投影时优先按绑定关系归属）。
                  未匹配列表仅列出有实际打卡的工号；绑定后下次同步生效，若镜像行此前是异常状态，重新同步即可补齐投影。
                </template>
              </el-alert>
              <el-form :inline="true" size="small" style="margin-bottom:8px">
                <el-form-item label="关键词">
                  <el-input v-model="pmKeyword" clearable placeholder="外部工号/姓名/部门" style="width:220px"
                    @keyup.enter="onPersonMapSearch" />
                </el-form-item>
                <el-form-item>
                  <el-button type="primary" @click="onPersonMapSearch">查询</el-button>
                </el-form-item>
              </el-form>

              <template v-if="pmStatus === 'UNMATCHED'">
                <el-table :data="pmRows" border stripe size="small" v-loading="pmLoading">
                  <el-table-column prop="externalCode" label="外部工号" width="105" />
                  <el-table-column prop="externalName" label="外部姓名" width="110" show-overflow-tooltip />
                  <el-table-column prop="departmentName" label="外部部门" min-width="140" show-overflow-tooltip />
                  <el-table-column prop="effectiveRows" label="有效打卡行" width="100" />
                  <el-table-column prop="totalRows" label="总行数" width="80" />
                  <el-table-column label="日期范围" width="185">
                    <template #default="{ row }">{{ row.firstDate || '-' }} ~ {{ row.lastDate || '-' }}</template>
                  </el-table-column>
                  <el-table-column label="操作" width="140">
                    <template #default="{ row }">
                      <el-button size="small" type="primary" plain @click="openBindDialog(row)">绑定到已有人员</el-button>
                    </template>
                  </el-table-column>
                </el-table>
              </template>
              <template v-else>
                <el-table :data="pmRows" border stripe size="small" v-loading="pmLoading">
                  <el-table-column prop="externalCode" label="外部工号" width="115" />
                  <el-table-column prop="personName" label="绑定人员" width="120" show-overflow-tooltip />
                  <el-table-column prop="personAttNumber" label="人员考勤号" width="105" />
                  <el-table-column prop="personDepartment" label="部门" min-width="140" show-overflow-tooltip />
                  <el-table-column prop="totalRows" label="镜像行数" width="85" />
                  <el-table-column prop="updateTime" label="绑定时间" width="165" />
                  <el-table-column label="操作" width="110">
                    <template #default="{ row }">
                      <el-button size="small" type="danger" plain @click="unbindMap(row)">解除绑定</el-button>
                    </template>
                  </el-table-column>
                </el-table>
              </template>
              <div v-if="pmPage.total > pmPage.size" style="display:flex;justify-content:flex-end;margin-top:10px">
                <el-pagination v-model:current-page="pmPage.page" :page-size="pmPage.size" :total="pmPage.total"
                  layout="total, prev, pager, next" @current-change="loadPersonMap" />
              </div>
              <div v-if="!pmLoading && !pmRows.length" style="color:#909399;font-size:12px;padding:10px 0">
                {{ pmStatus === 'UNMATCHED' ? '没有未匹配的外部工号。' : '暂无已绑定映射。' }}
              </div>

              <el-dialog v-model="pmDialogVisible" title="绑定外部工号到已有人员" width="640px">
                <div style="margin-bottom:10px">
                  外部工号：<b>{{ pmBinding.externalCode }}</b>
                  <span v-if="pmBinding.externalName" style="margin-left:6px;color:#606266">（{{ pmBinding.externalName }}）</span>
                </div>
                <el-form :inline="true" size="small" style="margin-bottom:8px">
                  <el-form-item>
                    <el-input v-model="pmCandidateKeyword" clearable placeholder="搜索姓名 / 考勤号 / 部门"
                      style="width:260px" @keyup.enter="searchCandidates" />
                  </el-form-item>
                  <el-form-item>
                    <el-button type="primary" plain :loading="pmCandidateLoading" @click="searchCandidates">搜索人员</el-button>
                  </el-form-item>
                </el-form>
                <el-table :data="pmCandidates" border stripe size="small" v-loading="pmCandidateLoading" max-height="360">
                  <el-table-column prop="name" label="姓名" width="110" show-overflow-tooltip />
                  <el-table-column prop="attNumber" label="考勤号" width="100" />
                  <el-table-column prop="department" label="部门" min-width="150" show-overflow-tooltip />
                  <el-table-column label="操作" width="100">
                    <template #default="{ row }">
                      <el-button size="small" type="primary" plain @click="confirmBind(row)">绑定</el-button>
                    </template>
                  </el-table-column>
                </el-table>
              </el-dialog>
            </el-card>
      </el-tab-pane>
    </el-tabs>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted, onUnmounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import api from '../api'

// 分区标签：默认停在同步配置；切到其他分区时按需刷新对应数据
const activeZkTab = ref('sync')
const onZkTabChange = (name) => {
  if (name === 'sync') loadZk()
  else if (name === 'reconcile') { initReconcileRange(); loadReconcile() }
  else if (name === 'accuracy') { runAccuracy() }
  else if (name === 'person') { loadPersonMap() }
}

// ===== 外部考勤同步（中控智慧云考勤接口） =====
const zkLoading = ref(false)
const zkSaving = ref(false)
const zkTesting = ref(false)
const zkSyncing = ref(false)
const zkRestoreThisRun = ref(false)
const zkPassword = ref('')
const zkToken = ref('')
const zkTestResult = ref(null)
const zkNewTime = ref('')
const zk = ref({
  enabled: false,
  baseUrl: 'http://192.0.2.10:5016',
  username: '',
  passwordSet: false,
  tokenSet: false,
  authMode: 'password',
  lookbackDays: 2,
  intervalMin: 10,
  mode: 'INTERVAL',
  times: [],
  retentionDays: 180,
  lastRun: '',
  lastSuccess: '',
  lastResult: null,
  running: false,
  nextRun: '',
  progress: { pages: 0, totalPages: 0, fetched: 0, percent: 0 },
  manualDeletedCount: 0
})
const zkSaved = ref({ baseUrl: '', username: '' })

const applyZk = (d) => {
  const x = d || {}
  zk.value = {
    enabled: !!x.enabled,
    baseUrl: x.baseUrl || 'http://192.0.2.10:5016',
    username: x.username || '',
    passwordSet: !!x.passwordSet,
    tokenSet: !!x.tokenSet,
    authMode: x.authMode || 'password',
    lookbackDays: x.lookbackDays != null ? x.lookbackDays : 2,
    intervalMin: x.intervalMin != null ? x.intervalMin : 10,
    mode: x.mode === 'FIXED' ? 'FIXED' : 'INTERVAL',
    times: Array.isArray(x.times) ? x.times.slice() : [],
    retentionDays: x.retentionDays != null ? x.retentionDays : 180,
    lastRun: x.lastRun || '',
    lastSuccess: x.lastSuccess || '',
    lastResult: x.lastResult || null,
    running: !!x.running,
    nextRun: x.nextRun || '',
    progress: x.progress || { pages: 0, totalPages: 0, fetched: 0, percent: 0 },
    manualDeletedCount: x.manualDeletedCount != null ? x.manualDeletedCount : 0
  }
  zkSaved.value = { baseUrl: zk.value.baseUrl, username: zk.value.username }
}

const loadZk = async () => {
  zkLoading.value = true
  try {
    const data = await api.config.getZkSync()
    applyZk(data)
    return data
  } catch (e) { /* 拦截器已提示 */ }
  finally { zkLoading.value = false }
}

const load = async () => {
  await loadZk()
  initReconcileRange()
  loadReconcile()
  runAccuracy()
  loadPersonMap()
}

const targetChanged = () => {
  const base = (zk.value.baseUrl || '').trim()
  const user = (zk.value.username || '').trim()
  return base !== (zkSaved.value.baseUrl || '') || user !== (zkSaved.value.username || '')
}

// 令牌输入：留空=不修改；CLEAR=清除；其余=新令牌
const zkTokenPayload = () => {
  const v = (zkToken.value || '').trim()
  if (!v) return null
  if (v.toUpperCase() === 'CLEAR' || v.toUpperCase() === 'NEW') return '__CLEAR__'
  return v
}

const zkAddTime = (val) => {
  const t = (val || '').trim()
  if (!t) return
  if (!zk.value.times.includes(t)) {
    zk.value.times.push(t)
    zk.value.times.sort()
  }
  zkNewTime.value = ''
}

const saveZk = async () => {
  if (!zk.value.baseUrl || !zk.value.baseUrl.trim()) {
    ElMessage.warning('请填写接口地址')
    return
  }
  if (zk.value.mode === 'FIXED' && (!zk.value.times || !zk.value.times.length)) {
    ElMessage.warning('每天定时同步至少需要设置 1 个拉取时刻')
    return
  }
  const tokenPayload = zkTokenPayload()
  const willUseToken = zk.value.tokenSet ? tokenPayload !== '__CLEAR__' : !!tokenPayload
  // 只在"用密码方式"且地址/账号变更时才强制重填密码
  if (!willUseToken && zk.value.passwordSet && !zkPassword.value && targetChanged()) {
    ElMessage.warning('接口地址或账号已变更，请重新填写登录密码（或粘贴访问令牌）后保存')
    return
  }
  zkSaving.value = true
  try {
    const payload = {
      enabled: zk.value.enabled,
      baseUrl: zk.value.baseUrl.trim(),
      username: (zk.value.username || '').trim(),
      lookbackDays: zk.value.lookbackDays,
      intervalMin: zk.value.intervalMin,
      mode: zk.value.mode,
      times: (zk.value.times || []).join(','),
      retentionDays: zk.value.retentionDays
    }
    if (zkPassword.value) payload.password = zkPassword.value
    if (tokenPayload) payload.token = tokenPayload
    const res = await api.config.saveZkSync(payload)
    applyZk(res)
    zkPassword.value = ''
    zkToken.value = ''
    ElMessage.success('外部考勤同步配置已保存')
  } catch (e) { /* 拦截器已提示 */ }
  finally { zkSaving.value = false }
}

const testZk = async () => {
  zkTestResult.value = null
  const tokenPayload = zkTokenPayload()
  const willUseToken = tokenPayload && tokenPayload !== '__CLEAR__'
  if (!willUseToken && zk.value.passwordSet && !zkPassword.value && targetChanged()) {
    ElMessage.warning('接口地址或账号已变更，请重新填写登录密码（或粘贴访问令牌）后测试连接')
    return
  }
  zkTesting.value = true
  try {
    const payload = {
      baseUrl: (zk.value.baseUrl || '').trim(),
      username: (zk.value.username || '').trim()
    }
    if (zkPassword.value) payload.password = zkPassword.value
    if (willUseToken) payload.token = tokenPayload
    const r = await api.config.testZkSync(payload)
    zkTestResult.value = {
      ok: !!r.ok,
      message: r.message || (r.ok ? '连接成功' : '连接失败'),
      durationMs: r.durationMs,
      diagnosis: r.diagnosis || null
    }
    if (r.ok) ElMessage.success(r.message || '连接成功')
    else ElMessage.error(r.message || '连接失败')
  } catch (e) { /* 拦截器已提示 */ }
  finally { zkTesting.value = false }
}

const runZk = async () => {
  let restore = zkRestoreThisRun.value
  if (restore) {
    try {
      // 先取最新待恢复条数，避免页面打开后在其他页面删过数据导致确认框数字过旧
      const c = await api.config.getZkSync()
      const n = c && c.manualDeletedCount != null ? c.manualDeletedCount : 0
      zk.value.manualDeletedCount = n
      if (n > 0) {
        await ElMessageBox.confirm(
          `本次同步将先清除 ${n} 条「人工删除」标记，并把对应外部打卡重新投影回「考勤记录」。\n\n该操作仅对本次立即同步生效，完成后自动取消勾选，不会保存为配置。`,
          '本次同步恢复已删除记录',
          { type: 'warning', confirmButtonText: '确认并同步', cancelButtonText: '取消' }
        )
      } else {
        ElMessage.info('当前没有已删除的外部投影，将按普通同步执行')
        restore = false
      }
    } catch (e) { return }
  }
  zkSyncing.value = true
  startZkPoll()
  try {
    const r = await api.config.runZkSync(restore)
    if (r && r.ok) {
      const restored = r.restoredDeleted > 0 ? `（已清除 ${r.restoredDeleted} 条删除标记）` : ''
      ElMessage.success((r.message || '外部考勤同步完成') + restored)
    } else {
      ElMessage.warning((r && r.message) || '外部考勤同步未完全成功')
    }
    await loadZk()
  } catch (e) { /* 拦截器已提示 */ }
  finally {
    stopZkPoll()
    zkSyncing.value = false
    zkRestoreThisRun.value = false   // 单次生效：无论成功失败都复位，避免下次自动带上
  }
}

// 同步执行中轮询进度（每 1.5s 取 pages/totalPages/fetched），完成后停止
let zkPollTimer = null
const stopZkPoll = () => {
  if (zkPollTimer) { clearInterval(zkPollTimer); zkPollTimer = null }
}
const startZkPoll = () => {
  stopZkPoll()
  zkPollTimer = setInterval(async () => {
    try {
      const d = await api.config.getZkSync()
      if (!d) return
      zk.value.running = !!d.running
      zk.value.progress = d.progress || { pages: 0, totalPages: 0, fetched: 0, percent: 0 }
      zk.value.nextRun = d.nextRun || ''
    } catch (e) { /* 忽略轮询失败 */ }
  }, 1500)
}
onUnmounted(stopZkPoll)

// ===== 同步对账中心 =====
const recLoading = ref(false)
const recData = ref(null)
const recQuery = reactive({ startDate: '', endDate: '', state: 'ALL', keyword: '', page: 1, size: 20 })
const recStateOptions = [
  { value: 'ALL', label: '全部状态' },
  { value: 'PROJECTED', label: '已投影' },
  { value: 'MANUAL_DELETED', label: '人工删除保留' },
  { value: 'MANUAL_EDITED', label: '人工修改保留' },
  { value: 'NO_PUNCH', label: '未打卡' },
  { value: 'DUPLICATE', label: '重复' },
  { value: 'CONFLICT', label: '冲突' },
  { value: 'ERROR', label: '异常' },
  { value: 'OTHER', label: '其他' }
]
const recSummary = computed(() => (recData.value && recData.value.summary) || {})
const recDef = computed(() => (recData.value && recData.value.definitions) || {})
const recPage = computed(() => (recData.value && recData.value.pageInfo) || { page: 1, size: 20, total: 0, pages: 0 })

const fmtLocalDate = (d) => `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`

// 默认优先使用最近一次同步的窗口；没有摘要时回退最近 7 天
const initReconcileRange = () => {
  const lr = zk.value.lastResult
  if (lr && lr.windowStart && lr.windowEnd) {
    recQuery.startDate = String(lr.windowStart).slice(0, 10)
    recQuery.endDate = String(lr.windowEnd).slice(0, 10)
  } else {
    const now = new Date()
    const start = new Date(now)
    start.setDate(start.getDate() - 6)
    recQuery.startDate = fmtLocalDate(start)
    recQuery.endDate = fmtLocalDate(now)
  }
}

const loadReconcile = async () => {
  if (!recQuery.startDate || !recQuery.endDate) return
  recLoading.value = true
  try {
    recData.value = await api.config.getZkReconcile({
      startDate: recQuery.startDate,
      endDate: recQuery.endDate,
      state: recQuery.state || 'ALL',
      keyword: (recQuery.keyword || '').trim(),
      page: recQuery.page,
      size: recQuery.size
    })
  } catch (e) { /* 拦截器已提示 */ }
  finally { recLoading.value = false }
}

const resetReconcileRange = () => {
  initReconcileRange()
  recQuery.page = 1
  loadReconcile()
  runAccuracy()
}

const onReconcileSearch = () => {
  recQuery.page = 1
  loadReconcile()
  runAccuracy()
}

const onReconcileSizeChange = () => {
  recQuery.page = 1
  loadReconcile()
}

const pickReconcileDay = (row) => {
  if (!row || !row.day) return
  recQuery.startDate = row.day
  recQuery.endDate = row.day
  recQuery.page = 1
  loadReconcile()
  runAccuracy()
}

const recRowState = (row) => {
  if (!row) return 'OTHER'
  const t = row.workAttendanceDate
  if (!t || String(t).startsWith('0001-01-01')) return 'NO_PUNCH'
  const s = row.projectState || ''
  return ['PROJECTED', 'MANUAL_DELETED', 'MANUAL_EDITED', 'DUPLICATE', 'CONFLICT', 'ERROR'].includes(s) ? s : 'OTHER'
}
const recStateText = (s) => ({
  PROJECTED: '已投影',
  MANUAL_DELETED: '人工删除保留',
  MANUAL_EDITED: '人工修改保留',
  NO_PUNCH: '未打卡',
  DUPLICATE: '重复',
  CONFLICT: '冲突',
  ERROR: '异常',
  OTHER: '其他'
}[s] || s || '其他')
const recStateTag = (s) => ({
  PROJECTED: 'success',
  MANUAL_DELETED: 'warning',
  MANUAL_EDITED: 'warning',
  NO_PUNCH: 'info',
  DUPLICATE: 'info',
  CONFLICT: 'danger',
  ERROR: 'danger',
  OTHER: 'info'
}[s] || 'info')
const recDateOnly = (t) => t ? String(t).slice(0, 10) : '-'
const recWorkTime = (row) => {
  const t = row && row.workAttendanceDate
  if (!t || String(t).startsWith('0001-01-01')) return '未打卡'
  return String(t).replace('T', ' ')
}
const recDefLabel = (key) => ({
  total: '拉取原始行', noPunch: '未打卡', effective: '有效打卡', projected: '已投影',
  localProjected: '本地外部考勤记录', manualKept: '人工保留', duplicate: '重复',
  conflict: '冲突', error: '异常', other: '其他'
}[key] || key)

// ===== 数据准确性测试工作台 =====
const accLoading = ref(false)
const accData = ref(null)
const runAccuracy = async () => {
  if (!recQuery.startDate || !recQuery.endDate) return
  accLoading.value = true
  try {
    accData.value = await api.config.getZkAccuracy({
      startDate: recQuery.startDate,
      endDate: recQuery.endDate
    })
  } catch (e) { /* 拦截器已提示 */ }
  finally { accLoading.value = false }
}
const accOverallText = (s) => ({ PASS: '全部通过', WARN: '存在需关注项', FAIL: '存在未通过项' }[s] || s || '-')
const accOverallType = (s) => (s === 'PASS' ? 'success' : (s === 'WARN' ? 'warning' : 'error'))

// ===== 外部人员匹配治理 =====
const pmLoading = ref(false)
const pmStatus = ref('UNMATCHED')
const pmKeyword = ref('')
const pmRows = ref([])
const pmPage = reactive({ page: 1, size: 20, total: 0 })
const pmUnmatchedCount = ref(0)
const pmMappedCount = ref(0)
const pmDialogVisible = ref(false)
const pmBinding = reactive({ externalCode: '', externalName: '' })
const pmCandidateKeyword = ref('')
const pmCandidates = ref([])
const pmCandidateLoading = ref(false)

const loadPersonMap = async () => {
  pmLoading.value = true
  try {
    const r = await api.config.getPersonMapList({
      status: pmStatus.value,
      keyword: (pmKeyword.value || '').trim(),
      page: pmPage.page,
      size: pmPage.size
    })
    pmRows.value = r.rows || []
    pmPage.total = (r.pageInfo && r.pageInfo.total) || 0
    pmUnmatchedCount.value = r.unmatchedCount != null ? r.unmatchedCount : 0
    pmMappedCount.value = r.mappedCount != null ? r.mappedCount : 0
  } catch (e) { /* 拦截器已提示 */ }
  finally { pmLoading.value = false }
}
const onPersonMapSearch = () => {
  pmPage.page = 1
  loadPersonMap()
}
const openBindDialog = async (row) => {
  pmBinding.externalCode = row.externalCode || ''
  pmBinding.externalName = row.externalName || ''
  pmCandidateKeyword.value = row.externalName || ''
  pmDialogVisible.value = true
  await searchCandidates()
}
const searchCandidates = async () => {
  pmCandidateLoading.value = true
  try {
    pmCandidates.value = await api.config.searchPersonMapPersons((pmCandidateKeyword.value || '').trim())
  } catch (e) { /* 拦截器已提示 */ }
  finally { pmCandidateLoading.value = false }
}
const confirmBind = async (person) => {
  try {
    await ElMessageBox.confirm(
      `确认将外部工号「${pmBinding.externalCode}」绑定到 ${person.name}（考勤号 ${person.attNumber}）？\n\n绑定不修改人员考勤号，投影时优先按绑定关系归属；下次同步生效。`,
      '绑定外部工号',
      { type: 'warning', confirmButtonText: '确认绑定', cancelButtonText: '取消' }
    )
  } catch (e) { return }
  try {
    await api.config.bindPersonMap({ externalCode: pmBinding.externalCode, personId: person.id })
    ElMessage.success('绑定成功，下次同步将按该人员投影；如需立即生效请重新同步')
    pmDialogVisible.value = false
    await loadPersonMap()
    runAccuracy()
  } catch (e) { /* 拦截器已提示 */ }
}
const unbindMap = async (row) => {
  try {
    await ElMessageBox.confirm(
      `确认解除外部工号「${row.externalCode}」与 ${row.personName || '人员#' + row.personId} 的绑定？`,
      '解除绑定', { type: 'warning', confirmButtonText: '确认解除', cancelButtonText: '取消' }
    )
  } catch (e) { return }
  try {
    await api.config.unbindPersonMap({ externalCode: row.externalCode })
    ElMessage.success('已解除绑定')
    await loadPersonMap()
    runAccuracy()
  } catch (e) { /* 拦截器已提示 */ }
}

onMounted(() => {
  load()
})
</script>

<style scoped>
.section-tabs :deep(.el-tabs__content) { padding-top: 14px; }
.section-tabs :deep(.el-tab-pane > .el-card:first-child) { margin-top: 0 !important; }
.rec-summary-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 10px;
  margin: 4px 0 14px;
}
.rec-stat {
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  padding: 10px 12px;
  background: var(--el-fill-color-lighter);
}
.rec-stat-num {
  font-size: 20px;
  font-weight: 600;
  line-height: 1.2;
  color: var(--el-text-color-primary);
}
.rec-stat-label {
  margin-top: 4px;
  color: var(--el-text-color-secondary);
  font-size: 12px;
  display: flex;
  align-items: center;
  gap: 4px;
}
.rec-stat-sub {
  margin-top: 2px;
  color: var(--el-text-color-secondary);
  font-size: 11px;
}
@media (max-width: 900px) {
  .rec-summary-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>
