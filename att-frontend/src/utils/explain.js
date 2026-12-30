/**
 * 判定解释：把「这一天的迟到/缺卡是怎么算出来的」翻译成可直接发给员工的话。
 *
 * 为什么要单独抽出来：
 *  - 员工问「我明明来了为什么算缺卡」时，管理员看表格也说不清；
 *  - 解释必须与判定同源（窗口、实际打卡、分钟数、规则版本都取自判定结果），
 *    不能另写一套口径，否则解释与实际扣分对不上。
 *
 * 纯函数、无副作用：只读行数据，不请求接口，不改变展示状态。
 */

const STATUS_TEXT = { NORMAL: '正常', LATE: '迟到', MISSING: '缺卡', REST: '休息', PENDING: '待打卡', EXEMPT: '免考勤' }
const HANDLE_TEXT = { CORRECT: '补卡', EXEMPT: '免责', CONFIRM: '确认异常' }

// 统计点的 start/end 是 LocalTime（"08:00" 或 "08:00:00"），punchTime 是 LocalDateTime
const timeOf = (t) => {
  if (!t) return ''
  const s = String(t).replace('T', ' ')
  return s.length > 10 ? s.slice(11, 16) : s.slice(0, 5)
}
const dateTimeOf = (t) => (t ? String(t).replace('T', ' ').slice(0, 16) : '')

const durationText = (minutes) => {
  const m = Number(minutes) || 0
  if (m <= 0) return '0 分钟'
  const h = Math.floor(m / 60)
  const r = m % 60
  return h > 0 ? `${h} 小时 ${r} 分钟` : `${r} 分钟`
}

const pointLine = (p) => {
  const win = p.start || p.end ? `窗口 ${timeOf(p.start) || '—'}–${timeOf(p.end) || '—'}` : ''
  const name = p.name || '统计点'
  // 非超管接口不下发精确打卡时刻（punchTime 为空、punched 为布尔）：此时只说"已打卡"，不显示几点
  const punch = timeOf(p.punchTime) || (p.punched ? '已打卡' : '')

  if (p.fixed) {
    const type = p.fixType ? `为「${p.fixType}」` : '为视同出勤'
    const remark = p.fixRemark ? `（备注：${p.fixRemark}）` : ''
    return `· ${name}：${win}，已人工修正${type}${remark}，以修正为准`
  }
  switch (p.status) {
    case 'LATE':
      return `· ${name}：${win}，实际 ${punch || '无'}，迟到 ${Number(p.lateMinutes) || 0} 分钟`
    case 'MISSING':
      return `· ${name}：${win}，窗口内没有打卡记录，判缺卡`
    case 'PENDING':
      return `· ${name}：${win}，时段尚未结束，暂记待打卡`
    case 'REST':
      return `· ${name}：${win}，休息时段，不参与判定`
    case 'EXEMPT':
      return `· ${name}：${win}，免考勤生效，不参与打卡考核`
    default:
      return `· ${name}：${win}，实际 ${punch || '无'}，正常`
  }
}

export const buildExplanation = (row = {}) => {
  const lines = []
  const who = row.personName || '-'
  const att = row.attNumber ? `（${row.attNumber}）` : ''
  lines.push(`${who}${att} ${row.date || ''} 考勤判定说明`)
  if (row.ruleName) {
    lines.push(`适用规则：${row.ruleName}${row.ruleVersion != null ? ` v${row.ruleVersion}` : ''}`)
  }
  lines.push('')

  const points = Array.isArray(row.points) ? row.points : []
  const abnormalPoints = points.filter(p => ['LATE', 'MISSING'].includes(p.status))
  const pendingPoints = points.filter(p => p.status === 'PENDING')

  if (row.exemptOnDay) {
    const range = row.exemptRange || '长期（不限起止日期）'
    const reason = row.exemptReason ? `；批准说明：${row.exemptReason}` : ''
    lines.push(`该日为免考勤生效日（${range}${reason}）：不参与打卡考核，不判迟到/缺卡。`)
  }
  if (row.holiday) {
    lines.push('该日为休息日：不计出勤，也不判迟到/缺卡，打卡仅作记录。')
  } else if (points.length === 0) {
    lines.push('当天没有配置需要判定的打卡时段。')
  } else {
    for (const p of points) lines.push(pointLine(p))
  }

  // 结论：与表格里的迟到/缺卡列同口径，避免"解释里说没事、表里却扣分"
  const late = Number(row.lateCount) || 0
  const missing = Number(row.missingCount) || 0
  const lateMinutes = Number(row.lateMinutes) || 0
  const parts = []
  if (late) parts.push(`迟到 ${late} 次${lateMinutes ? `（合计 ${lateMinutes} 分钟）` : ''}`)
  if (missing) parts.push(`缺卡 ${missing} 次`)
  if (!row.holiday && points.length) {
    lines.push('')
    lines.push(parts.length ? `结论：${parts.join('、')}。` : '结论：当天无迟到或缺卡。')
  }

  if (!row.holiday && Number(row.workMinutes) > 0) {
    lines.push(`在岗时长：${durationText(row.workMinutes)}（按同一时段签到与签退配对计算，缺签退的时段不计）`)
  }
  if (!row.holiday && pendingPoints.length) {
    lines.push(`另有 ${pendingPoints.length} 个时段尚未结束，暂不计入结论。`)
  }

  if (row.handled === 1) {
    const type = HANDLE_TEXT[row.handleType] || row.handleType || '已处置'
    const remark = row.handleRemark ? `，备注：${row.handleRemark}` : ''
    const when = row.handleTime ? `，${dateTimeOf(row.handleTime)}` : ''
    lines.push(`处置状态：已处置（${type}）${remark}${when}`)
  } else if (abnormalPoints.length) {
    lines.push('处置状态：待处置（管理员可在「异常考勤」页补卡、免责或确认异常）')
  }

  // 口径说明只在真的用到时才写，正常记录不堆术语
  if (late) {
    lines.push('', '计算口径：迟到分钟数以签到窗口截止时间（含规则设置的宽限）为基线；窗口外的打卡不参与判定。')
  }
  if (missing) {
    lines.push('', '缺卡说明：窗口内没有采集到打卡。若实际到岗但设备未记录，可由管理员补卡；确属未到岗则按缺勤处理。')
  }

  return lines.join('\n')
}

export default buildExplanation
