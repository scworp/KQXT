// 页脚版权文案：后端 /config/public 返回生效值（自定义或默认），这里只做本地缓存未就绪时的兜底
export const fallbackCopyright = (systemName) => {
  const name = (systemName || '考勤系统').trim() || '考勤系统'
  return `© ${new Date().getFullYear()} ${name} 版权所有`
}

// 系统名称断行（登录页 / 侧栏共用）：在「考勤管理系统 / 考勤系统」业务后缀前整体换行，
// 避免自动折行把「管理」等词拆开；无前缀或短名（如默认「考勤系统」）保持单行 sub=''
export const splitSystemTitle = (systemName) => {
  const name = (systemName || '考勤系统').trim() || '考勤系统'
  for (const key of ['考勤管理系统', '考勤系统']) {
    const idx = name.indexOf(key)
    if (idx > 0) return { main: name.slice(0, idx), sub: name.slice(idx) }
  }
  return { main: name, sub: '' }
}

// 默认浏览器标签页图标（与 index.html 内联 SVG 一致；未设置自定义 LOGO 时恢复）
export const DEFAULT_FAVICON = "data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 32 32'%3E%3Crect width='32' height='32' rx='7' fill='%23409eff'/%3E%3Ccircle cx='16' cy='16' r='9' fill='none' stroke='%23fff' stroke-width='2.5'/%3E%3Cpath d='M16 10v6l4 2' fill='none' stroke='%23fff' stroke-width='2.5' stroke-linecap='round'/%3E%3C/svg%3E"

export const getCachedLogo = () => localStorage.getItem('att_logo') || ''

// 同步浏览器标签页 favicon：自定义 LOGO 优先，留空恢复默认图标
export const applyFavicon = (logo) => {
  let link = document.querySelector('link[rel="icon"]')
  if (!link) {
    link = document.createElement('link')
    link.rel = 'icon'
    document.head.appendChild(link)
  }
  link.href = logo || DEFAULT_FAVICON
}

export const setCachedLogo = (logo) => {
  const v = logo || ''
  if (v) localStorage.setItem('att_logo', v)
  else localStorage.removeItem('att_logo')
  applyFavicon(v)
}

// 前端上传校验：与后端 system.logo 口径一致（PNG/JPEG/WebP，解码后 ≤200KB）
export const LOGO_MAX_BYTES = 200 * 1024
export const LOGO_MIME_WHITELIST = ['image/png', 'image/jpeg', 'image/webp']

// 上传后自动去除白底：按白度阈值把近白像素转为透明并柔化边缘，输出 PNG data URL。
// 白底 LOGO 放在深色侧栏会出现白色方块，透明化后可直接融入；原本无白底的图保持原样。
export const removeLogoBackground = (dataUrl) => new Promise((resolve) => {
  const img = new Image()
  img.onload = () => {
    try {
      const maxSide = 512
      const scale = Math.min(1, maxSide / Math.max(img.naturalWidth || 1, img.naturalHeight || 1))
      let w = Math.max(1, Math.round((img.naturalWidth || 1) * scale))
      let h = Math.max(1, Math.round((img.naturalHeight || 1) * scale))
      const makeCanvas = () => {
        const c = document.createElement('canvas')
        c.width = w; c.height = h
        return c
      }
      const c = makeCanvas()
      const ctx = c.getContext('2d', { willReadFrequently: true })
      ctx.drawImage(img, 0, 0, w, h)
      const id = ctx.getImageData(0, 0, w, h)
      const d = id.data
      const HARD = 240, SOFT = 210
      let cleared = 0
      for (let i = 0; i < d.length; i += 4) {
        const a0 = d[i + 3]
        if (a0 < 10) { cleared++; continue }
        const m = Math.min(d[i], d[i + 1], d[i + 2])
        if (m >= HARD) { d[i + 3] = 0; cleared++; continue }
        if (m > SOFT) {
          // 抗锯齿边缘：按白度算 alpha，并反解白底混合色，避免残留浅灰白边
          const a = (HARD - m) / (HARD - SOFT)
          const k = Math.max(0.01, a * a0 / 255)
          for (let ch = 0; ch < 3; ch++) {
            const v = (d[i + ch] - 255 * (1 - k)) / k
            d[i + ch] = Math.max(0, Math.min(255, Math.round(v)))
          }
          d[i + 3] = Math.round(a * a0)
          if (a < 0.5) cleared++
        }
      }
      // 几乎无白底（原本就是透明 PNG / 深色底图）则保留原图，不做重编码
      if (cleared / (w * h) < 0.02) { resolve(dataUrl); return }
      ctx.putImageData(id, 0, 0)
      let out = c.toDataURL('image/png')
      // PNG 无损，必要时等比缩小到后端 200KB 上限内
      let guard = 0
      while (out.length > 270 * 1024 && w > 64 && h > 64 && guard++ < 10) {
        const small = makeCanvas()
        const sctx = small.getContext('2d')
        w = Math.max(64, Math.round(w * 0.85))
        h = Math.max(64, Math.round(h * 0.85))
        small.width = w; small.height = h
        sctx.drawImage(c, 0, 0, w, h)
        out = small.toDataURL('image/png')
      }
      resolve(out)
    } catch (e) {
      resolve(dataUrl)
    }
  }
  img.onerror = () => resolve(dataUrl)
  img.src = dataUrl
})
