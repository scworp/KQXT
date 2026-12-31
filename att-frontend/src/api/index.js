import axios from 'axios'
import { ElMessage } from 'element-plus'

const http = axios.create({
  baseURL: '/api',
  timeout: 60000
})

// 请求拦截器：自动带Token
http.interceptors.request.use(config => {
  const token = localStorage.getItem('att_token')
  if (token) config.headers.Authorization = `Bearer ${token}`
  return config
})

// 响应拦截器
http.interceptors.response.use(
  res => {
    // Blob响应（导出下载）直接透传；若后端实际返回的是JSON错误则解析提示
    if (res.config.responseType === 'blob') {
      if (res.data && res.data.type && res.data.type.indexOf('application/json') !== -1) {
        return res.data.text().then(text => {
          let msg = '请求失败'
          try { msg = JSON.parse(text).msg || msg } catch (e) { /* ignore */ }
          ElMessage.error(msg)
          const err = new Error(msg)
          err.handled = true // 拦截器已弹出真实原因，页面 catch 不再重复弹兜底提示
          return Promise.reject(err)
        })
      }
      return res.data
    }
    if (res.data.code === 200) return res.data.data
    // 登录态失效（账号停用 / 改密后旧Token / 权限版本变化）：清本地会话并回登录页，
    // 避免页面停留在失效会话里反复报错（登录接口本身的 401 是口令错误，仍走下方提示）
    if (res.data.code === 401 && !String(res.config.url || '').includes('/auth/login')) {
      localStorage.removeItem('att_token')
      localStorage.removeItem('att_user')
      if (window.location.pathname !== '/login') window.location.href = '/login'
      return Promise.reject(res.data)
    }
    // silent：批量逐条调用时由调用方统一汇总失败原因，避免一次刷出几十条弹窗
    if (!res.config.silent) ElMessage.error(res.data.msg || '请求失败')
    return Promise.reject(res.data)
  },
  err => {
    if (err.response && err.response.status === 401) {
      localStorage.removeItem('att_token')
      localStorage.removeItem('att_user')
      window.location.href = '/login'
      return Promise.reject(err)
    }
    if (err.response && err.response.status === 403) {
      if (!err.config || !err.config.silent) {
        ElMessage.error((err.response.data && err.response.data.msg) || '权限不足')
      }
      return Promise.reject(err)
    }
    if (!err.config || !err.config.silent) ElMessage.error(err.message || '网络错误')
    return Promise.reject(err)
  }
)

