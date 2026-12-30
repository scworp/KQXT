import { ref } from 'vue'

/**
 * 分页列表通用逻辑。
 *
 * 各页面过去各自重复实现「loading 开关 + rows/total 赋值 + try/finally」，
 * 改一处提示文案或加一个「加载后处理」要动多个文件，且容易漏掉 loading 复位。
 *
 * 约定：
 *  - 入参 query 就是页面原有的筛选对象（含 page / size），保持 el-pagination 的 v-model 不变；
 *  - 错误提示统一由 axios 响应拦截器按后端 code 弹出（含 blob 导出的 JSON 错误），
 *    所以这里只负责 loading 复位，不重复弹「加载失败」；
 *  - 返回的 rows 可改名对接模板：`const { rows: tableData, ... } = usePageList(...)`。
 *
 * @param {object} query   页面的筛选对象（reactive），必须含 page/size 才能被 search() 重置
 * @param {(q: object) => Promise<any>} fetch 请求函数，接收 query 返回 { records, total }
 * @param {{ transform?: (res:any)=>any[], onLoaded?: (res:any)=>any }} [options]
 */
export function usePageList(query, fetch, options = {}) {
  const { transform, onLoaded } = options
  const loading = ref(false)
  const rows = ref([])
  const total = ref(0)

  const load = async () => {
    loading.value = true
    try {
      const res = await fetch(query)
      rows.value = transform ? transform(res) : (res?.records ?? [])
      total.value = res?.total ?? rows.value.length
      if (onLoaded) await onLoaded(res)
      return res
    } finally {
      loading.value = false
    }
  }

  /** 条件变化后回到第一页再查 */
  const search = () => {
    if (query && 'page' in query) query.page = 1
    return load()
  }

  return { loading, rows, total, load, search }
}
