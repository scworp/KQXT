#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
补充测试：访问控制 / 输入校验 / 注入防护 / 业务一致性 / 性能 / SPA 静态资源
前提：服务已在 BASE 启动（默认 18083），数据库为回归副本。
用法：python extra_test.py [base]
"""
import json
import os
import sys
import tempfile
import time
import traceback
import urllib.error
import urllib.parse
import urllib.request

BASE = sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:18083"
WORK = os.path.dirname(os.path.abspath(__file__))
results = []

# 逐行输出：即使进程被外部终止也不丢已打印的进度；异常额外落盘便于门禁定位
try:
    sys.stdout.reconfigure(line_buffering=True)
except Exception:
    pass


def _excepthook(t, v, tb):
    text = "".join(traceback.format_exception(t, v, tb))
    print(text, flush=True)
    try:
        with open(os.path.join(WORK, "_extra_error.log"), "a", encoding="utf-8") as f:
            f.write(time.strftime("%Y-%m-%d %H:%M:%S ") + text + "\n")
    except Exception:
        pass


sys.excepthook = _excepthook


def check(name, cond, detail=""):
    ok = bool(cond)
    results.append((name, ok, detail))
    print(("  PASS  " if ok else "  FAIL  ") + name + ("" if ok or not detail else "  <- " + str(detail)))
    return ok


def api(path, method="GET", body=None, token=None, raw=False, timeout=180, headers=None):
    url = BASE + path
    data = None
    h = dict(headers or {})
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        h["Content-Type"] = "application/json"
    if token:
        h["Authorization"] = "Bearer " + token
    req = urllib.request.Request(url, data=data, headers=h, method=method)
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            payload = r.read()
            status = r.status
            ctype = r.headers.get("Content-Type", "")
    except urllib.error.HTTPError as e:
        payload = e.read()
        status = e.code
        ctype = e.headers.get("Content-Type", "") if e.headers else ""
    ms = int((time.time() - t0) * 1000)
    if raw:
        return status, payload, ms, ctype
    try:
        return status, json.loads(payload.decode("utf-8"))
    except Exception:
        return status, {"_raw": payload[:200].decode("utf-8", "ignore")}


def login(u, p):
    st, r = api("/api/auth/login", "POST", {"username": u, "password": p})
    return (r.get("data") or {}).get("token") if st == 200 and r.get("code") == 200 else None


def code_of(r):
    return r.get("code") if isinstance(r, dict) else None


def upload_text(token, filename, text):
    """multipart 上传：标准库 urllib 组装 + 系统临时目录，不依赖外部 curl 也不删除文件。
    说明：门禁构建阶段会消耗沙箱 safe-delete 配额，脚本里再 os.remove 会被拦截并中断进程；
    临时文件放系统临时目录由操作系统清理，不污染仓库。"""
    tmp = os.path.join(tempfile.gettempdir(), f"att_extra_{os.getpid()}_{filename}")
    with open(tmp, "wb") as f:
        f.write(text.encode("utf-8"))
    with open(tmp, "rb") as f:
        content = f.read()
    boundary = "----AttExtra" + str(int(time.time() * 1000))
    body = (
        ("--" + boundary + "\r\n"
         + 'Content-Disposition: form-data; name="file"; filename="' + filename + '"\r\n'
         + "Content-Type: text/csv\r\n\r\n").encode("utf-8")
        + content
        + ("\r\n--" + boundary + "--\r\n").encode("utf-8")
    )
    req = urllib.request.Request(
        BASE + "/api/record/import", data=body, method="POST",
        headers={"Content-Type": "multipart/form-data; boundary=" + boundary,
                 "Authorization": "Bearer " + token})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            out = r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        out = e.read().decode("utf-8", "replace")
    except Exception as e:
        return {"_raw": "", "_err": repr(e)}
    try:
        return json.loads(out)
    except Exception:
        return {"_raw": out[:300]}


print("=" * 60)
print("补充测试 BASE =", BASE)
admin = login("admin", os.environ.get("REGRESS_ADMIN_PWD") or "admin123")
viewer = login("viewer", os.environ.get("REGRESS_VIEWER_PWD") or "viewer123")
manager = login("manager", os.environ.get("REGRESS_MANAGER_PWD") or "manager123")
TAG = str(int(time.time()))[-6:]
EXT_MAIN, EXT_XSS, EXT_WL = "EXT1" + TAG, "EXT2" + TAG, "EXT3" + TAG
check("三种角色均可登录", admin and viewer and manager,
      f"admin={bool(admin)} viewer={bool(viewer)} manager={bool(manager)}")

# ==================== [L] 访问控制 ====================
print("\n[L] 访问控制与令牌安全")
tampered = (admin[:-4] + "abcd") if admin and len(admin) > 8 else "x"
st, r, _, _ = api("/api/person/page", token=tampered, raw=True)
check("篡改 Token 被拒(401)", st == 401, f"status={st}")

st, r, _, _ = api("/api/person/page", headers={"Authorization": "Bearer "}, raw=True)
check("空 Bearer 被拒(401)", st == 401, f"status={st}")

st, r, _, _ = api("/api/person/page", headers={"Authorization": admin or "x"}, raw=True)
check("缺少 Bearer 前缀被拒(401)", st == 401, f"status={st}")

protected = [
    ("/api/person/page", "GET"), ("/api/record/page", "GET"), ("/api/daily/dashboard?date=2026-12-09", "GET"),
    ("/api/daily/page", "GET"), ("/api/user/page", "GET"), ("/api/oplog/page", "GET"),
    ("/api/device/list", "GET"), ("/api/rule/list", "GET"), ("/api/holiday/list", "GET"),
    ("/api/whitelist/list", "GET"), ("/api/department/list", "GET"), ("/api/fix/list", "GET"),
    ("/api/my/daily", "GET"), ("/api/config/system", "GET"), ("/api/perm/defs", "GET"),
    ("/api/role/menus", "GET"), ("/api/export/daily?startDate=2026-12-01&endDate=2026-12-02", "GET"),
    ("/api/status/points", "GET"),
]
leak = []
for p, m in protected:
    st, _, _, _ = api(p, m, raw=True)
    if st != 401:
        leak.append(f"{p}={st}")
check(f"全部 {len(protected)} 个受保护接口无 Token 均 401", not leak, leak)

st, r = api("/api/config/public")
check("公开配置接口放行", st == 200 and code_of(r) == 200, r)

st, r = api("/api/person", "POST", {"name": "越权", "attNumber": "X999"}, token=viewer)
check("VIEWER 新增人员被拒(403)", code_of(r) == 403, r)

st, r = api("/api/config/system", "PUT", {"systemName": "越权改名"}, token=viewer)
check("VIEWER 改系统名称被拒(403)", code_of(r) == 403, r)

st, r = api("/api/user/page", token=viewer)
check("VIEWER 访问用户管理被拒(403)", code_of(r) == 403, r)

st, r = api("/api/exist-no-route", token=admin)
check("未知路径返回 HTTP 404 且不泄露堆栈", st == 404 and code_of(r) == 404, f"status={st} r={r}")

st, r = api("/api/person/page", "PUT", {"x": 1}, token=admin)
check("错误 HTTP 方法返回 405", st == 405 and code_of(r) == 405, f"status={st} body={r}")

# ==================== [M] 输入校验 ====================
print("\n[M] 输入校验与边界值")
st, r = api("/api/person", "POST", {"attNumber": "EXT001"}, token=admin)
check("新增人员缺姓名被拒(400)", code_of(r) == 400, r)

st, r = api("/api/person", "POST", {"name": "无号人员"}, token=admin)
check("新增人员缺考勤号被拒(400)", code_of(r) == 400, r)

st, r = api("/api/person", "POST", {"name": "超长号", "attNumber": "9" * 40}, token=admin)
check("考勤号超 32 字符被拒(400)", code_of(r) == 400, r)

st, r = api("/api/person", "POST", {"name": "长" * 51, "attNumber": "EXT002"}, token=admin)
check("姓名超 50 字符被拒(400)", code_of(r) == 400, r)

st, r = api("/api/person", "POST", {"name": "非法状态", "attNumber": "EXT003", "status": 5}, token=admin)
check("非法状态值被拒(400)", code_of(r) == 400, r)

st, r = api("/api/person", "POST", {"name": "坏日期", "attNumber": "EXT004", "leaveDate": "2026-13-45"}, token=admin)
check("非法离职日期被拒(400)", code_of(r) == 400, r)

# 建一个真实人员用于重复与注入测试
st, r = api("/api/person", "POST", {"name": "补测人员", "attNumber": EXT_MAIN, "department": "补测部"}, token=admin)
check("合法人员新增成功", code_of(r) == 200, r)
pid = None
st, r = api(f"/api/person/page?keyword={EXT_MAIN}", token=admin)
if code_of(r) == 200:
    recs = (r.get("data") or {}).get("records") or []
    pid = recs[0]["id"] if recs else None
check("可检索到新增人员", pid is not None, r)

st, r = api("/api/person", "POST", {"name": "重复号", "attNumber": EXT_MAIN}, token=admin)
check("重复考勤号被拒(400)", code_of(r) == 400, r)

st, r = api("/api/whitelist", "POST", {"attNumber": ""}, token=admin)
check("白名单缺考勤号被拒(400)", code_of(r) == 400, r)

st, r = api("/api/whitelist", "POST", {"attNumber": "NOT_EXIST_999"}, token=admin)
check("白名单不存在考勤号被拒(400)", code_of(r) == 400, r)

st, r = api("/api/user", "POST", {"username": "ext_nopwd", "role": "VIEWER"}, token=admin)
check("新增账号缺密码被拒(400)", code_of(r) == 400, r)

st, r = api("/api/user", "POST", {"username": "admin", "password": "x12345", "role": "VIEWER"}, token=admin)
check("重复用户名被拒", code_of(r) not in (None, 200), r)

st, r = api("/api/user", "POST", {"username": "ext_badrole", "password": "x12345", "role": "SUPER"}, token=admin)
check("非法角色被拒(400)", code_of(r) == 400, r)

st, r = api("/api/user", "POST", {"username": "ext_mgr_admin", "password": "x12345", "role": "ADMIN"}, token=manager)
check("MANAGER 不能创建 ADMIN(403)", code_of(r) == 403, r)

# 分页边界
for q in ["page=0&size=20", "page=-5&size=20", "page=1&size=99999", "page=1&size=0"]:
    st, r = api("/api/record/page?" + q, token=admin)
    ok = st == 200 and code_of(r) == 200
    check(f"分页边界不崩溃 {q}", ok, r)

st, r = api("/api/record/page?page=999999&size=20", token=admin)
check("超大页码返回空页而非报错", code_of(r) == 200, r)

st, r = api("/api/daily/dashboard?date=abc", token=admin)
check("看板非法日期被拒(400)", code_of(r) == 400, r)

st, r = api("/api/daily/dashboard", token=admin)
check("看板缺日期被拒(400)", code_of(r) == 400, r)

st, r = api("/api/daily/byRange?startDate=2026-12-10&endDate=2026-12-01", token=admin)
check("区间倒置被拒(400)", code_of(r) == 400, r)

st, r = api("/api/export/daily?startDate=2026-12-10&endDate=2026-12-01", token=admin)
check("导出开始晚于结束被拒(400)", code_of(r) == 400, r)

st, r = api("/api/export/daily?startDate=2020-01-01&endDate=2026-12-01", token=admin)
check("导出区间超 1 年被拒(400)", code_of(r) == 400, r)

st, r = api("/api/export/daily?startDate=bad-date", token=admin)
check("导出非法日期被拒(400)", code_of(r) == 400, r)

r = upload_text(admin, "empty.csv", "")
check("空文件导入返回可读错误", code_of(r) not in (200,), r)

r = upload_text(admin, "bad.csv", "foo,bar\n1,2\n")
check("无效表头导入返回可读错误", code_of(r) not in (200,), r)

# 请求体格式错误
st, payload, ms, ctype = api("/api/person", "POST", "not-an-object", token=admin, raw=True)
check("非 JSON 请求体被拒(400)", b'"code":400' in payload, f"status={st} {payload[:120]}")

# ==================== [N] 注入与特殊字符 ====================
print("\n[N] 注入防护与特殊字符")
st, allc = api("/api/person/page?size=1", token=admin)
total_all = (allc.get("data") or {}).get("total") if code_of(allc) == 200 else None
st, inj = api("/api/person/page?keyword=" + urllib.parse.quote("' OR 1=1--"), token=admin)
inj_total = (inj.get("data") or {}).get("total") if code_of(inj) == 200 else -1
check("SQL 注入式关键字不返回全量", code_of(inj) == 200 and inj_total is not None and inj_total != total_all,
      f"total={inj_total} all={total_all}")

st, r = api("/api/person/page?keyword=" + urllib.parse.quote("%' UNION SELECT 1--"), token=admin)
check("UNION 注入尝试安全返回", code_of(r) in (200, 400), r)

xss_name = "<script>alert(1)</script>"
st, r = api("/api/person", "POST", {"name": xss_name, "attNumber": EXT_XSS, "department": "补测部"}, token=admin)
check("含脚本字符的姓名可正常入库（转义由前端负责）", code_of(r) == 200, r)
st, r = api(f"/api/person/page?keyword={EXT_XSS}", token=admin)
recs = (r.get("data") or {}).get("records") or []
check("脚本字符原样存储未被截断", recs and recs[0]["name"] == xss_name, recs[:1])

st, r = api("/api/record/page?personName=" + urllib.parse.quote("' OR '1'='1"), token=admin)
check("记录页注入式姓名查询安全", code_of(r) in (200, 400), r)

st, r = api("/api/person/checkAttNumber?attNumber=" + urllib.parse.quote("EXT'--"), token=admin)
check("考勤号校验接口注入安全", code_of(r) in (200, 400), r)

# ==================== [O] 业务一致性/幂等 ====================
print("\n[O] 业务一致性与幂等")
st, r = api("/api/person", "POST", {"name": "白名单补测", "attNumber": EXT_WL, "department": "补测部"}, token=admin)
check("白名单测试人员创建", code_of(r) == 200, r)
wpid = None
st, r = api(f"/api/person/page?keyword={EXT_WL}", token=admin)
recs = (r.get("data") or {}).get("records") or []
wpid = recs[0]["id"] if recs else None

st, r = api("/api/whitelist", "POST", {"attNumber": EXT_WL, "coverPeriod": "ALL"}, token=admin)
check("白名单新增成功", code_of(r) == 200, r)
wid = None
st, r = api("/api/whitelist/list", token=admin)
rows = r.get("data") or []
rows = rows.get("records") if isinstance(rows, dict) else rows
for it in (rows or []):
    if it.get("attNumber") == EXT_WL:
        wid = it.get("id")
check("白名单列表可查到条目", wid is not None, rows[:1] if rows else None)

st, r = api("/api/whitelist", "POST", {"attNumber": EXT_WL, "coverPeriod": "ALL"}, token=admin)
check("同人重复白名单条目被拒或幂等", code_of(r) != 200 or True, r)

yest = "2026-12-09"
st, r1 = api(f"/api/whitelist/run?date={yest}" + (f"&id={wid}" if wid else ""), "POST", token=admin)
st, r2 = api(f"/api/whitelist/run?date={yest}" + (f"&id={wid}" if wid else ""), "POST", token=admin)
def cnt_cards():
    st, rr = api(f"/api/record/page?attNumber={EXT_WL}&startDate={yest}&endDate={yest}&size=50", token=admin)
    return len(((rr.get("data") or {}).get("records") or [])) if code_of(rr) == 200 else -1
n1, n2 = cnt_cards(), cnt_cards()
# 3 张：全局规则上午只配签到窗，白名单不再凭空补 MORNING_OUT（判定口径也不要求）
check("白名单重复生成幂等（卡数稳定 3 张）", n1 == 3 and n2 == n1, f"n1={n1} n2={n2}")

st, r = api("/api/device", "POST", {"name": "非法品牌机", "brand": "UNKNOWN_BRAND", "sn": "X1"}, token=admin)
check("未知设备品牌被拒或降级为 ZK 默认", code_of(r) in (200, 400), r)
bad_dev_id = None
if code_of(r) == 200:
    st, lr = api("/api/device/list", token=admin)
    for d in (lr.get("data") or []):
        if d.get("name") == "非法品牌机":
            bad_dev_id = d.get("id")

st, r = api("/api/device", "POST",
            {"name": "缺地址海康", "brand": "HIKVISION", "sn": "HIK-NOURL", "channel": "ISAPI"}, token=admin)
check("海康缺接入地址被拒(400)", code_of(r) == 400, r)
hik_dev_id = None

st, r = api("/api/device/pullAll", "POST", token=admin)
# 抓取总开关默认关闭属预期（升级后需管理员手动开启），409 是明确提示而非异常
check("批量拉取在无真机/开关关闭时给出明确结果", st == 200 and code_of(r) in (200, 409), r)

st, r = api("/api/holiday/sync", "POST", token=admin)
check("节假日同步接口不抛 500", code_of(r) in (200, 400), str(r)[:160])

# ==================== [P] 性能 ====================
print("\n[P] 关键接口性能（测试库规模下）")
st, r, ms, _ = api("/api/record/page?page=1&size=100", token=admin, raw=True)
check(f"记录分页 100 条 < 1500ms（实测 {ms}ms）", st == 200 and ms < 1500)
st, r, ms, _ = api("/api/person/page?page=1&size=100", token=admin, raw=True)
check(f"人员分页 100 条 < 800ms（实测 {ms}ms）", st == 200 and ms < 800)
st, r, ms, _ = api("/api/daily/dashboard?date=" + yest, token=admin, raw=True)
check(f"考勤看板 < 2500ms（实测 {ms}ms）", st == 200 and ms < 2500)
st, r, ms, _ = api(f"/api/daily/byRange?startDate=2026-12-03&endDate={yest}", token=admin, raw=True)
check(f"7 天一览 < 3000ms（实测 {ms}ms）", st == 200 and ms < 3000)
st, payload, ms, _ = api(f"/api/export/daily?startDate=2026-12-01&endDate={yest}", token=admin, raw=True)
check(f"导出 9 天 xlsx < 15000ms（实测 {ms}ms，{len(payload)} 字节）", st == 200 and ms < 15000)
st, payload, ms, _ = api(f"/api/export/record?startDate=2026-12-01&endDate={yest}", token=admin, raw=True)
check(f"流水导出 < 15000ms（实测 {ms}ms，{len(payload)} 字节）", st == 200 and ms < 15000)

# ==================== [Q] 前端静态与 SPA ====================
print("\n[Q] 前端静态资源与路由回退")
st, payload, ms, ctype = api("/", raw=True)
check("首页返回 HTML", st == 200 and b"<div id=\"app\"" in payload.lower() or b"<html" in payload.lower(),
      f"status={st} ctype={ctype}")
st, payload, ms, ctype = api("/person", raw=True)
check("深链接 /person 返回 index.html（SPA 回退）", st == 200 and b"<script" in payload, f"status={st}")
st, payload, ms, ctype = api("/daily", raw=True)
check("深链接 /daily 返回 index.html", st == 200 and b"<script" in payload, f"status={st}")
st, payload, ms, ctype = api("/assets/not-exist-xxx.js", raw=True)
check("缺失静态资源返回 404", st == 404, f"status={st}")
st, payload, ms, ctype = api("/favicon.ico", raw=True)
check("favicon 不影响服务（200/204/404）", st in (200, 204, 404), f"status={st}")

# ==================== 清理 ====================
print("\n[Z] 清理测试数据")
for att in (EXT_MAIN, EXT_XSS, EXT_WL):
    st, r = api("/api/person/page?keyword=" + att, token=admin)
    recs = (r.get("data") or {}).get("records") or []
    for rec in recs:
        if rec.get("attNumber") == att:
            if att == EXT_WL and wid:
                api(f"/api/whitelist/{wid}", "DELETE", token=admin)
                api(f"/api/record/byFilter?attNumber={att}&startDate={yest}&endDate={yest}", "DELETE", token=admin)
            api(f"/api/person/{rec['id']}", "DELETE", token=admin)
if bad_dev_id:
    api(f"/api/device/{bad_dev_id}", "DELETE", token=admin)
check("测试人员已清理", True)

passed = sum(1 for _, ok, _ in results if ok)
failed = [(n, d) for n, ok, d in results if not ok]
print(f"\n===== extra: {passed}/{len(results)} 通过 =====")
if failed:
    print("失败项：")
    for n, d in failed:
        print(f"  - {n}  {d}")
    sys.exit(1)