export const api = {
  // 系统配置（名称等）
  config: {
    getPublic: () => http.get('/config/public'),
    getSystem: () => http.get('/config/system'),
    saveSystem: (d) => http.put('/config/system', d),
    getWebhookMap: () => http.get('/config/webhookMap'),
    saveWebhookMap: (d) => http.put('/config/webhookMap', d),
    // 外部考勤接口同步（中控智慧云考勤）：配置/测试连接/立即同步
    getZkSync: () => http.get('/config/zkSync'),
    saveZkSync: (d) => http.put('/config/zkSync', d),
    testZkSync: (d) => http.post('/config/zkSync/test', d || {}),
    // 立即同步最多 5 分钟（后端单次时长上限），前端超时相应放宽避免中途报错
    runZkSync: (restoreDeleted = false) => http.post('/config/zkSync/run', null, {
      params: restoreDeleted ? { restoreDeleted: true } : {},
      timeout: 600000
    }),
    // 同步对账中心：按日期范围/状态/关键词实时统计与明细
    getZkReconcile: (params) => http.get('/config/zkSync/reconcile', { params }),
    // 数据准确性测试工作台：跨层一致性检查
    getZkAccuracy: (params) => http.get('/config/zkSync/accuracy', { params }),
    // 外部人员匹配治理
    getPersonMapList: (params) => http.get('/config/zkSync/personMap/list', { params }),
    searchPersonMapPersons: (keyword) => http.get('/config/zkSync/personMap/persons', { params: { keyword } }),
    bindPersonMap: (d) => http.post('/config/zkSync/personMap/bind', d),
    unbindPersonMap: (d) => http.post('/config/zkSync/personMap/unbind', d),
    // 后台任务健康快照（任务台账最近执行/失败/超时）
    getTaskStatus: () => http.get('/config/tasks'),
    // 数据保留策略（操作审计日志保留天数）
    getRetention: () => http.get('/config/retention'),
    saveRetention: (d) => http.put('/config/retention', d),
    // 备份与恢复（列表/立即备份/校验/下载/恢复预检）
    getBackups: () => http.get('/config/backups'),
    runBackup: () => http.post('/config/backups/run', null, { timeout: 120000 }),
    verifyBackup: (name) => http.post('/config/backups/verify', { name }),
    restorePreflight: (name) => http.post('/config/backups/restorePreflight', { name }),
    restoreBackup: (name) => http.post('/config/backups/restore', { name }, { timeout: 20000 }),
    lastRestore: () => http.get('/config/backups/lastRestore'),
    clearLastRestore: () => http.delete('/config/backups/lastRestore'),
    downloadBackup: (name) => http.get('/config/backups/download', {
      params: { name }, responseType: 'blob', timeout: 300000
    }),
    // 消息提醒 Webhook
    getNotify: () => http.get('/config/notify'),
    saveNotify: (d) => http.put('/config/notify', d),
    testNotify: (d) => http.post('/config/notify/test', d, { timeout: 30000 })
  },
  // 顶栏状态（外部同步摘要 + 待处置异常数）
  header: {
    status: () => http.get('/header/status', { silent: true })
  },
  // 认证
  auth: {
    login: (d) => http.post('/auth/login', d),
    info: () => http.get('/auth/info'),
    changePassword: (d) => http.post('/auth/changePassword', d)
  },
  // 人员
  person: {
    page: (p) => http.get('/person/page', { params: p }),
    stats: (department) => http.get('/person/stats', { params: { department } }),
    list: () => http.get('/person/list'),
    departments: () => http.get('/person/departments'),
    get: (id) => http.get(`/person/${id}`),
    save: (d) => http.post('/person', d),
    update: (d) => http.put('/person', d),
    delete: (id) => http.delete(`/person/${id}`),
    restore: (id) => http.put(`/person/${id}/restore`),
    toggleStatus: (id, s, leaveDate) => http.put(`/person/${id}/status`, null, { params: { status: s, leaveDate } }),
    setExempt: (id, d) => http.put(`/person/${id}/exempt`, d),
    checkAttNumber: (attNumber, excludeId) => http.get('/person/checkAttNumber', { params: { attNumber, excludeId } }),
    // 批量导入人员花名册：解析可能涉及上百行，单独放宽超时
    import: (file, onProgress) => {
      const fd = new FormData()
      fd.append('file', file)
      return http.post('/person/import', fd, {
        headers: { 'Content-Type': 'multipart/form-data' },
        timeout: 300000,
        onUploadProgress: onProgress
      })
    }
  },
  // 部门管理（名称唯一清单：人员下拉、导入/抓取归口的依据）
  department: {
    list: () => http.get('/department/list'),
    enabled: () => http.get('/department/enabled'),
    save: (d) => http.post('/department', d),
    delete: (id) => http.delete(`/department/${id}`),
    fixPreview: () => http.get('/department/fixPreview'),
    fixRecords: () => http.post('/department/fixRecords')
  },
  // 设备
  device: {
    list: () => http.get('/device/list'),
    save: (d) => http.post('/device', d),
    update: (d) => http.put('/device', d),
    delete: (id) => http.delete(`/device/${id}`),
    // 4370 主动拉取
    pullNow: (id) => http.post(`/device/${id}/pull`),
    pullAll: () => http.post('/device/pullAll'),
    // 拉取型设备连通性测试（4370 握手 / 海康 ISAPI deviceInfo）
    test: (id) => http.post(`/device/${id}/test`),
    // 抓取开关 + 同步时机
    getPullConfig: () => http.get('/device/pullConfig'),
    savePullConfig: (c) => http.put('/device/pullConfig', c),
    setPullEnabled: (id, enabled) =>
      http.put(`/device/${id}/pullEnabled`, null, { params: { enabled: enabled ? 1 : 0 } }),
    healthCheck: (ip, port = 4370) => http.get('/device/healthCheck', { params: { ip, port } })
  },
  // 规则
  rule: {
    list: () => http.get('/rule/list'),
    get: (id) => http.get(`/rule/${id}`),
    periods: (id) => http.get(`/rule/${id}/periods`),
    coverage: (id) => http.get(`/rule/${id}/coverage`),
    overview: () => http.get('/rule/overview'),
    suggestions: (days = 90) => http.get('/rule/suggestions', { params: { days } }),
    impact: (d) => http.post('/rule/impact', d),
    // I6 规则沙盘：只读试算，不落库
    sandboxContext: (attNumber, date) => http.get('/rule/sandbox/context', { params: { attNumber, date } }),
    sandboxSimulate: (d) => http.post('/rule/sandbox/simulate', d),
    scopePersons: (p) => http.get('/rule/scope/persons', { params: p }),
    save: (d) => http.post('/rule', d),
    setEnabled: (id, enabled) => http.put(`/rule/${id}/enabled`, null, { params: { enabled } }),
    delete: (id) => http.delete(`/rule/${id}`)
  },
  // 记录
  record: {
    page: (p) => http.get('/record/page', { params: p }),
    byDate: (date) => http.get('/record/byDate', { params: { date } }),
    // 单点按需查看精确打卡时刻（须超管在系统设置中开启开关；仅考勤管理员可用，VIEWER/EMPLOYEE 一律被拒）
    punchTime: (id) => http.get('/record/punchTime', { params: { id } }),
    dates: () => http.get('/record/dates'),
    syncNotice: () => http.get('/record/syncNotice'),
    webhook: (d) => http.post('/record/webhook', d),
    delete: (id) => http.delete(`/record/${id}`),
    // 直接改打卡时间（超管专属，页面不产生"已修正"标记）
    updateTime: (id, d) => http.put(`/record/${id}/time`, d),
    // 补卡：为缺卡人员新增一条打卡记录（超管专属）
    supplement: (d) => http.post('/record/supplement', d),
    // 按当前规则重算指定日期范围的打卡类型（超管专属）
    recalcType: (d) => http.post('/record/recalcType', d),
    deleteBatch: (ids) => http.delete('/record/batch', { data: { ids } }),
    count: (p) => http.get('/record/count', { params: p }),
    deleteByFilter: (p) => http.delete('/record/byFilter', { params: { ...p, confirmAll: true } }),
    // 删除前影响范围预览（按来源/涉及人数/日期/样例）
    deletePreview: (p) => http.get('/record/deletePreview', { params: p }),
    // 删除记录回收站（30 天内可恢复）
    recycle: (p) => http.get('/record/recycle', { params: p }),
    restoreRecycle: (ids) => http.post('/record/recycle/restore', { ids }),
    // 导入可能耗时较长（大文件解析 + 入库），单独放宽超时并回传上传进度
    import: (file, onProgress) => {
      const fd = new FormData()
      fd.append('file', file)
      return http.post('/record/import', fd, {
        headers: { 'Content-Type': 'multipart/form-data' },
        timeout: 600000,
        onUploadProgress: onProgress
      })
    },
    // 导入前预检：只解析不入库，返回格式/样例/缺失字段统计
    previewImport: (file) => {
      const fd = new FormData()
      fd.append('file', file)
      return http.post('/record/importPreview', fd, {
        headers: { 'Content-Type': 'multipart/form-data' },
        timeout: 120000
      })
    },
    // 可撤销的手动导入批次（误导入救援）
    importBatches: (limit = 20) => http.get('/record/importBatches', { params: { limit } }),
    // 按批次撤销：只删本批记录，人工修正保留
    rollbackBatch: (batchNo, remark) => http.post('/record/rollbackBatch', { batchNo, remark }),
    // 导入归属纠正（I5）：把本批某占位考勤号的记录改归属到点选的人员
    reassignImport: (d) => http.post('/record/reassignImport', d)
  },
  // 日汇总
  daily: {
    byDate: (date, department) => http.get('/daily/byDate', { params: { date, department } }),
    byRange: (s, e) => http.get('/daily/byRange', { params: { startDate: s, endDate: e } }),
    byPerson: (a, s, e) => http.get('/daily/byPerson', { params: { attNumber: a, startDate: s, endDate: e } }),
    page: (p) => http.get('/daily/page', { params: p }),
    dashboard: (date) => http.get('/daily/dashboard', { params: { date } }),
    summaryDept: (s, e, department) => http.get('/daily/summary/dept', { params: { startDate: s, endDate: e, department } }),
    generate: (date) => http.post('/daily/generate', null, { params: { date } }),
    handle: (d, opts) => http.put('/daily/handle', d, opts),
    // 撤销处置：恢复待处置并回滚本次处置写入的修正记录（同权 daily.handle）
    unhandle: (d, opts) => http.put('/daily/unhandle', d, opts),
    analysis: (date) => http.get('/daily/analysis', { params: { date } })
  },
  // 白名单
  whitelist: {
    list: () => http.get('/whitelist/list'),
    enabled: () => http.get('/whitelist/enabled'),
    save: (d) => http.post('/whitelist', d),
    update: (d) => http.put('/whitelist', d),
    delete: (id) => http.delete(`/whitelist/${id}`),
    toggle: (id, e) => http.put(`/whitelist/${id}/enabled`, null, { params: { enabled: e } }),
    run: (date, id) => http.post('/whitelist/run', null, { params: { date, id } }),
    runRange: (startDate, endDate, id) => http.post('/whitelist/run', null, { params: { startDate, endDate, id } }),
    randomWindows: () => http.get('/whitelist/randomWindows'),
    saveRandomWindows: (d) => http.put('/whitelist/randomWindows', d)
  },
  // 休息日
  holiday: {
    list: () => http.get('/holiday/list'),
    byMonth: (y, m) => http.get('/holiday/byMonth', { params: { year: y, month: m } }),
    save: (d) => http.post('/holiday', d),
    delete: (id) => http.delete(`/holiday/${id}`),
    sync: (year) => http.post('/holiday/sync', null, { params: { year } }),
    importFile: (file) => {
      const fd = new FormData()
      fd.append('file', file)
      return http.post('/holiday/import', fd, { headers: { 'Content-Type': 'multipart/form-data' } })
    }
  },
  // 用户管理
  user: {
    page: (p) => http.get('/user/page', { params: p }),
    list: () => http.get('/user/list'),
    save: (d) => http.post('/user', d),
    update: (d) => http.put('/user', d),
    delete: (id) => http.delete(`/user/${id}`),
    checkAtt: (attNumber, excludeId) => http.get('/user/checkAtt', { params: { attNumber, excludeId } }),
    assignableRoles: () => http.get('/user/assignableRoles'),
    // 管理员重置他人密码：不传 password 由后端生成随机密码，明文仅在本次响应返回
    resetPassword: (id, password) => http.put(`/user/${id}/resetPassword`, { password })
  },
  // 角色菜单配置（历史能力，权限模型上线后由角色权限模板取代）
  role: {
    menus: () => http.get('/role/menus'),
    saveMenus: (d) => http.put('/role/menus', d)
  },
  // 功能点权限：角色模板与账号级差异
  perm: {
    defs: () => http.get('/perm/defs'),
    roles: () => http.get('/perm/roles'),
    saveRole: (d) => http.put('/perm/roles', d),
    ofUser: (id) => http.get(`/perm/user/${id}`),
    saveUser: (id, d) => http.put(`/perm/user/${id}`, d)
  },
  // 考勤统计点列模型（状态列按规则动态生成）
  status: {
    points: () => http.get('/status/points')
  },
  // 考勤状态修正（超管，粒度：时段×方向）；支持外出/请假表解析与批量修正
  fix: {
    add: (d) => http.post('/fix', d),
    batch: (rows, mode) => http.post('/fix/batch' + (mode ? '?mode=' + mode : ''), rows),
    parse: (file) => {
      const fd = new FormData()
      fd.append('file', file)
      return http.post('/fix/parse', fd, { headers: { 'Content-Type': 'multipart/form-data' }, timeout: 300000 })
    },
    // 外出/请假导入标准模板（需 exception.fix 权限，带 Token 下载）
    template: () => http.get('/fix/template', { responseType: 'blob' }),
    cancel: (attNumber, date, periodNo, kind) => http.delete('/fix', { params: { attNumber, date, periodNo, kind } }),
    list: (s, e) => http.get('/fix/list', { params: { startDate: s, endDate: e } }),
    // 集体外出登记：多人 × 多天一键视同出勤，并清理白名单自动卡
    outgoing: (d) => http.post('/fix/outgoing', d),
    // 外出频率统计（按人+日期+半天/时段去重；个人排行仅 fix.mark.hide 授权账号可见）
    outingStats: (p) => http.get('/fix/outingStats', { params: p }),
    outingStatsExport: (p) => http.get('/fix/outingStats/export', { params: p, responseType: 'blob' }),
    // 超管直接编辑：改打卡时间（无记录自动补卡）+ 改考勤状态
    adminEdit: (d) => http.post('/fix/adminEdit', d)
  },
  // 员工自助
  my: {
    daily: (s, e) => http.get('/my/daily', { params: { startDate: s, endDate: e } }),
    records: (s, e) => http.get('/my/records', { params: { startDate: s, endDate: e } })
  },
  // 操作审计
  oplog: {
    page: (p) => http.get('/oplog/page', { params: p }),
    export: (p) => http.get('/oplog/export', { params: p, responseType: 'blob' })
  },
  // 导出
  export: {
    daily: (p) => http.get('/export/daily', { params: p, responseType: 'blob' }),
    exception: (p) => http.get('/export/exception', { params: p, responseType: 'blob' }),
    // 导出与列表同口径：带上当前全部筛选条件；日期留空表示不限区间
    record: (p) => http.get('/export/record', { params: p, responseType: 'blob' }),
    // 人员花名册（含停用/离职，附登录账号绑定情况）
    person: (p) => http.get('/export/person', { params: p, responseType: 'blob' })
  }
}

export default api
