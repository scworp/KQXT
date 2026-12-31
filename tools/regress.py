#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
考勤系统 端到端回归脚本（阶段一：功能回归）
运行前提：服务已在 BASE 启动，数据库为待测副本。
用法：python regress.py phase1 [base]
"""
import json
import os
import random
import sqlite3
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

BASE = "http://127.0.0.1:18083"
WORK = os.path.dirname(os.path.abspath(__file__))
# 被测库路径：默认取 REGRESS_DB 环境变量（回归惯例放 .temp/regress/att.db），否则退回脚本同目录
DB = os.environ.get("REGRESS_DB") or os.path.join(WORK, "att.db")
# 账号口令：默认沿用初始口令，可用 REGRESS_<角色>_PWD 环境变量覆盖（现场改密后不必改脚本）
ADMIN = (os.environ.get("REGRESS_ADMIN_USER") or "admin", os.environ.get("REGRESS_ADMIN_PWD") or "admin123")
VIEWER = (os.environ.get("REGRESS_VIEWER_USER") or "viewer", os.environ.get("REGRESS_VIEWER_PWD") or "viewer123")
MANAGER_PWD = os.environ.get("REGRESS_MANAGER_PWD") or "manager123"

results = []


def check(name, cond, detail=""):
    ok = bool(cond)
    results.append((name, ok, detail))
    print(("  PASS  " if ok else "  FAIL  ") + name + ("" if ok or not detail else "  <- " + str(detail)))
    return ok


def api(path, method="GET", body=None, token=None, raw=False, timeout=120, extra_headers=None):
    url = BASE + path
    data = None
    headers = {}
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = "Bearer " + token
    if extra_headers:
        headers.update(extra_headers)
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            payload = r.read()
            status = r.status
    except urllib.error.HTTPError as e:
        payload = e.read()
        status = e.code
    if raw:
        return status, payload
    try:
        return status, json.loads(payload.decode("utf-8"))
    except Exception:
        return status, {"_raw": payload[:200].decode("utf-8", "ignore")}


def api_text(path, text, extra_headers=None):
    """以 text/plain 上报设备协议报文（/iclock/cdata），返回 (status, 响应文本)"""
    headers = {"Content-Type": "text/plain;charset=utf-8"}
    if extra_headers:
        headers.update(extra_headers)
    req = urllib.request.Request(BASE + path, data=text.encode("utf-8"),
                                 headers=headers, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=120) as r:
            return r.status, r.read().decode("utf-8", "ignore")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "ignore")


def login(user, pwd):
    st, r = api("/api/auth/login", "POST", {"username": user, "password": pwd})
    return (r.get("data") or {}).get("token") if st == 200 and r.get("code") == 200 else None


def upload(path, token):
    """用 curl 处理 multipart，返回解析后的 JSON"""
    out = subprocess.run(
        ["curl", "-s", "--noproxy", "*", "-X", "POST", BASE + "/api/record/import",
         "-H", "Authorization: Bearer " + token, "-F", "file=@" + path],
        capture_output=True, text=True, timeout=180)
    try:
        return json.loads(out.stdout)
    except Exception:
        return {"_raw": out.stdout[:300], "_err": out.stderr[:200]}


def csv(path, text, encoding="utf-8"):
    with open(path, "wb") as f:
        f.write(text.encode(encoding))


HEADER = "部门,姓名,考勤号码,日期时间,记录状态,机器号,编号,工种代码,比对方式,卡号,是否有口罩,体温"


def q1(sql, args=()):
    c = sqlite3.connect(DB)
    try:
        row = c.execute(sql, args).fetchone()
        return row[0] if row else None
    finally:
        c.close()


def exec_sql(sql, args=()):
    c = sqlite3.connect(DB)
    try:
        c.execute(sql, args)
        c.commit()
    finally:
        c.close()


def qall(sql, args=()):
    c = sqlite3.connect(DB)
    c.row_factory = sqlite3.Row
    try:
        return [dict(r) for r in c.execute(sql, args).fetchall()]
    finally:
        c.close()


def cleanup_import_keys(att_numbers, day=None):
    """清理固定测试键，保证「首次导入」断言不受基线库历史残留影响（幂等可重复跑）"""
    if not att_numbers:
        return
    marks = ",".join("?" for _ in att_numbers)
    args = list(att_numbers)
    cond = " AND DATE(punch_time) = ?" if day else ""
    if day:
        args.append(day)
    exec_sql(f"DELETE FROM att_record WHERE att_number IN ({marks}){cond}", args)
    exec_sql(f"DELETE FROM att_daily WHERE att_number IN ({marks})" + (" AND date = ?" if day else ""), args)


# ==================== 各分组 ====================

def group_auth(admin, viewer):
    print("\n[A] 认证与权限边界")
    check("admin 登录成功", admin is not None)
    check("viewer 登录成功", viewer is not None)

    st, r = api("/api/record/page")
    check("无 Token 访问被拒(401)", st == 401, f"status={st}")

    st, r = api("/api/user/page", token=viewer)
    check("viewer 访问用户管理被拒(403)", st == 403 or (r.get("code") in (403,)), f"status={st} code={r.get('code')}")

    st, r = api("/api/user/page", token=admin)
    check("admin 可访问用户管理", st == 200 and r.get("code") == 200)

    st, r = api("/api/device", "POST", {"machineNo": "RBAC_TEST", "pullMode": "push"}, token=viewer)
    check("viewer 不能新增设备", st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")


def group_db_baseline():
    print("\n[B] 数据库迁移结果")
    lens = qall("SELECT LENGTH(punch_time) L, COUNT(*) n FROM att_record GROUP BY L")
    check("punch_time 全部为 19 位", all(r["L"] == 19 for r in lens), lens)
    n_auto = q1("SELECT COUNT(*) FROM att_record WHERE source='AUTO'")
    check("历史 AUTO 已迁移为 EXEMPT", n_auto == 0, f"仍剩 {n_auto} 条")
    idx = [r["name"] for r in qall("SELECT name FROM sqlite_master WHERE type='index' AND tbl_name='att_record'")]
    check("uq_record_person_time 存在", "uq_record_person_time" in idx, idx)
    check("重复索引 idx_record_time 已删除", "idx_record_time" not in idx, idx)
    check("冗余索引 idx_record_att 已删除（被唯一索引最左前缀覆盖）", "idx_record_att" not in idx, idx)
    # 删除后按考勤号单独查询仍走唯一索引，性能不回退
    plan = " ".join(str(r.get("detail") or "") for r in qall(
        "EXPLAIN QUERY PLAN SELECT * FROM att_record WHERE att_number='NONE'"))
    check("按考勤号查询仍命中 uq_record_person_time", "uq_record_person_time" in plan, plan)
    dev_idx = [r["name"] for r in qall("SELECT name FROM sqlite_master WHERE type='index' AND tbl_name='att_device'")]
    check("uq_device_sn 存在", "uq_device_sn" in dev_idx, dev_idx)
    cols = [r["name"] for r in qall("PRAGMA table_info(att_device)")]
    check("att_device 有 auto_registered 列", "auto_registered" in cols, cols)
    check("att_device 有 last_pull_punch 列", "last_pull_punch" in cols, cols)


def group_import(admin):
    print("\n[C] 导入链路")
    cleanup_import_keys(["RG01", "RG02", "RG03", "RG04", "RG06"])
    # C1 GBK 编码
    p = os.path.join(WORK, "r_gbk.csv")
    csv(p, HEADER + "\n测试部,回归甲,RG01,2026-10-09 08:10:00,上班签到,3,1,,面部,,0,36\n"
                   "测试部,回归甲,RG01,2026-10-09 17:40:00,下班签退,3,2,,面部,,0,36\n"
                   "测试部,回归乙,RG02,2026-10-09 08:20:00,上班签到,3,3,,指纹,,0,36\n", "gbk")
    r = upload(p, admin)
    d = r.get("data") or {}
    check("GBK CSV 导入 3/3", d.get("importedRows") == 3, r)

    # C2 幂等
    r2 = upload(p, admin)
    d2 = r2.get("data") or {}
    check("重复导入 0 新增/3 重复", d2.get("importedRows") == 0 and d2.get("duplicateRows") == 3, r2)

    # C3 导出格式回导
    p = os.path.join(WORK, "r_export.csv")
    csv(p, "姓名,考勤号码,部门,打卡时间,考勤动作,设备原始状态,机器号,比对方式,数据来源\n"
           "回归丙,RG03,测试部,2026-10-10 08:15:00,上午签到,上班签到,4,面部,设备\n")
    r = upload(p, admin)
    check("导出格式回导成功", (r.get("data") or {}).get("importedRows") == 1, r)

    # C4 姓名为空 → 考勤号兜底
    p = os.path.join(WORK, "r_noname.csv")
    csv(p, HEADER + "\n测试部,,RG04,2026-10-11 08:05:00,上班签到,3,1,,面部,,0,36\n")
    r = upload(p, admin)
    d = r.get("data") or {}
    check("姓名为空用考勤号兜底", d.get("importedRows") == 1, r)
    nm = q1("SELECT person_name FROM att_record WHERE att_number='RG04'")
    check("姓名为空时落库姓名=考勤号", nm == "RG04", nm)

    # C5 表头被改 → 拒绝
    p = os.path.join(WORK, "r_badhead.csv")
    csv(p, "A,B,C,D\n测试部,某人,X9,2026-10-12 09:00:00\n")
    r = upload(p, admin)
    check("表头不可识别时拒绝导入", r.get("code") == 400, r)

    # C6 考勤号整列为空 → 拒绝并说明
    p = os.path.join(WORK, "r_noatt.csv")
    csv(p, "部门,姓名,考勤号码,日期时间\n测试部,无号码, ,2026-10-12 08:30:00\n")
    r = upload(p, admin)
    check("考勤号全空时拒绝并提示", r.get("code") == 400 and "考勤号码" in (r.get("msg") or ""), r)

    # C7 早到（工作日 06:30）
    p = os.path.join(WORK, "r_early.csv")
    csv(p, HEADER + "\n测试部,回归早到,RG05,2026-10-13 06:30:00,上班签到,3,1,,面部,,0,36\n")
    r = upload(p, admin)
    pt = q1("SELECT punch_type FROM att_record WHERE att_number='RG05'")
    check("早到 06:30 判为 MORNING_IN", pt == "MORNING_IN", pt)

    # C8 休息日提示
    p = os.path.join(WORK, "r_weekend.csv")
    csv(p, HEADER + "\n测试部,回归周末,RG06,2026-10-17 08:30:00,上班签到,3,1,,面部,,0,36\n")
    r = upload(p, admin)
    qi = (r.get("data") or {}).get("qualityIssues") or []
    check("休息日导入给出说明", any("休息日" in x for x in qi), qi)

    # C9 引号转义
    p = os.path.join(WORK, "r_quote.csv")
    csv(p, '姓名,考勤号码,部门,日期时间\n"赵,六",RG07,测试部,2026-10-14 08:10:00\n')
    r = upload(p, admin)
    nm = q1("SELECT person_name FROM att_record WHERE att_number='RG07'")
    check("引号内逗号姓名正确解析", nm == "赵,六", nm)


def group_query(admin, viewer):
    print("\n[D] 记录查询")
    st, r = api("/api/record/page?startDate=2026-10-09&endDate=2026-10-14&page=1&size=5", token=admin)
    d = r.get("data") or {}
    check("记录分页返回结构完整", st == 200 and isinstance(d.get("records"), list) and d.get("total", -1) >= 0, r)

    ids = []
    for pno in (1, 2, 3):
        st, rr = api(f"/api/record/page?startDate=2026-10-09&endDate=2026-10-14&page={pno}&size=3", token=admin)
        ids += [x["id"] for x in (rr.get("data") or {}).get("records", [])]
    check("多页翻页无重复", len(ids) == len(set(ids)), ids)

    st, r = api("/api/record/page?startDate=2026-10-09&endDate=2026-10-14&punchType=MORNING_IN&size=50", token=admin)
    d = r.get("data") or {}
    recs = d.get("records") or []
    check("动作筛选结果类型正确", all(x.get("punchType") == "MORNING_IN" for x in recs), len(recs))
    check("动作筛选 total 与内容一致", d.get("total") == len(recs) or d.get("total", 0) >= len(recs), d.get("total"))

    st, r = api("/api/record/page?startDate=2026-10-09&endDate=2026-10-09&size=10", token=viewer)
    recs = (r.get("data") or {}).get("records") or []
    check("viewer 不可见 rawStatus", all(x.get("rawStatus") is None for x in recs), recs[:1])
    check("viewer 可见 source", all("source" in x for x in recs) and recs, recs[:1])

    st, r = api("/api/record/byDate?date=2026-10-09", token=admin)
    check("按日期查询返回列表", st == 200 and isinstance(r.get("data"), list), r.get("code"))


def group_daily(admin):
    print("\n[E] 日汇总与仪表盘")
    st, r = api("/api/daily/dashboard?date=2026-10-09", token=admin)
    d = r.get("data") or {}
    for k in ("total", "attended", "absent", "attendanceRate", "fullAttendanceRate", "late", "early", "missing"):
        check(f"仪表盘包含字段 {k}", k in d, list(d.keys()))
    total, att = d.get("total"), d.get("attended")
    rate = d.get("attendanceRate", "")
    if isinstance(total, int) and total > 0 and isinstance(att, int):
        expect = f"{att / total * 100:.1f}%"
        check("出勤率 = 出勤人数/应出勤", rate == expect, f"got {rate} expect {expect}")

    st, r = api("/api/daily/page?date=2026-10-09&status=LATE&handled=", token=admin)
    check("状态筛选(大写 LATE)可用", st == 200 and r.get("code") == 200)
    n_upper = (r.get("data") or {}).get("total")
    st, r = api("/api/daily/page?date=2026-10-09&status=late&handled=", token=admin)
    n_lower = (r.get("data") or {}).get("total")
    check("状态筛选大小写兼容", n_upper == n_lower, f"LATE={n_upper} late={n_lower}")

    st, r = api("/api/daily/byRange?startDate=2026-09-01&endDate=2026-10-31", token=admin)
    check("跨 61 天区间被拒(≤31天)", r.get("code") == 400, r.get("msg"))
    st, r = api("/api/daily/byRange?startDate=2026-10-01&endDate=2026-10-20", token=admin)
    check("20 天区间查询成功", st == 200 and r.get("code") == 200)

    st, r = api("/api/daily/byDate?date=2026-10-09", token=admin)
    rows = r.get("data") or []
    bynum = {x["attNumber"]: x for x in rows}
    check("日汇总含刚导入的 RG01", "RG01" in bynum, list(bynum)[:5])
    if "RG01" in bynum:
        pts = {(p["periodNo"], p["kind"]): p["status"] for p in bynum["RG01"]["points"]}
        check("RG01 上午签到为 NORMAL", pts.get((1, "IN")) == "NORMAL", pts)
        check("RG01 下班签退为 NORMAL", pts.get((2, "OUT")) == "NORMAL", pts)


def group_self_service(admin):
    print("\n[F] 员工自助与数据隔离")
    # 建一个 EMPLOYEE 账号绑定 RG01
    uname = "rg_emp"
    api("/api/user", "POST", {"username": uname, "password": "Rg@2026pass", "role": "EMPLOYEE",
                              "displayName": "回归员工", "attNumber": "RG01"}, token=admin)
    tok = login(uname, "Rg@2026pass")
    check("EMPLOYEE 账号可登录", tok is not None)

    st, r = api("/api/my/daily?startDate=2026-10-01&endDate=2026-10-20", token=tok)
    rows = r.get("data") or []
    nums = {x["attNumber"] for x in rows}
    check("自助查询返回本人数据", len(rows) > 0, len(rows))
    check("自助查询不含他人数据", nums <= {"RG01"}, nums)

    st, r = api("/api/my/records?startDate=2026-10-01&endDate=2026-10-20", token=tok)
    recs = r.get("data") or []
    check("自助流水不含 rawStatus", all(x.get("rawStatus") is None for x in recs), recs[:1])
    check("自助流水可见 source", all("source" in x for x in recs) if recs else False, recs[:1])

    # 离职（停用）后仍可查本人历史
    c = sqlite3.connect(DB)
    c.execute("UPDATE att_person SET status=0 WHERE att_number='RG01'")
    c.commit()
    c.close()
    st, r = api("/api/my/daily?startDate=2026-10-01&endDate=2026-10-20", token=tok)
    check("员工停用后仍可查本人历史", len(r.get("data") or []) > 0, len(r.get("data") or []))
    c = sqlite3.connect(DB)
    c.execute("UPDATE att_person SET status=1 WHERE att_number='RG01'")
    c.commit()
    c.close()


def upload_fix(path, token):
    """上传外出/请假表到 /api/fix/parse"""
    out = subprocess.run(
        ["curl", "-s", "--noproxy", "*", "-X", "POST", BASE + "/api/fix/parse",
         "-H", "Authorization: Bearer " + token, "-F", "file=@" + path],
        capture_output=True, text=True, timeout=120)
    try:
        return json.loads(out.stdout)
    except Exception:
        return {"_raw": out.stdout[:300], "_err": out.stderr[:200]}


def xlsx_text(body):
    """从 xlsx 二进制中提取所有可见字符串（表头 + 数据），用于断言列存在"""
    import io
    import re
    import zipfile
    texts = []
    try:
        z = zipfile.ZipFile(io.BytesIO(body))
        for n in z.namelist():
            if n.startswith("xl/sharedStrings") or n.startswith("xl/worksheets/"):
                texts += re.findall(r"<t[^>]*>([^<]*)</t>", z.read(n).decode("utf-8", "ignore"))
    except Exception:
        pass
    return texts


def group_fix(admin, viewer):
    print("\n[F2] 考勤修正（外出/请假）与导出口径")
    date = "2026-10-09"
    body = {"attNumber": "RG01", "date": date, "periodNo": 2, "kind": "OUT",
            "fixType": "开会", "remark": "部门会议"}

    st, r = api("/api/fix", "POST", body, token=viewer)
    check("非管理员不可修正", r.get("code") == 403, r.get("msg"))

    st, r = api("/api/fix", "POST", {"attNumber": "RG01", "date": date,
                                     "periodNo": 2, "kind": "OUT"}, token=admin)
    check("修正缺少原因被拒", r.get("code") == 400, r.get("msg"))

    bad = dict(body, fixType="乱填")
    st, r = api("/api/fix", "POST", bad, token=admin)
    check("非法修正类型被拒", r.get("code") == 400, r.get("msg"))

    st, r = api("/api/fix", "POST", body, token=admin)
    check("带类型与原因修正成功", r.get("code") == 200, r.get("msg"))

    st, r = api("/api/daily/byDate?date=" + date, token=admin)
    row = next((x for x in (r.get("data") or []) if x.get("attNumber") == "RG01"), None)
    pt = next((p for p in (row or {}).get("points", [])
               if p.get("periodNo") == 2 and p.get("kind") == "OUT"), None)
    check("修正后统计点标记 fixed", bool(pt) and pt.get("fixed") is True, pt)
    check("修正后状态点为 NORMAL", bool(pt) and pt.get("status") == "NORMAL", pt)
    check("修正后携带 fixType", bool(pt) and pt.get("fixType") == "开会", pt)
    check("修正后携带 fixRemark", bool(pt) and pt.get("fixRemark") == "部门会议", pt)

    st, r = api("/api/fix", "POST", body, token=admin)
    check("重复修正幂等返回", r.get("code") == 200
          and "已修正" in str(r.get("data") or r.get("msg") or ""), r)

    st, r = api("/api/fix?attNumber=RG01&date=%s&periodNo=2&kind=OUT" % date, "DELETE", token=admin)
    check("撤销修正成功", r.get("code") == 200, r.get("msg"))
    st, r = api("/api/daily/byDate?date=" + date, token=admin)
    row = next((x for x in (r.get("data") or []) if x.get("attNumber") == "RG01"), None)
    pt = next((p for p in (row or {}).get("points", [])
               if p.get("periodNo") == 2 and p.get("kind") == "OUT"), None)
    check("撤销后不再标记 fixed", bool(pt) and not pt.get("fixed"), pt)

    # 外出/请假表解析：1 行可匹配、1 行人员不存在、1 行日期非法
    lp = os.path.join(WORK, "leave-sample.csv")
    csv(lp, "姓名,考勤号码,日期,结束日期,时段,类型,事由\n"
            "回归员工,RG01,2026-10-09,,全天,开会,部门会议\n"
            "不存在的人,NO_SUCH,2026-10-09,,,外出,测试\n"
            "回归员工,RG01,不是日期,,,外出,测试\n")
    r = upload_fix(lp, admin)
    d = r.get("data") or {}
    check("外出/请假表解析成功", r.get("code") == 200, r.get("msg"))
    check("解析匹配 1 行、未匹配 2 行", d.get("matched") == 1 and d.get("unmatched") == 2, d.get("message"))
    ok_row = next((x for x in (d.get("rows") or []) if x.get("statusOk")), {})
    check("解析结果带考勤号与日期", ok_row.get("attNumber") == "RG01" and ok_row.get("date") == date, ok_row)

    # 批量修正语义：正常点跳过、异常行逐条报错
    st, r = api("/api/fix/batch", "POST", [
        {"attNumber": "RG01", "date": date, "periodNo": 1, "kind": "IN", "fixType": "外出", "remark": "外出开会"},
        {"attNumber": "RG01", "date": date, "periodNo": 2, "kind": "OUT", "fixType": "外出", "remark": "外出开会"},
        {"attNumber": "NO_SUCH", "date": date, "periodNo": 1, "kind": "IN", "fixType": "外出", "remark": "x"},
        {"attNumber": "RG01", "date": date, "periodNo": 1, "kind": "*", "fixType": "外出", "remark": "x"},
        {"attNumber": "RG01", "date": date, "periodNo": 1, "kind": "IN", "fixType": "外出"},
    ], token=admin)
    d = r.get("data") or {}
    check("批量修正只改异常点（正常点跳过）",
          d.get("created") == 0 and d.get("skippedNormal", 0) >= 2, d)
    check("批量修正逐行报错（人员不存在/方向不明确/缺原因）",
          len(d.get("errors") or []) == 3, d.get("errors"))

    st, r = api("/api/fix/batch", "POST", [
        {"attNumber": "RG01", "date": date, "periodNo": 1, "kind": "IN", "fixType": "外出", "remark": "x"},
    ], token=viewer)
    check("非管理员不可批量修正", r.get("code") == 403, r.get("msg"))

    # 导出双口径
    st, body_x = api("/api/export/record?mode=FLOW&startDate=2026-10-09&endDate=2026-10-14",
                     token=admin, raw=True)
    txt = xlsx_text(body_x)
    check("流水口径导出含考勤状态列", any("考勤状态" in t for t in txt), txt[:8])
    check("流水口径导出含考勤动作列", any("考勤动作" in t for t in txt), txt[:8])

    st, body_x = api("/api/export/record?mode=DAY&startDate=2026-10-09&endDate=2026-10-09",
                     token=admin, raw=True)
    txt = xlsx_text(body_x)
    check("按天汇总口径含缺卡次数", any("缺卡次数" in t for t in txt), txt[:10])
    check("按天汇总口径含处置状态", any("处置状态" in t for t in txt), txt[:10])
    check("按天汇总口径含姓名日期", any(t == "姓名" for t in txt) and any(t == "日期" for t in txt), txt[:6])

    st, r = api("/api/export/record?mode=DAY", token=admin)
    check("按天汇总缺日期被拒", r.get("code") == 400, r.get("msg"))
    st, r = api("/api/export/record?mode=BAD&startDate=2026-10-09&endDate=2026-10-09", token=admin)
    check("非法导出口径被拒", r.get("code") == 400, r.get("msg"))


def group_fix_smart(admin, viewer):
    print("\n[F2S] 请假/外出精确核销（时间点 × 上下班时间）")
    # 独立测试人，避免污染其它分组
    exec_sql("DELETE FROM att_record WHERE att_number='RGSM1'")
    exec_sql("DELETE FROM att_status_fix WHERE att_number='RGSM1'")
    exec_sql("DELETE FROM att_daily WHERE att_number='RGSM1'")
    exec_sql("DELETE FROM att_person WHERE att_number='RGSM1'")
    exec_sql("INSERT INTO att_person(name,att_number,department,status,deleted,create_time,update_time) "
             "VALUES('回归精确核销','RGSM1','测试科',1,0,'2026-10-01 00:00:00','2026-10-01 00:00:00')")

    def fixes(day):
        return sorted(r["period"] for r in qall(
            "SELECT period FROM att_status_fix WHERE att_number='RGSM1' AND date=?", (day,)))

    # 模板解析：识别开始时间/结束时间列
    lp = os.path.join(WORK, "leave-smart.csv")
    csv(lp, "姓名,考勤号码,日期,开始时间,结束时间,时段,类型,事由\n"
            "回归精确核销,RGSM1,2026-10-20,08:00,11:00,上午,外出,办事\n")
    d = (upload_fix(lp, admin).get("data") or {})
    row0 = next((x for x in (d.get("rows") or []) if x.get("statusOk")), {})
    check("解析保留开始/结束时间", row0.get("startTime") == "08:00" and row0.get("endTime") == "11:00", row0)

    # 非法 mode 被拒
    st, r = api("/api/fix/batch?mode=BAD", "POST", [], token=admin)
    check("非法核销模式被拒", r.get("code") == 400, r.get("msg"))

    # 场景1：08:00-11:00 外出覆盖 09:00 上午签到，返回早于 13:30/17:00 → 只核销 1_IN
    st, r = api("/api/fix/batch?mode=SMART", "POST", [{
        "attNumber": "RGSM1", "date": "2026-10-20", "startTime": "08:00", "endTime": "11:00",
        "slot": "上午", "fixType": "外出", "remark": "上午外出"
    }], token=admin)
    d = r.get("data") or {}
    check("上午外出只核销 1_IN", d.get("created") == 1 and fixes("2026-10-20") == ["1_IN"], d)
    check("下午应正常打卡的点未核销", d.get("skippedShouldPunch") == 2, d)
    check("核销原因带起止时间", "08:00-11:00" in str(q1(
        "SELECT remark FROM att_status_fix WHERE att_number='RGSM1' AND date='2026-10-20'")), None)

    # 场景2：12:00-16:00 覆盖 13:30 下午签到，返回早于 17:00 → 只核销 2_IN，2_OUT 应正常签退
    st, r = api("/api/fix/batch?mode=SMART", "POST", [{
        "attNumber": "RGSM1", "date": "2026-10-21", "startTime": "12:00", "endTime": "16:00",
        "slot": "下午", "fixType": "外出", "remark": "下午外出"
    }], token=admin)
    d = r.get("data") or {}
    check("返回早于17:00不核销签退", d.get("created") == 1 and fixes("2026-10-21") == ["2_IN"], d)
    check("签退需正常打卡计数", d.get("skippedShouldPunch") == 1, d)

    # 场景3：区间覆盖全天但 2_IN/2_OUT 已有正常打卡 → 只核销缺卡的 1_IN
    exec_sql("INSERT INTO att_record(person_name,att_number,department,punch_time,punch_type,raw_status,source) "
             "VALUES('回归精确核销','RGSM1','测试科','2026-10-22 13:10:00','AFTERNOON_IN','正常','MANUAL')")
    exec_sql("INSERT INTO att_record(person_name,att_number,department,punch_time,punch_type,raw_status,source) "
             "VALUES('回归精确核销','RGSM1','测试科','2026-10-22 17:20:00','AFTERNOON_OUT','正常','MANUAL')")
    st, r = api("/api/fix/batch?mode=SMART", "POST", [{
        "attNumber": "RGSM1", "date": "2026-10-22", "startTime": "08:00", "endTime": "18:00",
        "slot": "全天", "fixType": "请假", "remark": "全天请假"
    }], token=admin)
    d = r.get("data") or {}
    check("正常打卡点不被核销", d.get("created") == 1 and fixes("2026-10-22") == ["1_IN"], d)
    st, r = api("/api/daily/byDate?date=2026-10-22", token=admin)
    row = next((x for x in (r.get("data") or []) if x.get("attNumber") == "RGSM1"), {})
    fixed = sorted((p.get("periodNo"), p.get("kind")) for p in (row.get("points") or []) if p.get("fixed"))
    check("状态点仅上午签到标记已修正", fixed == [(1, "IN")], fixed)

    # 场景4：14:00 才外出，13:30 签到义务未被覆盖 → 不核销 2_IN，仅核销覆盖 17:00 的 2_OUT
    st, r = api("/api/fix/batch?mode=SMART", "POST", [{
        "attNumber": "RGSM1", "date": "2026-10-23", "startTime": "14:00", "endTime": "18:00",
        "slot": "下午", "fixType": "外出", "remark": "下午晚些外出"
    }], token=admin)
    d = r.get("data") or {}
    check("外出开始晚于签到截止不核销签到", d.get("created") == 1 and fixes("2026-10-23") == ["2_OUT"], d)

    # 场景5：上午半天请假（08:30-11:30），1_IN 迟到也整段免责，下午两点仍应正常打卡
    st, r = api("/api/fix/batch?mode=SMART", "POST", [{
        "attNumber": "RGSM1", "date": "2026-10-19", "startTime": "08:30", "endTime": "11:30",
        "slot": "上午", "fixType": "请假", "remark": "病假半天"
    }], token=admin)
    d = r.get("data") or {}
    check("上午半天请假不追究迟到", d.get("created") == 1 and fixes("2026-10-19") == ["1_IN"], d)
    check("上午请假时段外应正常打卡", d.get("skippedShouldPunch") == 2, d)
    check("请假核销备注标明上午请假", "[上午请假]" in str(q1(
        "SELECT remark FROM att_status_fix WHERE att_number='RGSM1' AND date='2026-10-19'")), None)

    # 场景6：下午半天请假 13:30-16:00，返回早于 17:00 仍核销 2_IN/2_OUT（与外出口径区分）
    st, r = api("/api/fix/batch?mode=SMART", "POST", [{
        "attNumber": "RGSM1", "date": "2026-10-26", "startTime": "13:30", "endTime": "16:00",
        "slot": "下午", "fixType": "请假", "remark": "事假半天"
    }], token=admin)
    d = r.get("data") or {}
    check("下午半天请假整段免责含签退", d.get("created") == 2
          and fixes("2026-10-26") == ["2_IN", "2_OUT"], d)
    check("下午请假上午仍应正常签到", d.get("skippedShouldPunch") == 1, d)

    # 场景7：请假未填时段列时按起止时刻推断全天，整段免责
    csv(lp, "姓名,考勤号码,日期,开始时间,结束时间,时段,类型,事由\n"
            "回归精确核销,RGSM1,2026-10-27,08:30,17:30,,请假,全天年假\n")
    d = (upload_fix(lp, admin).get("data") or {})
    row7 = next((x for x in (d.get("rows") or []) if x.get("statusOk")), {})
    check("请假未填时段按时间推断全天", row7.get("slot") == "全天", row7)
    st, r = api("/api/fix/batch?mode=SMART", "POST", [{
        "attNumber": "RGSM1", "date": "2026-10-27", "startTime": "08:30", "endTime": "17:30",
        "slot": "", "fixType": "请假", "remark": "全天年假"
    }], token=admin)
    d = r.get("data") or {}
    check("全天请假核销三点且不追究迟到", d.get("created") == 3
          and fixes("2026-10-27") == ["1_IN", "2_IN", "2_OUT"], d)

    # 非管理员不可用 SMART
    st, r = api("/api/fix/batch?mode=SMART", "POST", [{
        "attNumber": "RGSM1", "date": "2026-10-20", "startTime": "08:00", "endTime": "11:00",
        "fixType": "外出", "remark": "x"
    }], token=viewer)
    check("非管理员不可精确核销", r.get("code") == 403, r.get("msg"))

    # 清理，避免污染后续分组
    exec_sql("DELETE FROM att_record WHERE att_number='RGSM1'")
    exec_sql("DELETE FROM att_status_fix WHERE att_number='RGSM1'")
    exec_sql("DELETE FROM att_daily WHERE att_number='RGSM1'")
    exec_sql("DELETE FROM att_person WHERE att_number='RGSM1'")


def group_fix_outing_stats(admin, viewer):
    print("\n[F2O] 外出频率统计（半天/时段去重 · 部门汇总 · 权限分层）")
    # 独立测试人，避免污染其它分组
    exec_sql("DELETE FROM att_status_fix WHERE att_number='RGOS1'")
    exec_sql("DELETE FROM att_person WHERE att_number='RGOS1'")
    exec_sql("INSERT INTO att_person(name,att_number,department,status,deleted,create_time,update_time) "
             "VALUES('回归外出统计','RGOS1','测试科',1,0,'2026-10-01 00:00:00','2026-10-01 00:00:00')")
    for day, pn, kind in [("2026-10-20", 1, "IN"), ("2026-10-20", 2, "IN"), ("2026-10-20", 2, "OUT")]:
        exec_sql("INSERT INTO att_status_fix(att_number,date,period,period_no,kind,fix_type,fix_user,remark,origin) "
                 "VALUES('RGOS1',?,?,?,'" + kind + "','外出','manager','外出办事','BATCH_IMPORT')",
                 (day, str(pn) + "_" + kind, pn))
    exec_sql("INSERT INTO att_status_fix(att_number,date,period,period_no,kind,fix_type,fix_user,remark,origin) "
             "VALUES('RGOS1','2026-10-21','1_IN',1,'IN','请假','manager','[上午请假] 年假','BATCH_IMPORT')")

    base = "/api/fix/outingStats?startDate=2026-10-20&endDate=2026-10-21&types=%E5%A4%96%E5%87%BA,%E5%87%BA%E5%B7%AE,%E5%BC%80%E4%BC%9A"
    st, r = api(base, token=admin)
    d = r.get("data") or {}
    ov = d.get("overview") or {}
    check("外出统计按半天/时段去重（上午+下午=2时段、1人天）",
          st == 200 and ov.get("outingSlots") == 2 and ov.get("outingPersonDays") == 1, ov)
    check("请假默认不混入外出频率", ov.get("outingSlots") == 2, ov)
    ps = [x for x in (d.get("persons") or []) if x.get("attNumber") == "RGOS1"]
    check("超管可见个人排行", len(ps) == 1 and ps[0].get("outingSlots") == 2, ps)
    ds = [x for x in (d.get("departments") or []) if x.get("department") == "测试科"]
    check("部门汇总含外出时段数与在职分母", len(ds) == 1 and ds[0].get("outingSlots") == 2
          and ds[0].get("personCount") >= 1, ds)

    st, r = api(base + ",%E8%AF%B7%E5%81%87", token=admin)
    ov = ((r.get("data") or {}).get("overview") or {})
    check("勾选请假后纳入统计", ov.get("outingSlots") == 3, ov)

    st, r = api(base, token=viewer)
    d = r.get("data") or {}
    check("查看员可看部门汇总但无个人排行",
          st == 200 and (d.get("overview") or {}).get("outingSlots") == 2
          and not d.get("persons") and (d.get("permission") or {}).get("canSeePersons") is False, d)

    st, payload = api(base.replace("/api/fix/outingStats?", "/api/fix/outingStats/export?") + "&threshold=2",
                      token=admin, raw=True)
    check("外出统计导出为 xlsx", st == 200 and payload[:2] == b"PK", payload[:20])

    st, r = api("/api/fix/outingStats?startDate=2020-01-01&endDate=2026-10-21", token=admin)
    check("外出统计区间超 366 天被拒", r.get("code") == 400, r.get("msg"))

    # 继承修正痕隐藏口径：超管经办的外出对非超管不可见
    exec_sql("INSERT INTO att_status_fix(att_number,date,period,period_no,kind,fix_type,fix_user,remark,origin) "
             "VALUES('RGOS1','2026-10-22','1_IN',1,'IN','外出','admin','超管经办','BATCH_IMPORT')")
    base22 = base.replace("endDate=2026-10-21", "endDate=2026-10-22")
    st, r = api(base22, token=admin)
    check("超管可见超管经办外出", ((r.get("data") or {}).get("overview") or {}).get("outingSlots") == 3, r.get("data"))
    st, r = api(base22, token=viewer)
    check("非超管不可见超管经办外出（继承隐藏口径）",
          ((r.get("data") or {}).get("overview") or {}).get("outingSlots") == 2, r.get("data"))

    # 缺陷1回归：核销明细与看板汇总对超管经办 ADMIN_EDIT 同口径隐藏
    exec_sql("INSERT INTO att_status_fix(att_number,date,period,period_no,kind,fix_type,fix_user,remark,origin) "
             "VALUES('RGOS1','2026-10-22','1_OUT',1,'OUT','外出','admin','超管直接编辑','ADMIN_EDIT')")
    st, r = api("/api/fix/list?startDate=2026-10-22&endDate=2026-10-22", token=viewer)
    list_rows = [x for x in (r.get("data") or []) if x.get("attNumber") == "RGOS1"]
    check("核销明细对非超管隐藏超管经办 ADMIN_EDIT（与看板汇总同口径）",
          st == 200 and not list_rows, list_rows)
    st, r = api("/api/fix/list?startDate=2026-10-22&endDate=2026-10-22", token=admin)
    list_rows_admin = [x for x in (r.get("data") or []) if x.get("attNumber") == "RGOS1"
                       and x.get("origin") == "ADMIN_EDIT"]
    check("超管本人核销明细可见超管经办 ADMIN_EDIT",
          st == 200 and len(list_rows_admin) == 1, list_rows_admin)

    # 部门筛选：总览在职基数与外出率分母同步收窄
    st_all, r_all = api(base, token=admin)
    all_active = ((r_all.get("data") or {}).get("overview") or {}).get("activeHeadcount") or 0
    st_d, r_d = api(base + "&department=" + urllib.parse.quote("测试科"), token=admin)
    d_ov = (r_d.get("data") or {}).get("overview") or {}
    check("部门筛选时总览在职基数同步收窄",
          st_d == 200 and 1 <= (d_ov.get("activeHeadcount") or 0) < all_active,
          {"all": all_active, "dept": d_ov.get("activeHeadcount")})

    # 导出非法日期：返回可读 400 JSON 而不是损坏的 xlsx 字节流
    st, payload = api("/api/fix/outingStats/export?startDate=bad-date", token=admin, raw=True)
    check("外出统计导出非法日期返回 400 提示而非坏文件",
          b'"code":400' in payload and payload[:2] != b"PK", payload[:80])

    # 离职人员：记录计入时段数，但不进外出率分子、个人外出率为空
    exec_sql("UPDATE att_person SET status=0 WHERE att_number='RGOS1'")
    st, r = api(base, token=admin)
    d2 = r.get("data") or {}
    ds2 = [x for x in (d2.get("departments") or []) if x.get("department") == "测试科"]
    ps2 = [x for x in (d2.get("persons") or []) if x.get("attNumber") == "RGOS1"]
    check("离职人员记录计入时段数但不进外出率分子",
          bool(ds2) and ds2[0].get("outingSlots") == 2 and ds2[0].get("rate") == 0
          and bool(ps2) and ps2[0].get("rate") is None,
          {"dept": ds2[:1], "person": ps2[:1]})

    # 缺陷2回归：分子与分母使用同一套工作日集合，周末修正不计入分子
    weekend = next((d for d in ("2026-10-24", "2026-10-31")
                    if not any(h.get("type") == "WORK"
                               for h in qall("SELECT type FROM att_holiday WHERE date=?", (d,)))), None)
    if weekend:
        exec_sql("INSERT INTO att_status_fix(att_number,date,period,period_no,kind,fix_type,fix_user,remark,origin) "
                 "VALUES('RGOS1',?,'1_IN',1,'IN','外出','manager','周末办事','BATCH_IMPORT')", (weekend,))
        st, r = api("/api/fix/outingStats?startDate=2026-10-20&endDate=2026-10-31", token=admin)
        ps3 = [x for x in ((r.get("data") or {}).get("persons") or []) if x.get("attNumber") == "RGOS1"]
        check("周末修正不计入外出频率分子（与分母同工作日口径）",
              st == 200 and len(ps3) == 1 and ps3[0].get("outingSlots") == 3, ps3)

    # 清理
    exec_sql("DELETE FROM att_status_fix WHERE att_number='RGOS1'")
    exec_sql("DELETE FROM att_person WHERE att_number='RGOS1'")


def group_device(admin, viewer):
    print("\n[G] 设备管理与安全")
    st, r = api("/api/device/list", token=viewer)
    devs = r.get("data") or []
    check("设备列表不返回 commKey 明文", all(x.get("commKey") in (None, "") for x in devs), devs[:1])
    check("设备列表返回 commKeySet 标记", all("commKeySet" in x for x in devs) if devs else True)

    st, r = api("/api/device", "POST", {"machineNo": "RG_SSRF", "pullMode": "4370",
                                        "deviceIp": "evil.example.com"}, token=admin)
    check("设备 IP 用域名被拒", r.get("code") == 400, r.get("msg"))

    st, r = api("/api/device", "POST", {"machineNo": "RG_SSRF", "pullMode": "4370",
                                        "deviceIp": "169.254.169.254"}, token=admin)
    check("设备 IP 用链路本地被拒", r.get("code") == 400, r.get("msg"))

    st, r = api("/api/device", "POST", {"machineNo": "1", "pullMode": "push"}, token=admin)
    check("重复机器号返回 409", r.get("code") == 409, r.get("msg"))

    st, r = api("/api/device/healthCheck?ip=169.254.169.254", token=admin)
    hd = r.get("data") or {}
    check("健康探测拒绝链路本地地址", hd.get("ok") is False and hd.get("error"), hd)


def group_pull_switch(admin):
    """[G2] 抓取总开关 + 同步时机（中控设备被别家抓过就读不到历史流水，因此默认关闭）"""
    print("\n[G2] 抓取开关与同步时机")
    st, r = api("/api/device/pullConfig", token=admin)
    cfg = r.get("data") or {}
    check("抓取策略可读取", st == 200 and r.get("code") == 200 and "enabled" in cfg, r)
    check("策略含同步方式与时刻", "mode" in cfg and "times" in cfg, cfg)
    check("策略含自动同步开关（默认开）", cfg.get("autoEnabled") is True, cfg.get("autoEnabled"))

    # 关闭态必须拦住手动拉取（关闭语义=完全不碰设备）
    api("/api/device/pullConfig", "PUT", {"enabled": False, "mode": "INTERVAL", "times": [],
                                         "windowStart": "", "windowEnd": "", "intervalMin": 15}, token=admin)
    st, r = api("/api/device/pullAll", "POST", {}, token=admin)
    check("总开关关闭时手动拉取被拒", r.get("code") == 409, r.get("msg"))

    # 自动同步开关：总开关开时可独立暂停定时任务，但手动拉取仍可用
    api("/api/device/pullConfig", "PUT", {"enabled": True, "autoEnabled": False, "mode": "INTERVAL",
                                         "times": [], "windowStart": "", "windowEnd": "", "intervalMin": 15}, token=admin)
    st, r = api("/api/device/pullConfig", token=admin)
    check("自动同步关闭状态可读取", (r.get("data") or {}).get("autoEnabled") is False, r.get("data"))
    st, r = api("/api/device/pullAll", "POST", {}, token=admin)
    check("自动同步关闭时手动拉取仍可用", r.get("code") != 409, r.get("msg"))

    st, r = api("/api/device/pullConfig", "PUT",
                {"enabled": True, "mode": "FIXED", "times": [], "windowStart": "", "windowEnd": ""}, token=admin)
    check("FIXED 模式无时刻被拒", r.get("code") == 400, r.get("msg"))

    st, r = api("/api/device/pullConfig", "PUT",
                {"enabled": True, "mode": "INTERVAL", "times": [], "windowStart": "07:00",
                 "windowEnd": "", "intervalMin": 15}, token=admin)
    check("时间窗只填一半被拒", r.get("code") == 400, r.get("msg"))

    st, r = api("/api/device/pullConfig", "PUT",
                {"enabled": True, "mode": "CRON", "times": [], "windowStart": "", "windowEnd": ""}, token=admin)
    check("非法同步方式被拒", r.get("code") == 400, r.get("msg"))

    st, r = api("/api/device/pullConfig", "PUT",
                {"enabled": True, "mode": "FIXED", "times": ["08:30", "8:30", "25:00", "abc"],
                 "windowStart": "", "windowEnd": ""}, token=admin)
    check("保存固定时刻成功", r.get("code") == 200, r.get("msg"))
    st, r = api("/api/device/pullConfig", token=admin)
    cfg = r.get("data") or {}
    check("非法时刻被丢弃并去重", cfg.get("times") == ["08:30"], cfg.get("times"))
    check("固定时刻模式返回下次同步时间", bool(cfg.get("nextRun")), cfg.get("nextRun"))

    # 恢复默认关闭，避免影响其它用例/真实设备（自动同步开关恢复为开）
    api("/api/device/pullConfig", "PUT", {"enabled": False, "autoEnabled": True, "mode": "INTERVAL", "times": [],
                                          "windowStart": "", "windowEnd": "", "intervalMin": 15}, token=admin)
    st, r = api("/api/device/pullConfig", token=admin)
    check("恢复关闭状态", (r.get("data") or {}).get("enabled") is False, r.get("data"))
    check("自动同步开关恢复默认开", (r.get("data") or {}).get("autoEnabled") is True, r.get("data"))


def group_export(admin, viewer):
    print("\n[H] 导出")
    st, body = api("/api/export/record?startDate=2026-10-09&endDate=2026-10-14", token=admin, raw=True)
    check("导出打卡记录返回 xlsx", st == 200 and body[:2] == b"PK", f"status={st} head={body[:8]}")

    st, body = api("/api/export/daily?startDate=2026-10-09&endDate=2026-10-09", token=admin, raw=True)
    check("导出日汇总返回 xlsx", st == 200 and body[:2] == b"PK", f"status={st}")

    st, body = api("/api/export/exception?startDate=2026-10-09&endDate=2026-10-09", token=admin, raw=True)
    check("导出异常返回 xlsx", st == 200 and body[:2] == b"PK", f"status={st}")

    st, body = api("/api/export/record?startDate=2026-10-09&endDate=2026-10-14", token=viewer, raw=True)
    check("viewer 可导出", st == 200 and body[:2] == b"PK", f"status={st}")


def group_audit(admin):
    print("\n[I] 审计留痕")
    rows = qall("SELECT action, COUNT(*) n FROM att_op_log GROUP BY action")
    actions = {r["action"]: r["n"] for r in rows}
    check("存在 RECORD_IMPORT 审计", actions.get("RECORD_IMPORT", 0) > 0, actions)
    check("存在 USER_CREATE 审计", actions.get("USER_CREATE", 0) > 0, actions)
    detail = q1("SELECT detail FROM att_op_log WHERE action='RECORD_IMPORT' ORDER BY id DESC LIMIT 1")
    check("导入审计含行数明细", detail and ("总行数" in detail), detail)


def group_department(admin, viewer):
    print("\n[H2] 部门归口 + 全天无打卡补行 + 异常页口径")
    # 1) 部门权限与 CRUD
    st, r = api("/api/department/list", token=viewer)
    check("部门清单 VIEWER 可读", st == 200 and isinstance(r.get("data"), list), r)
    st, r = api("/api/department", method="POST", body={"name": "回归测试部门X", "sort": 999}, token=viewer)
    check("部门写接口 VIEWER 被拒", st in (401, 403) or r.get("code") in (401, 403), r)
    st, r = api("/api/department", method="POST", body={"name": "回归测试部门X", "sort": 999}, token=admin)
    check("部门新建 ADMIN 可写", r.get("code") == 200, r)
    did = None
    for x in api("/api/department/list", token=admin)[1]["data"]:
        if x["name"] == "回归测试部门X": did = x["id"]
    check("新建后清单可见", did is not None, "")
    st, r = api("/api/department", method="POST", body={"name": "回归测试部门X", "sort": 1}, token=admin)
    check("部门重名被拒", r.get("code") != 200, r)
    st, r = api("/api/department/enabled", token=admin)
    check("启用部门下拉可用", st == 200 and isinstance(r.get("data"), list), r)
    # 2) 有人的部门禁删
    row = qall("SELECT id FROM att_department WHERE name IN (SELECT department FROM att_person WHERE deleted=0) LIMIT 1")
    if row:
        st, r = api(f"/api/department/{row[0]['id']}", method="DELETE", token=admin)
        check("有人在的部门禁删", r.get("code") != 200, r)
    # 3) 导入归口：已有档案人员，源文件部门写错 → 记录部门落档案部门
    plist = qall("SELECT att_number, name, department FROM att_person WHERE deleted=0 AND status=1 AND att_number != '' ORDER BY id LIMIT 1")
    person = plist[0] if plist else None
    check("存在可用的档案人员", person is not None, "")
    if person:
        cleanup_import_keys([person["att_number"]], "2026-12-09")
        p5 = os.path.join(WORK, "r_dept.csv")
        csv(p5, HEADER + "\n错误部门,%s,%s,2026-12-09 08:05:00,上班签到,3,1,,面部,,0,36\n" % (person["name"], person["att_number"]))
        d5 = (upload(p5, admin).get("data") or {})
        check("归口导入成功", d5.get("importedRows") == 1, d5)
        recl = qall("SELECT department FROM att_record WHERE att_number=? AND DATE(punch_time)='2026-12-09' LIMIT 1",
                    (person["att_number"],))
        rec = recl[0] if recl else None
        check("记录部门归口到档案部门", rec and rec["department"] == person["department"],
              (rec, person["department"]))
    # 4) 全天无打卡补行
    st, r = api("/api/record/page?page=1&size=200&groupByDay=true&startDate=2026-12-09&endDate=2026-12-09", token=admin)
    absent = [x for x in (r.get("data") or {}).get("records", []) if x.get("absent")]
    check("按天合并含全天无打卡补行", len(absent) > 0, len(absent))
    check("补行状态为缺卡", all(x.get("missingCount", 0) >= 1 for x in absent), "")
    st, r2 = api("/api/record/page?page=1&size=200&groupByDay=true&startDate=2026-12-09&endDate=2026-12-09&punchType=MORNING_IN", token=admin)
    check("按动作筛选排除补行", all(not x.get("absent") for x in (r2.get("data") or {}).get("records", [])), "")
    exec_sql("INSERT OR IGNORE INTO att_holiday(date, type, remark) VALUES ('2026-01-01','REST','元旦')")
    st, r = api("/api/record/page?page=1&size=500&groupByDay=true&startDate=2026-01-01&endDate=2026-01-01", token=admin)
    absent = [x for x in (r.get("data") or {}).get("records", []) if x.get("absent")]
    check("节假日(REST)无补行", len(absent) == 0, len(absent))
    st, r = api("/api/record/page?page=1&size=500&groupByDay=true&startDate=2026-12-05&endDate=2026-12-05", token=admin)
    absent = [x for x in (r.get("data") or {}).get("records", []) if x.get("absent")]
    check("周六无补行", len(absent) == 0, len(absent))
    # 5) 异常考勤页不混入正常行（未处置视图只含 abnormal 行）
    st, r = api("/api/daily/page?date=2026-12-09&page=1&size=500&handled=0", token=admin)
    ex_rows = (r.get("data") or {}).get("records", [])
    check("异常页未处置视图全为异常行", all(x.get("abnormal") for x in ex_rows),
          f"rows={len(ex_rows)} normal={sum(1 for x in ex_rows if not x.get('abnormal'))}")
    # 6) 批量修正 FORCE（以请假/外出为准）：正常点也被覆盖；默认模式保持跳过正常点
    if person:
        pdrows = api("/api/record/page?page=1&size=5&groupByDay=true&startDate=2026-12-09&endDate=2026-12-09&attNumber=" + person["att_number"], token=admin)[1]["data"]["records"]
        if pdrows:
            pts = pdrows[0]["points"]
            frows = [{"attNumber": person["att_number"], "date": "2026-12-09",
                      "periodNo": p["periodNo"], "kind": p["kind"], "fixType": "请假", "remark": "回归FORCE"} for p in pts]
            st, r = api("/api/fix/batch?mode=FORCE", method="POST", body=frows, token=admin)
            d = r.get("data") or {}
            check("FORCE模式正常点也被修正", d.get("created", 0) >= 1, d)
            after = api("/api/record/page?page=1&size=5&groupByDay=true&startDate=2026-12-09&endDate=2026-12-09&attNumber=" + person["att_number"], token=admin)[1]["data"]["records"]
            fixed_cnt = sum(1 for p in (after[0]["points"] if after else []) if p.get("fixed"))
            check("修正后状态点带请假标记", fixed_cnt >= 1, fixed_cnt)
            for fr in frows:
                api(f"/api/fix?attNumber={fr['attNumber']}&date=2026-12-09&periodNo={fr['periodNo']}&kind={fr['kind']}", method="DELETE", token=admin)
    # 7) 清理测试部门
    if did:
        api(f"/api/department/{did}", method="DELETE", token=admin)


def group_user_tier(admin):
    print("\n[I2] 用户管理分级管控 + 审计角色过滤")
    ts = int(time.time())
    mgr_name = f"rg_mgr_{ts}"
    mgr2_name = f"rg_mgr2_{ts}"
    created_ids = []

    # 1) admin 创建 MANAGER 测试账号并登录
    st, r = api("/api/user", "POST", {"username": mgr_name, "password": "Rg@2026Mgr",
                                      "role": "MANAGER", "displayName": "回归考勤管理员"}, token=admin)
    check("admin 可创建 MANAGER 账号", st == 200 and r.get("code") == 200, r)
    mgr_tok = login(mgr_name, "Rg@2026Mgr")
    check("MANAGER 可登录", mgr_tok is not None)
    if not mgr_tok:
        return

    # 2) MANAGER 列表无 ADMIN 账号
    st, r = api("/api/user/page?page=1&size=200", token=mgr_tok)
    recs = (r.get("data") or {}).get("records") or []
    check("MANAGER 可访问用户管理", st == 200 and r.get("code") == 200, f"status={st}")
    admins_visible = [x.get("username") for x in recs if x.get("role") == "ADMIN"]
    check("MANAGER 列表无 ADMIN 账号", not admins_visible, admins_visible)

    # 3) 不可创建同级 MANAGER，也不可创建 ADMIN；同级管理员由超管创建供下方越权测试
    st, r = api("/api/user", "POST", {"username": mgr2_name, "password": "Rg@2026Mg2",
                                      "role": "MANAGER", "displayName": "回归同级管理员"}, token=mgr_tok)
    check("MANAGER 创建同级 MANAGER 被拒(403)", st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")
    st, r = api("/api/user", "POST", {"username": mgr2_name, "password": "Rg@2026Mg2",
                                      "role": "MANAGER", "displayName": "回归同级管理员"}, token=admin)
    check("ADMIN 可创建 MANAGER 账号", st == 200 and r.get("code") == 200, r)
    st, r = api("/api/user", "POST", {"username": f"rg_bad_{ts}", "password": "Rg@2026Bad",
                                      "role": "ADMIN"}, token=mgr_tok)
    check("MANAGER 创建 ADMIN 被拒(403)", st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")

    # 3a) 同级考勤管理员不可互改角色/资料/密码/停用/删除/权限，本人也不可改自己的角色
    mgr2_id = q1("SELECT id FROM att_user WHERE username=?", (mgr2_name,))
    mgr1_id = q1("SELECT id FROM att_user WHERE username=?", (mgr_name,))
    st, r = api("/api/user", "PUT", {"id": mgr2_id, "role": "VIEWER"}, token=mgr_tok)
    check("MANAGER 修改其他 MANAGER 角色被拒(403)", st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")
    st, r = api("/api/user", "PUT", {"id": mgr2_id, "displayName": "被篡改"}, token=mgr_tok)
    check("MANAGER 修改其他 MANAGER 资料被拒(403)", st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")
    st, r = api(f"/api/user/{mgr2_id}/resetPassword", "PUT", {}, token=mgr_tok)
    check("MANAGER 重置其他 MANAGER 密码被拒(403)", st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")
    st, r = api(f"/api/user/{mgr2_id}", "DELETE", token=mgr_tok)
    check("MANAGER 删除其他 MANAGER 被拒(403)", st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")
    st, r = api("/api/user", "PUT", {"id": mgr1_id, "role": "EMPLOYEE"}, token=mgr_tok)
    check("MANAGER 修改自己角色被拒(403)", st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")
    st, r = api("/api/user", "PUT", {"id": mgr1_id, "displayName": "回归同级管理员本人"}, token=mgr_tok)
    check("MANAGER 可维护本人资料", st == 200 and r.get("code") == 200, r)
    api("/api/user", "PUT", {"id": mgr1_id, "displayName": "回归管理员"}, token=admin)

    # 3b) 可分配角色接口：后端实时计算（前端下拉数据源，与保存校验同口径）
    st, r = api("/api/user/assignableRoles", token=admin)
    admin_roles = [x.get("value") for x in (r.get("data") or [])]
    check("ADMIN 可分配角色含全部 4 项", st == 200 and set(admin_roles) == {"ADMIN", "MANAGER", "VIEWER", "EMPLOYEE"}, admin_roles)
    st, r = api("/api/user/assignableRoles", token=mgr_tok)
    mgr_roles = [x.get("value") for x in (r.get("data") or [])]
    check("MANAGER 可分配角色=2 项（仅 VIEWER/EMPLOYEE）",
          st == 200 and set(mgr_roles) == {"VIEWER", "EMPLOYEE"}, mgr_roles)
    emp_name = f"rg_emp_{ts}"
    emp_att = f"RGE{ts % 1000000}"
    api("/api/person", "POST", {"name": "回归豁免员工", "attNumber": emp_att, "department": "测试部"}, token=admin)
    st, r = api("/api/user", "POST", {"username": emp_name, "password": "Rg@2026Emp",
                                      "role": "EMPLOYEE", "displayName": "回归员工豁免",
                                      "attNumber": emp_att}, token=mgr_tok)
    check("MANAGER 可创建 EMPLOYEE（my.view 豁免）", st == 200 and r.get("code") == 200, r)

    # 4) 不可把 VIEWER 提为 ADMIN
    vid = q1("SELECT id FROM att_user WHERE username='viewer'")
    orig_disp = q1("SELECT display_name FROM att_user WHERE username='viewer'")
    st, r = api("/api/user", "PUT", {"id": vid, "role": "ADMIN"}, token=mgr_tok)
    check("MANAGER 提拔他人为 ADMIN 被拒(403)", st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")

    # 5) 不可修改/删除 ADMIN 账号
    aid = q1("SELECT id FROM att_user WHERE username='admin'")
    st, r = api("/api/user", "PUT", {"id": aid, "displayName": "被篡改"}, token=mgr_tok)
    check("MANAGER 修改 ADMIN 被拒(403)", st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")
    st, r = api(f"/api/user/{aid}", "DELETE", token=mgr_tok)
    check("MANAGER 删除 ADMIN 被拒(403)", st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")

    # 6) 可正常编辑低级账号（改姓名并还原）
    st, r = api("/api/user", "PUT", {"id": vid, "displayName": f"回归临时{ts}"}, token=mgr_tok)
    check("MANAGER 可编辑 VIEWER 账号", st == 200 and r.get("code") == 200, r)
    api("/api/user", "PUT", {"id": vid, "displayName": orig_disp}, token=admin)

    # 7) 审计过滤：MANAGER 看不到 ADMIN 的操作记录
    st, r = api("/api/oplog/page?page=1&size=100", token=mgr_tok)
    logs = (r.get("data") or {}).get("records") or []
    check("MANAGER 可查看操作审计", st == 200 and r.get("code") == 200, f"status={st}")
    admin_logs = [x.get("id") for x in logs if x.get("operatorRole") == "ADMIN"]
    check("MANAGER 审计列表无 ADMIN 记录", not admin_logs, admin_logs[:5])
    # 非超管审计脱敏：任何可见行的对象/详情都不得出现「白名单」（2026-12-25 用户口径）
    wl_leak = [x.get("id") for x in logs
               if "白名单" in str(x.get("target") or "") + str(x.get("detail") or "")]
    check("MANAGER 审计列表无白名单字样", not wl_leak, wl_leak[:5])
    null_role = q1("SELECT COUNT(*) FROM att_op_log WHERE operator_role IS NULL AND user_id IS NOT NULL")
    check("存量审计操作者角色已回填", null_role == 0, f"未回填 {null_role} 行")

    # 8) 菜单配置：MANAGER 可含 user/oplog；VIEWER 配了会被剔除
    st, r = api("/api/role/menus", "PUT", {"role": "MANAGER", "menuKeys": ["dashboard", "record", "user", "oplog"]}, token=admin)
    check("保存 MANAGER 菜单含用户管理/操作审计", st == 200 and r.get("code") == 200, r)
    st, r = api("/api/role/menus", token=admin)
    menus = (r.get("data") or {}).get("MANAGER") or []
    check("MANAGER 菜单含 user 与 oplog", "user" in menus and "oplog" in menus, menus)
    st, r = api("/api/role/menus", "PUT", {"role": "VIEWER", "menuKeys": ["dashboard", "user", "oplog"]}, token=admin)
    st, r = api("/api/role/menus", token=admin)

    # 9) 关联考勤号：存在性校验 + 一号一账号（新建人员，避免与自助查询组种子账号冲突）
    st, r = api("/api/person", "POST", {"name": "回归关联员", "attNumber": f"RGA{ts % 1000000}", "department": "测试部"}, token=admin)
    check("创建关联校验测试人员", st == 200 and r.get("code") == 200, r)
    link_att = f"RGA{ts % 1000000}"
    u1 = f"rg_att1_{ts}"
    st, r = api("/api/user", "POST", {"username": u1, "password": "Rg@2026At", "role": "VIEWER",
                                      "attNumber": "NOPE999"}, token=admin)
    check("关联不存在的考勤号被拒(400)", r.get("code") == 400 and "不存在" in (r.get("msg") or ""), r)
    st, r = api(f"/api/user/checkAtt?attNumber={link_att}", token=admin)
    d = r.get("data") or {}
    check("checkAtt 能匹配到人员档案", d.get("exists") and d.get("personName"), d)
    st, r = api("/api/user", "POST", {"username": u1, "password": "Rg@2026At", "role": "VIEWER",
                                      "attNumber": link_att}, token=admin)
    check("关联有效考勤号成功", st == 200 and r.get("code") == 200, r)
    uid1 = q1("SELECT id FROM att_user WHERE username=?", (u1,))
    u2 = f"rg_att2_{ts}"
    st, r = api("/api/user", "POST", {"username": u2, "password": "Rg@2026At", "role": "EMPLOYEE",
                                      "attNumber": link_att}, token=admin)
    check("重复关联同一考勤号被拒(400)", r.get("code") == 400 and "已关联" in (r.get("msg") or ""), r)
    api(f"/api/user/{uid1}", "DELETE", token=admin)
    vmenus = (r.get("data") or {}).get("VIEWER") or []
    check("VIEWER 菜单不含 user/oplog", "user" not in vmenus and "oplog" not in vmenus, vmenus)

    # 9) 自助修改密码
    st, r = api("/api/auth/changePassword", "POST", {"oldPassword": "Rg@2026Mgr", "newPassword": "Rg@2026Mgr"}, token=mgr_tok)
    check("改密码与新密码相同被拒", r.get("code") == 400, r)
    st, r = api("/api/auth/changePassword", "POST", {"oldPassword": "wrong-old", "newPassword": "Rg@2026N9"}, token=mgr_tok)
    check("原密码错误被拒", r.get("code") == 400, r)
    st, r = api("/api/auth/changePassword", "POST", {"oldPassword": "Rg@2026Mgr", "newPassword": "Rg@2026N9"}, token=mgr_tok)
    new_tok = (r.get("data") or {}).get("token")
    check("修改密码成功并返回新Token", r.get("code") == 200 and new_tok, r)
    st, r = api("/api/auth/info", token=new_tok)
    check("新Token可用", st == 200 and r.get("code") == 200, f"status={st} code={r.get('code')}")
    st, r = api("/api/user/page?page=1&size=1", token=mgr_tok)
    check("改密后旧Token失效(401)", st == 401 or r.get("code") == 401, f"status={st} code={r.get('code')}")
    audit_row = q1("SELECT operator_role FROM att_op_log WHERE action='PASSWORD_CHANGE' AND username=?", (mgr_name,))
    check("改密审计带角色快照", audit_row == "MANAGER", audit_row)

    # 清理测试账号
    for name in (mgr_name, mgr2_name):
        uid = q1("SELECT id FROM att_user WHERE username=?", (name,))
        if uid:
            api(f"/api/user/{uid}", "DELETE", token=admin)


def group_person_leave(admin):
    print("\n[I4] 离职登记与按天统计口径")
    ts = int(time.time())
    att = f"RGL{ts % 1000000}"

    # 1) 权限：当前口径 MANAGER 模板含 person.delete；先以 DENY 验证越权拦截，再验证模板内可删
    st, r = api("/api/perm/roles", token=admin)
    roles = r.get("data") or {}
    mgr_perms = roles.get("MANAGER") or []
    check("MANAGER 模板含人员删除权限", "person.delete" in mgr_perms, mgr_perms)
    st, r = api("/api/user", "POST", {"username": f"rg_lm_{ts}", "password": "Rg@2026Lm",
                                      "role": "MANAGER", "displayName": "离职回归管理员"}, token=admin)
    mtok = login(f"rg_lm_{ts}", "Rg@2026Lm")
    check("离职回归 MANAGER 可登录", mtok is not None)
    st, r = api("/api/person", "POST", {"name": "回归离职员", "attNumber": att, "department": "测试部"}, token=admin)
    check("创建离职回归测试人员", st == 200 and r.get("code") == 200, r)
    pid = q1("SELECT id FROM att_person WHERE att_number=?", (att,))
    mid = q1("SELECT id FROM att_user WHERE username=?", (f"rg_lm_{ts}",))
    if mtok and mid:
        api(f"/api/perm/user/{mid}", "PUT", {"grants": [], "denies": ["person.delete"]}, token=admin)
        st, r = api(f"/api/person/{pid}", "DELETE", token=mtok)
        check("MANAGER 收回删除权限后删除人员被拒(403)", st == 403 or r.get("code") == 403,
              f"status={st} code={r.get('code')}")
        api(f"/api/perm/user/{mid}", "PUT", {"grants": [], "denies": []}, token=admin)
        # 用独立临时人员验证正向删除，避免影响下方离职统计链路
        d_att = f"RGD{ts % 1000000}"
        api("/api/person", "POST", {"name": "回归授权删除员", "attNumber": d_att, "department": "测试部"},
            token=admin)
        dpid = q1("SELECT id FROM att_person WHERE att_number=?", (d_att,))
        st, r = api(f"/api/person/{dpid}", "DELETE", token=mtok)
        check("MANAGER 按模板权限可删除人员", st == 200 and r.get("code") == 200,
              f"status={st} code={r.get('code')}")

    # 2) 离职登记（离职日期 2026-10-15）：落库校验
    st, r = api(f"/api/person/{pid}/status?status=0&leaveDate=2026-10-15", "PUT", token=admin)
    check("离职登记成功", st == 200 and r.get("code") == 200, r)
    ld = q1("SELECT leave_date FROM att_person WHERE id=?", (pid,))
    check("离职日期已落库", ld == "2026-10-15", ld)

    # 3) 按天口径：离职当天(10-15)仍计入；离职后(10-19)不再计入
    st, r = api("/api/daily/byDate?date=2026-10-15", token=admin)
    rows = r.get("data") or []
    check("离职当天仍计入日汇总", any(x.get("attNumber") == att for x in rows), att)
    st, r = api("/api/daily/byDate?date=2026-10-19", token=admin)
    rows = r.get("data") or []
    check("离职次日不再计入日汇总", not any(x.get("attNumber") == att for x in rows), att)

    # 4) 缺勤补行同口径：离职当天有补行，之后无补行
    st, r = api("/api/record/page?page=1&size=500&groupByDay=true&startDate=2026-10-15&endDate=2026-10-15", token=admin)
    absent = [x for x in (r.get("data") or {}).get("records", []) if x.get("absent")]
    check("离职当天仍有缺勤补行", any(x.get("attNumber") == att for x in absent), att)
    st, r = api("/api/record/page?page=1&size=500&groupByDay=true&startDate=2026-10-19&endDate=2026-10-19", token=admin)
    absent = [x for x in (r.get("data") or {}).get("records", []) if x.get("absent")]
    check("离职次日无缺勤补行", not any(x.get("attNumber") == att for x in absent), att)

    # 5) 离职人员打卡仍入库 + 导入报告提示
    p = os.path.join(WORK, f"r_leave_{ts}.csv")
    csv(p, HEADER + f"\n测试部,回归离职员,{att},2026-10-19 08:30:00,上班签到,3,1,,面部,,0,36\n")
    r = upload(p, admin)
    d = r.get("data") or {}
    check("离职人员打卡照常入库", d.get("importedRows") == 1, d.get("importedRows"))
    quality = " ".join(d.get("qualityIssues") or [])
    check("导入报告提示离职人员打卡", "已离职" in quality and att in quality, quality[:120])
    cnt = q1("SELECT COUNT(*) FROM att_record WHERE att_number=? AND DATE(punch_time)='2026-10-19'", (att,))
    check("离职后打卡记录保留在流水", cnt == 1, cnt)

    # 5.5) 记录页默认隐藏离职日之后的记录；打开"显示离职后记录"可查看；按天合并视图同口径
    st, r = api(f"/api/record/page?attNumber={att}&startDate=2026-10-19&endDate=2026-10-19&page=1&size=50", token=admin)
    check("记录页默认隐藏离职后记录", (r.get("data") or {}).get("total") == 0, (r.get("data") or {}).get("total"))
    st, r = api(f"/api/record/page?attNumber={att}&startDate=2026-10-19&endDate=2026-10-19&page=1&size=50&showDeparted=true", token=admin)
    check("打开开关可查看离职后记录", (r.get("data") or {}).get("total") == 1, (r.get("data") or {}).get("total"))
    st, r = api(f"/api/record/page?attNumber={att}&startDate=2026-10-19&endDate=2026-10-19&groupByDay=true&page=1&size=50", token=admin)
    check("按天合并默认隐藏离职后记录", (r.get("data") or {}).get("total") == 0, (r.get("data") or {}).get("total"))
    st, r = api(f"/api/record/page?attNumber={att}&startDate=2026-10-19&endDate=2026-10-19&groupByDay=true&page=1&size=50&showDeparted=true", token=admin)
    check("按天合并开开关可查看", (r.get("data") or {}).get("total") == 1, (r.get("data") or {}).get("total"))

    # 6) 离职日期之前的日期导入不受影响（提示只针对统计口径，不阻导入）
    st, r = api("/api/daily/byDate?date=2026-10-13", token=admin)
    rows = r.get("data") or []
    check("离职前日期计入日汇总", any(x.get("attNumber") == att for x in rows), att)

    # 7) 启用复职：离职日期清除，重新纳入统计
    st, r = api(f"/api/person/{pid}/status?status=1", "PUT", token=admin)
    check("启用复职成功", st == 200 and r.get("code") == 200, r)
    ld = q1("SELECT leave_date FROM att_person WHERE id=?", (pid,))
    check("复职后离职日期已清除", ld is None, ld)
    st, r = api("/api/daily/byDate?date=2026-10-19", token=admin)
    rows = r.get("data") or []
    check("复职后重新计入日汇总", any(x.get("attNumber") == att for x in rows), att)
    st, r = api(f"/api/record/page?attNumber={att}&startDate=2026-10-19&endDate=2026-10-19&page=1&size=50", token=admin)
    check("复职后记录页默认可见", (r.get("data") or {}).get("total") == 1, (r.get("data") or {}).get("total"))

    # 8) 收尾：admin 删除测试人员（软删）
    st, r = api(f"/api/person/{pid}", "DELETE", token=admin)
    check("ADMIN 可删除人员", st == 200 and r.get("code") == 200, r)



def group_perm(admin):
    print("\n[I3] 功能点权限矩阵 + 考勤一览导出")
    ts = int(time.time())
    uname = f"rg_perm_{ts}"
    # 建立测试账号（VIEWER 模板）
    st, r = api("/api/user", "POST", {"username": uname, "password": "Rg@2026Pm1",
                                      "role": "VIEWER", "displayName": "回归权限账号"}, token=admin)
    check("创建测试账号成功", st == 200 and r.get("code") == 200, r)
    uid = q1("SELECT id FROM att_user WHERE username=?", (uname,))
    tok = login(uname, "Rg@2026Pm1")
    check("测试账号可登录", tok is not None)
    if not tok or not uid:
        return

    # 1) 权限点清单与角色模板
    st, r = api("/api/perm/defs", token=admin)
    groups = (r.get("data") or {}).get("groups") or {}
    all_perms = (r.get("data") or {}).get("all") or []
    check("权限点清单可读取且含 fix.mark.hide", st == 200 and len(groups) == 3
          and "fix.mark.hide" in (groups.get("系统设置") or []) and len(all_perms) == 35,
          (list(groups.keys()), len(all_perms)))
    st, r = api("/api/perm/roles", token=admin)
    roles = r.get("data") or {}
    check("角色模板可读取且ADMIN含 fix.mark.hide", st == 200 and "fix.mark.hide" in (roles.get("ADMIN") or []),
          len(roles.get("ADMIN") or []))
    check("fix.mark.hide 不进任何默认角色模板", st == 200 and all(
        "fix.mark.hide" not in (roles.get(role) or []) for role in ("MANAGER", "VIEWER", "EMPLOYEE")), "按账号单独授权")

    # 2) 基线：无 oplog.view 时审计页 403，给予后 200（加授立即生效）
    st, r = api("/api/oplog/page?page=1&size=5", token=tok)
    check("未授权时审计页被拒(403)", st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")
    st, r = api(f"/api/perm/user/{uid}", "PUT", {"grants": ["oplog.view"], "denies": []}, token=admin)
    check("单独加授 oplog.view 成功", st == 200 and r.get("code") == 200, r)
    st, r = api("/api/oplog/page?page=1&size=5", token=tok)
    check("加授后审计页可访问", st == 200 and r.get("code") == 200, f"status={st} code={r.get('code')}")

    # 3) DENY 优先：禁止 record.view 后记录页 403
    st, r = api(f"/api/perm/user/{uid}", "PUT", {"grants": ["oplog.view"], "denies": ["record.view"]}, token=admin)
    st, r = api("/api/record/page?page=1&size=1", token=tok)
    check("DENY 优先生效（记录页403）", st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")
    st, r = api(f"/api/perm/user/{uid}", "PUT", {"grants": [], "denies": []}, token=admin)
    st, r = api("/api/record/page?page=1&size=1", token=tok)
    check("清除差异后按模板恢复访问", st == 200 and r.get("code") == 200, f"status={st}")

    # 4) 授权红线：MANAGER 不能维护角色模板、不能授出自己没有的权限
    mgr = f"rg_pmgr_{ts}"
    api("/api/user", "POST", {"username": mgr, "password": "Rg@2026Pm2", "role": "MANAGER"}, token=admin)
    mtok = login(mgr, "Rg@2026Pm2")
    check("MANAGER 登录成功(权限组)", mtok is not None)
    st, r = api("/api/perm/roles", "PUT", {"role": "VIEWER", "codes": ["dashboard.view"]}, token=mtok)
    check("MANAGER 不能维护角色模板(403)", st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")
    st, r = api(f"/api/perm/user/{uid}", "PUT",
                {"grants": ["role.template.edit"], "denies": []}, token=mtok)
    check("MANAGER 不能授出自己没有的权限(403)", st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")
    st, r = api(f"/api/perm/user/{uid}", "PUT",
                {"grants": ["oplog.view"], "denies": []}, token=mtok)
    check("MANAGER 无 user.grant 时不能给低级账号加授权限(403)",
          st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")

    # 5) 角色模板可保存（ADMIN），模板权限不被越权写
    st, r = api("/api/perm/roles", "PUT", {"role": "VIEWER",
                                            "codes": ["dashboard.view", "record.view", "record.export"]}, token=admin)
    check("ADMIN 可保存角色模板", st == 200 and r.get("code") == 200, r)

    # 6) 考勤一览导出：合法 xlsx + 七列结构
    st, body = api("/api/export/record?mode=SIMPLE&startDate=2026-12-09&endDate=2026-12-09", token=admin, raw=True)
    check("考勤一览导出返回 xlsx", st == 200 and body[:2] == b"PK", f"status={st}")
    try:
        import io as _io
        import openpyxl
        wb = openpyxl.load_workbook(_io.BytesIO(body))
        ws = wb.worksheets[0]
        header = [ws.cell(row=1, column=i).value for i in range(1, 8)]
        check("考勤一览表头为七列（含考勤号与动态时段列）",
              header[:5] == ["日期", "星期", "姓名", "考勤号码", "部门"]
              and "签到" in str(header[5]) and "签到" in str(header[6]), header)
        check("考勤一览不含处置状态列", all("处置" not in str(h) for h in header), header)
        check("考勤一览附统计Sheet", any(s.title == "统计" for s in wb.worksheets),
              [s.title for s in wb.worksheets])
    except ImportError:
        print("  SKIP  未安装 openpyxl，跳过表头断言")
    st, r = api("/api/export/record?mode=SIMPLE", token=admin)
    check("考勤一览缺少日期区间被拒", r.get("code") == 400 or st == 400, r)

    # 清理
    # 关键：第 5 步把 VIEWER 模板改成了 3 个权限点，必须还原成出厂模板。
    # 否则后续分组里"查看员只读导出"之类的断言会拿到一个被污染的模板，403 看起来像权限 Bug。
    st, r = api("/api/perm/roles", "PUT", {"role": "VIEWER", "codes": [
        "dashboard.view", "record.view", "record.export", "daily.view", "exception.view",
        "person.view", "department.view", "device.view", "rule.view", "whitelist.view",
        "holiday.view"]}, token=admin)
    check("VIEWER 模板已还原为出厂 11 项", st == 200 and r.get("code") == 200, r)
    for name in (uname, mgr):
        tid = q1("SELECT id FROM att_user WHERE username=?", (name,))
        if tid:
            api(f"/api/user/{tid}", "DELETE", token=admin)


def group_sysconfig_devices(admin, manager):
    print("\n[K1] 系统配置 + 多品牌设备适配")
    ts = int(time.time())
    # 1) 公开接口无需登录
    st, r = api("/api/config/public")
    check("系统名称公开接口无需登录", st == 200 and r.get("code") == 200 and r.get("data", {}).get("systemName"),
          r)
    # 2) MANAGER 无 system.config 权限（模板不含）→ 403
    st, r = api("/api/config/system", "PUT", {"systemName": "越权测试"}, token=manager)
    check("MANAGER 修改系统名称被拒(403)", st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")
    # 3) ADMIN 读写系统名称
    st, r = api("/api/config/system", "PUT", {"systemName": "示例单位考勤系统（回归）"}, token=admin)
    check("ADMIN 修改系统名称", st == 200 and r.get("code") == 200, r)
    st, r = api("/api/config/system", token=admin)
    check("系统名称读取一致", st == 200 and r.get("data", {}).get("systemName") == "示例单位考勤系统（回归）", r)
    check("公开接口同步新名称",
          api("/api/config/public")[1].get("data", {}).get("systemName") == "示例单位考勤系统（回归）")
    api("/api/config/system", "PUT", {"systemName": "考勤系统"}, token=admin)  # 还原
    # 4) 海康 ISAPI 设备：建档、字段脱敏、测试连接（无真设备 → ok=false 但接口工作）、拉取接口可达
    st, r = api("/api/device", "POST", {"machineNo": f"RGHIK{ts % 100000}", "pullMode": "HIK",
                                        "deviceIp": "10.255.255.1", "httpPort": 80,
                                        "httpUser": "admin", "httpPass": "Rg@2026Hik",
                                        "model": "回归海康模拟"}, token=admin)
    check("创建海康 ISAPI 设备", st == 200 and r.get("code") == 200, r)
    hid = q1("SELECT id FROM att_device WHERE machine_no LIKE 'RGHIK%' ORDER BY id DESC LIMIT 1")
    try:
        rows = qall("SELECT http_user, http_pass, http_port, http_path, pull_mode FROM att_device WHERE id=?", (hid,))
        check("HIK 设备 HTTP 字段落库", rows and rows[0]["http_user"] == "admin"
              and rows[0]["pull_mode"] == "HIK" and rows[0]["http_port"] == 80, rows)
        st, r = api(f"/api/device/{hid}/test", "POST", token=admin)
        data = r.get("data") or {}
        # D-6 起 /test 也受抓取总开关约束：关闭时 409 是预期；开启时应返回 ok=false + 原因
        check("测试连接接口工作（总开关关闭拒绝或返回失败原因）",
              (r.get("code") == 409) or (st == 200 and data.get("ok") is False and data.get("message")), data)
        st, r = api(f"/api/device/{hid}/pull", "POST", token=admin)
        check("HIK 手动拉取接口可达", st in (200, 409), f"status={st}")
    finally:
        api(f"/api/device/{hid}", "DELETE", token=admin)
    # 5) Webhook 字段映射：配置映射 → 自定义 JSON 上报 → 入库
    st, r = api("/api/config/webhookMap", "PUT", {"fieldMap": json.dumps({
        "attNumber": "/staffId", "name": "/nick", "punchTime": "/t", "machineNo": "/dev"})}, token=admin)
    check("保存 webhook 字段映射", st == 200 and r.get("code") == 200, r)
    att = f"RGM{ts % 1000000}"
    st, r = api("/api/record/webhook", "POST", {
        "staffId": att, "nick": "映射回归员", "t": "2026-12-09 10:00:00", "dev": "RGW1"})
    check("自定义字段 JSON 上报成功", st == 200 and r.get("code") == 200, r)
    row = q1("SELECT person_name FROM att_record WHERE att_number=? AND machine_no='RGW1'", (att,))
    check("映射字段正确入库（考勤号+姓名来自映射）", row == "映射回归员", row)
    api("/api/config/webhookMap", "PUT", {"fieldMap": ""}, token=admin)  # 清空还原


def group_whitelist_punch(admin):
    print("\n[J1] 白名单自动打卡：下班卡补生成 + 窗口收紧")
    ts = int(time.time())
    # 1) 建测试人员（部门=测试部，走全局规则）
    att = f"RGW{ts % 1000000}"
    st, r = api("/api/person", "POST", {"name": "回归白名单员", "attNumber": att, "department": "测试部"}, token=admin)
    check("创建白名单测试人员", st == 200 and r.get("code") == 200, r)
    # 2) 加入白名单（不配置随机窗口 → 走全局默认收紧窗）
    st, r = api("/api/whitelist", "POST", {"attNumber": att, "coverPeriod": "ALL", "enabled": 1}, token=admin)
    check("新增白名单条目成功", st == 200 and r.get("code") == 200, r)
    wid = q1("SELECT id FROM att_whitelist WHERE att_number=?", (att,))
    try:
        # 3) 用最近一个工作日（从昨天起最多向前找 4 天，跳过周末）触发生成，幂等可重跑
        import datetime
        data = {}
        yest = None
        for back in range(1, 5):
            d = datetime.date.today() - datetime.timedelta(days=back)
            if d.weekday() >= 5:  # 周六/周日休息
                continue
            st, r = api(f"/api/whitelist/run?date={d.isoformat()}&id={wid}", "POST", token=admin)
            data = r.get("data") or {}
            yest = d.isoformat()
            if data.get("created") == 4:
                break
        check("白名单手动生成成功（最近工作日生成 3 张卡）",
              yest is not None and data.get("created") == 3, data)
        # 4) 验证落库：全局规则上午只配签到窗（00:00-09:00），判定不要求下班卡 →
        #    白名单不得凭空补一张 MORNING_OUT（历史版本会，造成"同一天两次下班"）
        rows = qall("SELECT punch_type, punch_time FROM att_record WHERE att_number=? AND DATE(punch_time)=?",
                    (att, yest))
        types = sorted(x["punch_type"] for x in rows)
        check("生成记录含 MORNING_IN/AFTERNOON_IN/AFTERNOON_OUT（无凭空 MORNING_OUT）",
              types == ["AFTERNOON_IN", "AFTERNOON_OUT", "MORNING_IN"], types)
        check("未配签退窗的时段不生成下班卡（返回 noOutWindow=1）",
              (data.get("noOutWindow") or 0) == 1, data)
        ok_win = all(
            (x["punch_type"] == "MORNING_IN" and "08:20" <= x["punch_time"][11:16] <= "09:00") or
            (x["punch_type"] == "AFTERNOON_IN" and "13:00" <= x["punch_time"][11:16] <= "13:30") or
            (x["punch_type"].endswith("_OUT") and "17:00" <= x["punch_time"][11:16] <= "18:00")
            for x in rows)
        check("打卡时间落在收紧窗口内（8:20-9:00 / 13:00-13:30 / 17:00-18:00）", ok_win,
              [(x["punch_type"], x["punch_time"][11:16]) for x in rows])
        check("来源标记为 EXEMPT",
              q1("SELECT COUNT(*) FROM att_record WHERE att_number=? AND DATE(punch_time)=? AND source='EXEMPT'",
                 (att, yest)) == 3)

        # 6) 迟到覆盖：造一张 9:30 迟到卡（全局规则上午签到截止 9:00、宽限 0 → LATE），
        #    重跑生成 → 迟到卡被删除、替换为窗口内正常卡，原 4 张自动卡保留
        wpid = q1("SELECT id FROM att_person WHERE att_number=?", (att,))
        late_t = f"{yest} 09:30:00"
        exec_sql("INSERT INTO att_record (person_id, person_name, att_number, department, punch_time, punch_type, source) "
                 "VALUES (?,?,?,?,?,?,'DEVICE')",
                 (wpid, "回归白名单员", att, "测试部", late_t, "MORNING_IN"))
        st, r = api(f"/api/whitelist/run?date={yest}&id={wid}", "POST", token=admin)
        data = r.get("data") or {}
        check("迟到卡触发覆盖（overwritten>=1）", st == 200 and (data.get("overwritten") or 0) >= 1, data)
        check("9:30 迟到卡已被删除",
              q1("SELECT COUNT(*) FROM att_record WHERE att_number=? AND punch_time=?",
                 (att, late_t)) == 0)
        check("覆盖后 MORNING_IN 仍存在且时间在 9:00 前",
              q1("SELECT COUNT(*) FROM att_record WHERE att_number=? AND DATE(punch_time)=? "
                 "AND punch_type='MORNING_IN' AND TIME(punch_time)<='09:00:00'", (att, yest)) >= 1)

        # 7) 早退覆盖：造一张 16:00 打早的下班卡（未归类型 punch_type 为空），
        #    重跑生成 → 痕迹卡被删除、补 17:00-18:00 正常下班卡
        early_t = f"{yest} 16:00:00"
        exec_sql("INSERT INTO att_record (person_id, person_name, att_number, department, punch_time, punch_type, source) "
                 "VALUES (?,?,?,?,?,NULL,'DEVICE')",
                 (wpid, "回归白名单员", att, "测试部", early_t))
        st, r = api(f"/api/whitelist/run?date={yest}&id={wid}", "POST", token=admin)
        data = r.get("data") or {}
        check("早退痕迹卡触发覆盖（overwritten>=1）", st == 200 and (data.get("overwritten") or 0) >= 1, data)
        check("16:00 早退痕迹卡已被删除",
              q1("SELECT COUNT(*) FROM att_record WHERE att_number=? AND punch_time=?",
                 (att, early_t)) == 0)
        check("正常下班卡仍保留（不误删窗口内真实卡）",
              q1("SELECT COUNT(*) FROM att_record WHERE att_number=? AND DATE(punch_time)=? "
                 "AND punch_type LIKE '%_OUT' AND TIME(punch_time)>='17:00:00'", (att, yest)) >= 1)
        # 7.1) 覆盖删除真实打卡必须留痕（等保：数据被系统改过要有痕迹可查）
        check("覆盖真实卡写入审计 WHITELIST_OVERWRITE",
              q1("SELECT COUNT(*) FROM att_op_log WHERE action='WHITELIST_OVERWRITE'") >= 1,
              qall("SELECT username, operator_role, target, detail FROM att_op_log "
                   "WHERE action='WHITELIST_OVERWRITE' ORDER BY id DESC LIMIT 2"))

        # 7.2) 白名单卡「删前快照 / 撤销后原样恢复」（用户口径：一起恢复、别留痕）
        #     记录现有 EXEMPT 卡 → 集体外出登记删卡 → 逐条撤销外出修正 → 卡原样恢复、快照清除
        before_cards = qall("SELECT punch_time, punch_type, raw_status, source FROM att_record "
                            "WHERE att_number=? AND DATE(punch_time)=? AND source='EXEMPT' ORDER BY punch_time",
                            (att, yest))
        check("集体外出前存在 EXEMPT 白名单卡（快照基数）", len(before_cards) == 3,
              [x["punch_time"][11:16] for x in before_cards])
        st, r = api("/api/fix/outgoing", "POST",
                    {"attNumbers": [att], "startDate": yest, "endDate": yest,
                     "reason": "回归-集体外出快照恢复", "deleteWhitelistPunch": True}, token=admin)
        od = r.get("data") or {}
        check("集体外出登记删除白名单卡成功", st == 200 and (od.get("cardsDeleted") or 0) == 3, od)
        check("删卡后当天 EXEMPT 卡清零",
              q1("SELECT COUNT(*) FROM att_record WHERE att_number=? AND DATE(punch_time)=? AND source='EXEMPT'",
                 (att, yest)) == 0)
        snap_key = f"outgoing.cards.{att}.{yest}"
        check("删卡前已写快照到 att_config",
              q1("SELECT COUNT(*) FROM att_config WHERE k=? AND LENGTH(v)>0", (snap_key,)) == 1, snap_key)
        # 逐条撤销该人该日所有 fix（periodNo 可能多时段，查库逐一删）
        fix_rows = qall("SELECT period_no, kind FROM att_status_fix WHERE att_number=? AND date=?", (att, yest))
        check("集体外出已生成外出修正", len(fix_rows) >= 1, fix_rows)
        for fr in fix_rows:
            api(f"/api/fix?attNumber={att}&date={yest}&periodNo={fr['period_no']}&kind={fr['kind']}",
                "DELETE", token=admin)
        after_cards = qall("SELECT punch_time, punch_type, raw_status, source FROM att_record "
                           "WHERE att_number=? AND DATE(punch_time)=? AND source='EXEMPT' ORDER BY punch_time",
                           (att, yest))
        check("撤销全部外出修正后白名单卡原样恢复（时间/类型一致）",
              after_cards == before_cards,
              {"before": [x["punch_time"][11:16] + "/" + x["punch_type"] for x in before_cards],
               "after": [x["punch_time"][11:16] + "/" + x["punch_type"] for x in after_cards]})
        check("恢复后快照已清除（别留痕）",
              q1("SELECT COUNT(*) FROM att_config WHERE k=? AND LENGTH(v)>0", (snap_key,)) == 0, snap_key)

        # 8) 离职人员：条目还在，但不应再生成卡，且结果里要暴露 inactive 计数
        st, r = api(f"/api/person/{wpid}/status?status=0&leaveDate={yest}", "PUT", token=admin)
        check("离职登记成功", st == 200 and r.get("code") == 200, r)
        st, r = api(f"/api/whitelist/run?date={yest}&id={wid}", "POST", token=admin)
        data = r.get("data") or {}
        check("离职人员不再生成白名单卡", st == 200 and (data.get("created") or 0) == 0, data)
        check("离职条目计入 inactive 提示", (data.get("inactive") or 0) >= 1, data)
    finally:
        # 5) 清理：删白名单、删测试人员与生成记录
        if wid:
            api(f"/api/whitelist/{wid}", "DELETE", token=admin)
        pid = q1("SELECT id FROM att_person WHERE att_number=?", (att,))
        if pid:
            api(f"/api/person/{pid}", "DELETE", token=admin)


def group_record_time(admin, viewer, manager):
    print("\n[M1] 改打卡时间：超管专属 + 页面无痕 + 审计留痕")
    att = "RT" + str(int(time.time()))[-6:]
    date = "2026-12-09"
    st, r = api("/api/person", "POST",
                {"name": "改时测试员", "attNumber": att, "department": "测试部"}, token=admin)
    check("创建改时测试人员", r.get("code") == 200, r)
    pid = q1("SELECT id FROM att_person WHERE att_number=?", (att,))
    try:
        t_late = f"{date} 09:30:00"
        t_other = f"{date} 13:05:00"
        exec_sql("INSERT INTO att_record(person_id,person_name,att_number,department,punch_time,punch_type,source) "
                 "VALUES (?,?,?,?,?,'MORNING_IN','DEVICE')", (pid, "改时测试员", att, "测试部", t_late))
        exec_sql("INSERT INTO att_record(person_id,person_name,att_number,department,punch_time,punch_type,source) "
                 "VALUES (?,?,?,?,?,'AFTERNOON_IN','DEVICE')", (pid, "改时测试员", att, "测试部", t_other))
        rid = q1("SELECT id FROM att_record WHERE att_number=? AND punch_time=?", (att, t_late))

        def morning_status():
            st2, rr = api(f"/api/daily/byDate?date={date}", token=admin)
            for x in (rr.get("data") or []):
                if x.get("attNumber") == att:
                    for p in (x.get("points") or []):
                        if p.get("periodNo") == 1 and p.get("kind") == "IN":
                            return p.get("status")
            return None

        check("改前 09:30 上午签到判为迟到", morning_status() == "LATE", morning_status())

        st, r = api(f"/api/record/{rid}/time", "PUT",
                    {"punchTime": f"{date} 08:50:00", "reason": "设备时钟快40分钟"}, token=admin)
        check("ADMIN 可改打卡时间", r.get("code") == 200 and (r.get("data") or {}).get("changed"), r)
        check("新时间已落库", q1("SELECT punch_time FROM att_record WHERE id=?", (rid,)) == f"{date} 08:50:00")
        check("打卡类型按新时间重推(MORNING_IN)",
              q1("SELECT punch_type FROM att_record WHERE id=?", (rid,)) == "MORNING_IN")
        check("改后上午签到判为正常（判定实时重算）", morning_status() == "NORMAL", morning_status())

        st, r = api(f"/api/record/page?attNumber={att}&startDate={date}&endDate={date}&size=20", token=admin)
        recs = (r.get("data") or {}).get("records") or []
        tgt = [x for x in recs if x.get("id") == rid]
        check("记录页展示新时间", bool(tgt) and "08:50" in str(tgt[0].get("punchTime")), tgt[:1])
        check("记录页不含任何修正标记", bool(tgt) and not tgt[0].get("fixed")
              and not tgt[0].get("modified"), tgt[:1])

        # 按 action 精确查：审计量随回归推进不断增大，靠"最新 N 条"里碰运气不可靠
        st, r = api("/api/oplog/page?action=RECORD_TIME_EDIT&size=20", token=admin)
        logs = (r.get("data") or {}).get("records") or []
        check("操作审计保留 RECORD_TIME_EDIT", st == 200 and bool(logs), f"status={st} n={len(logs)}")
        check("审计含原值→新值", any("08:50" in str(x.get("target") or "") for x in logs), logs[:1])
        # 审计页默认倒序：第一页要是最新记录，否则"刚刚谁改了什么"得翻到最后一页
        st, r = api("/api/oplog/page?size=5", token=admin)
        ids = [x.get("id") for x in ((r.get("data") or {}).get("records") or [])]
        check("审计页默认按时间倒序", len(ids) > 1 and ids == sorted(ids, reverse=True), ids)

        st, r = api(f"/api/record/{rid}/time", "PUT", {"punchTime": f"{date} 08:55:00"}, token=manager)
        check("MANAGER 改时间被拒(403)", r.get("code") == 403, r)
        st, r = api(f"/api/record/{rid}/time", "PUT", {"punchTime": f"{date} 08:55:00"}, token=viewer)
        check("VIEWER 改时间被拒(403)", r.get("code") == 403, r)

        st, r = api(f"/api/record/{rid}/time", "PUT", {"punchTime": "2099-01-01 08:00:00"}, token=admin)
        check("未来时间被拒(400)", r.get("code") == 400, r)
        st, r = api(f"/api/record/{rid}/time", "PUT", {"punchTime": t_other}, token=admin)
        check("改成该人已有打卡时间被拒(400)", r.get("code") == 400, r)
        st, r = api("/api/record/99999999/time", "PUT", {"punchTime": f"{date} 08:50:00"}, token=admin)
        check("不存在的记录被拒(400)", r.get("code") == 400, r)
        st, r = api(f"/api/record/{rid}/time", "PUT", {"punchTime": "not-a-time"}, token=admin)
        check("非法时间格式被拒(400)", r.get("code") == 400, r)
    finally:
        exec_sql("DELETE FROM att_record WHERE att_number=?", (att,))
        if pid:
            api(f"/api/person/{pid}", "DELETE", token=admin)


def group_punch_time_switch(admin, manager, viewer):
    """[M1b] 打卡时刻按需查看开关（att_config 键 record.punch.time.visible，默认关闭）。

    口径（用户拍板）：
      * 批量接口（记录列表 / 按天视图 / 统计点 / 导出）对非超管恒定不下发精确时刻，不随开关放开；
      * 开关只放开「考勤管理员（MANAGER）逐条点击查看单条时刻」，VIEWER 与 EMPLOYEE 恒定被拒；
      * 每次查看写操作审计 RECORD_TIME_VIEW，且审计不记时刻本身；
      * /api/record/byDate 非超管 punchTime 必须为 null（既有防御缺口封堵）。
    本组结尾（含异常）无条件把开关恢复为关闭，避免污染其它分组。
    """
    print("\n[M1b] 打卡时刻按需查看开关（superadmin 可控）")
    check("考勤管理员可登录（供后续断言）", manager is not None)
    date = "2026-12-09"
    att = "PT" + str(int(time.time()))[-6:]
    pid = None
    try:
        initial = q1("SELECT v FROM att_config WHERE k='record.punch.time.visible'")
        check("开关初始为关闭（默认种子 0）", initial == "0", initial)
        if initial != "0":
            api("/api/config/system", "PUT", {"systemName": "考勤系统", "punchTimeVisible": "false"},
                token=admin)

        st, r = api("/api/person", "POST",
                    {"name": "时刻查看回归", "attNumber": att, "department": "测试部"}, token=admin)
        check("创建时刻查看测试人员", r.get("code") == 200, r)
        pid = q1("SELECT id FROM att_person WHERE att_number=?", (att,))
        exec_sql("INSERT INTO att_record(person_id,person_name,att_number,department,punch_time,punch_type,source) "
                 "VALUES (?,?,?,?,?,'MORNING_IN','DEVICE')",
                 (pid, "时刻查看回归", att, "测试部", f"{date} 09:30:00"))
        rid = q1("SELECT id FROM att_record WHERE att_number=? AND punch_time=?", (att, f"{date} 09:30:00"))
        check("测试打卡记录已入库", rid is not None, rid)

        # ---- 默认关闭：MANAGER 列表/按天/单点都拿不到时刻 ----
        st, r = api(f"/api/record/page?attNumber={att}&startDate={date}&endDate={date}&size=20", token=manager)
        recs = (r.get("data") or {}).get("records") or []
        check("默认关：MANAGER 逐条列表不下发 punchTime",
              bool(recs) and all(x.get("punchTime") is None for x in recs), recs[:1])
        st, r = api(f"/api/record/page?attNumber={att}&startDate={date}&endDate={date}&size=20&groupByDay=true",
                    token=manager)
        grecs = (r.get("data") or {}).get("records") or []
        gtimes = [p.get("time") for x in grecs for p in (x.get("punches") or [])]
        check("默认关：MANAGER 按天视图每条打卡不下发时刻",
              bool(gtimes) and all(t is None for t in gtimes), gtimes)
        gpts = [p.get("punchTime") for x in grecs for p in (x.get("points") or [])]
        check("默认关：MANAGER 统计点不含时刻", all(t is None for t in gpts), gpts)

        st, r = api(f"/api/record/punchTime?id={rid}", token=manager)
        check("默认关：MANAGER 单点查看被拒(403)",
              st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")

        # ---- 既有防御缺口封堵：/api/record/byDate 非超管 punchTime 必须为空 ----
        st, r = api(f"/api/record/byDate?date={date}", token=viewer)
        rows = [x for x in (r.get("data") or []) if x.get("attNumber") == att]
        check("byDate 非超管 punchTime 为 null",
              bool(rows) and all(x.get("punchTime") is None for x in rows), rows[:1])
        st, r = api(f"/api/record/byDate?date={date}", token=admin)
        arows = [x for x in (r.get("data") or []) if x.get("attNumber") == att]
        check("byDate 超管仍可见 punchTime",
              bool(arows) and all(x.get("punchTime") for x in arows), arows[:1])

        # ---- 开启开关：仅 ADMIN 可改，审计记旧值→新值 ----
        st, r = api("/api/config/system", "PUT", {"systemName": "考勤系统", "punchTimeVisible": "true"},
                    token=admin)
        check("ADMIN 开启打卡时刻开关",
              st == 200 and r.get("code") == 200
              and (r.get("data") or {}).get("punchTimeVisible") is True, r)
        check("开关落库为 1",
              q1("SELECT v FROM att_config WHERE k='record.punch.time.visible'") == "1",
              q1("SELECT v FROM att_config WHERE k='record.punch.time.visible'"))
        st, r = api("/api/config/system", "PUT", {"systemName": "考勤系统", "punchTimeVisible": "true"},
                    token=manager)
        check("MANAGER 改开关被拒(403)", st == 403 or r.get("code") == 403,
              f"status={st} code={r.get('code')}")
        st, r = api("/api/config/system", token=admin)
        check("GET /api/config/system 透出 punchTimeVisible",
              (r.get("data") or {}).get("punchTimeVisible") is True, r)
        st, r = api("/api/oplog/page?action=SYSTEM_CONFIG&size=10", token=admin)
        switch_logs = (r.get("data") or {}).get("records") or []
        check("开关审计记「旧值→新值」",
              any("打卡时刻按需查看:关→开" in str(x.get("detail") or "") for x in switch_logs),
              switch_logs[:2])

        # ---- 开启后：MANAGER 单点可拿到该条时刻，VIEWER 仍被拒 ----
        st, r = api(f"/api/record/punchTime?id={rid}", token=manager)
        d = r.get("data") or {}
        check("开启后 MANAGER 单点拿到该条时刻",
              r.get("code") == 200 and "09:30:00" in str(d.get("punchTime")), r)
        check("单点接口只回时刻与最小定位字段",
              set(d.keys()) <= {"id", "day", "punchType", "punchTime"}, sorted(d.keys()))
        st, r = api(f"/api/record/punchTime?id={rid}", token=viewer)
        check("VIEWER 单点恒定被拒(403)（开关开启也不放行）",
              st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")
        st, r = api("/api/record/punchTime?id=99999999", token=manager)
        check("不存在的记录单点返回 404", r.get("code") == 404 or st == 404,
              f"status={st} code={r.get('code')}")

        st, r = api("/api/oplog/page?action=RECORD_TIME_VIEW&size=10", token=admin)
        view_logs = (r.get("data") or {}).get("records") or []
        check("单点查看留痕 RECORD_TIME_VIEW",
              any(str(x.get("target") or "") == att for x in view_logs), view_logs[:2])
        check("查看审计不记时刻本身（防绕开开关）",
              all("09:30" not in str(x.get("detail") or "") for x in view_logs), view_logs[:2])

        # ---- 开关不放开批量：开启后列表 / 按天 / 导出仍无时刻 ----
        st, r = api(f"/api/record/page?attNumber={att}&startDate={date}&endDate={date}&size=20", token=manager)
        recs = (r.get("data") or {}).get("records") or []
        check("开启后 MANAGER 逐条列表仍不下发 punchTime",
              bool(recs) and all(x.get("punchTime") is None for x in recs), recs[:1])
        st, r = api(f"/api/record/page?attNumber={att}&startDate={date}&endDate={date}&size=20&groupByDay=true",
                    token=manager)
        grecs = (r.get("data") or {}).get("records") or []
        gtimes = [p.get("time") for x in grecs for p in (x.get("punches") or [])]
        check("开启后 MANAGER 按天视图仍不下发时刻",
              bool(gtimes) and all(t is None for t in gtimes), gtimes)

        st, body = api(f"/api/export/record?attNumber={att}", token=manager, raw=True)
        mtext = " ".join(xlsx_text(body))
        check("开启后 MANAGER 导出仍不含精确时刻",
              st == 200 and body[:2] == b"PK" and "09:30" not in mtext, mtext[:200])
        st, body = api(f"/api/export/record?attNumber={att}", token=admin, raw=True)
        atext = " ".join(xlsx_text(body))
        check("导出时刻仍仅超管可见（ADMIN 导出含时刻）", "09:30" in atext, atext[:200])

        # ---- 关闭后立即失效（实时读库，无进程内缓存） ----
        st, r = api("/api/config/system", "PUT", {"systemName": "考勤系统", "punchTimeVisible": "false"},
                    token=admin)
        check("ADMIN 关闭开关",
              r.get("code") == 200 and (r.get("data") or {}).get("punchTimeVisible") is False, r)
        st, r = api(f"/api/record/punchTime?id={rid}", token=manager)
        check("关闭后 MANAGER 单点立即被拒(403)",
              st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")
    finally:
        api("/api/config/system", "PUT", {"systemName": "考勤系统", "punchTimeVisible": "false"},
            token=admin)
        exec_sql("DELETE FROM att_record WHERE att_number=?", (att,))
        if pid:
            api(f"/api/person/{pid}", "DELETE", token=admin)
        check("本组结束开关已恢复为关闭",
              q1("SELECT v FROM att_config WHERE k='record.punch.time.visible'") == "0",
              q1("SELECT v FROM att_config WHERE k='record.punch.time.visible'"))


def group_rule_smart(admin, manager):
    print("\n[M2] 规则智能化：多值范围 / 覆盖统计 / 影响面 / 生效日期 / 删除保护")
    import datetime
    ts = int(time.time())

    # ---- 1) 覆盖概览 ----
    st, r = api("/api/rule/overview", token=admin)
    ov = r.get("data") or {}
    check("覆盖概览接口可用", st == 200 and ov.get("totalPersons", 0) > 0, r)
    check("全员有全局规则兜底（未覆盖=0）", ov.get("uncoveredCount") == 0, ov.get("uncoveredCount"))
    gl = q1("SELECT id FROM att_rule WHERE scope_type='GLOBAL' AND deleted=0 AND enabled=1 "
            "ORDER BY id LIMIT 1")
    st, r = api(f"/api/rule/{gl}/coverage", token=admin)
    cov = r.get("data") or {}
    check("全局规则覆盖人数 = 在职人数", cov.get("effectiveCount") == ov.get("totalPersons"),
          f"{cov.get('effectiveCount')} vs {ov.get('totalPersons')}")
    check("覆盖明细带姓名与部门", bool(cov.get("persons")) and cov["persons"][0].get("personName"),
          (cov.get("persons") or [])[:1])

    # ---- 2) 范围选择器 ----
    st, r = api("/api/rule/scope/persons?keyword=%E5%BC%A0", token=admin)
    check("范围人员搜索可用", st == 200 and isinstance(r.get("data"), list), r)
    ppl = qall("SELECT att_number FROM att_person WHERE deleted=0 AND status=1 ORDER BY id LIMIT 2")
    nums = [p["att_number"] for p in ppl]
    st, r = api("/api/rule/scope/persons?attNumbers=" + ",".join(nums), token=admin)
    check("按考勤号回显人员", st == 200 and len(r.get("data") or []) == len(nums), r)

    # ---- 3) 多值范围 + 去重规整 ----
    if len(nums) >= 2:
        st, r = api("/api/rule", method="POST", token=admin, body={
            "rule": {"ruleName": "M2多值规则", "scopeType": "PERSON",
                     "scopeValue": nums[0] + "," + nums[1] + "," + nums[0], "enabled": 1},
            "periods": [{"periodName": "上午", "inStart": "08:00:00", "inEnd": "09:00:00", "noJudge": 0}]
        })
        check("PERSON 多值规则保存成功", st == 200 and r.get("code") == 200, r)
        rid = q1("SELECT id FROM att_rule WHERE rule_name='M2多值规则' ORDER BY id DESC LIMIT 1")
        sv = q1("SELECT scope_value FROM att_rule WHERE id=?", (rid,))
        check("重复项被去重并规整为逗号分隔", sv == ",".join(nums), sv)
        st, r = api(f"/api/rule/{rid}/coverage", token=admin)
        check("多值规则覆盖 2 人", (r.get("data") or {}).get("effectiveCount") == 2, r.get("data"))
        api(f"/api/rule/{rid}/enabled?enabled=false", "PUT", token=admin)
    else:
        check("PERSON 多值规则（数据不足，跳过）", True)

    # ---- 4) 生效日期：未来生效不影响历史 ----
    future = (datetime.date.today() + datetime.timedelta(days=30)).isoformat()
    st, r = api("/api/rule", method="POST", token=admin, body={
        "rule": {"ruleName": "M2未来生效", "scopeType": "PERSON", "scopeValue": nums[0],
                 "enabled": 1, "effectiveFrom": future},
        "periods": [{"periodName": "上午", "inStart": "11:00:00", "inEnd": "11:05:00", "noJudge": 0}]
    })
    check("带生效日期的规则保存成功", st == 200 and r.get("code") == 200, r)
    rid2 = q1("SELECT id FROM att_rule WHERE rule_name='M2未来生效' ORDER BY id DESC LIMIT 1")
    st, r = api(f"/api/rule/{rid2}/coverage", token=admin)
    check("未来生效规则当前覆盖为 0（今天尚未生效）",
          (r.get("data") or {}).get("effectiveCount") == 0, r.get("data"))
    st, r = api("/api/rule/impact", "POST", token=admin, body={
        "rule": {"id": rid2, "ruleName": "M2未来生效", "scopeType": "PERSON", "scopeValue": nums[0],
                 "enabled": 1, "effectiveFrom": future},
        "periods": [{"periodName": "上午", "inStart": "11:00:00", "inEnd": "11:05:00", "noJudge": 0}]
    })
    imp = r.get("data") or {}
    check("影响面返回目标人数", imp.get("targetCount") == 1, imp.get("targetCount"))
    check("未来生效规则不篡改历史（0 变化）", imp.get("changedPoints") == 0, imp.get("changedPoints"))

    st, r = api("/api/rule", method="POST", token=admin, body={
        "rule": {"ruleName": "M2日期非法", "scopeType": "PERSON", "scopeValue": nums[0],
                 "enabled": 1, "effectiveFrom": "2026-12-31", "effectiveTo": "2026-01-01"},
        "periods": [{"periodName": "上午", "inStart": "08:00:00", "inEnd": "09:00:00", "noJudge": 0}]
    })
    check("生效结束早于开始被拒(400)", r.get("code") == 400, r)

    # ---- 5) 删除/停用保护 ----
    st, r = api(f"/api/rule/{gl}", method="DELETE", token=admin)
    check("删除唯一全局规则被拒", r.get("code") == 400 and "唯一" in (r.get("msg") or ""), r)
    st, r = api(f"/api/rule/{gl}/enabled?enabled=false", "PUT", token=admin)
    check("停用唯一全局规则被拒", r.get("code") == 400, r)
    st, r = api("/api/rule/impact", "POST", token=admin, body={
        "rule": {"ruleName": "M2影响面", "scopeType": "GLOBAL", "enabled": 1},
        "periods": [{"periodName": "上午", "inStart": "07:00:00", "inEnd": "09:30:00", "noJudge": 0}]
    })
    check("全局规则影响面可计算（人数>0）", st == 200 and (r.get("data") or {}).get("targetCount", 0) > 0, r)

    # ---- 6) 部门改名联动 ----
    # 毫秒 + 随机后缀：连跑回归/门禁同一秒内不会撞上上一次残留的同名测试部门
    dept_uniq = f"{int(time.time() * 1000) % 100000000}{random.randint(10, 99)}"
    dn1, dn2 = f"M2部门{dept_uniq}A", f"M2部门{dept_uniq}B"
    st, r = api("/api/department", method="POST", body={"name": dn1, "sort": 0}, token=admin)
    check("创建测试部门", r.get("code") == 200, r)
    did = q1("SELECT id FROM att_department WHERE name=?", (dn1,))
    api("/api/rule", method="POST", token=admin, body={
        "rule": {"ruleName": "M2部门规则", "scopeType": "DEPT", "scopeValue": dn1, "enabled": 1},
        "periods": [{"periodName": "上午", "inStart": "08:00:00", "inEnd": "09:00:00", "noJudge": 0}]
    })
    rid3 = q1("SELECT id FROM att_rule WHERE rule_name='M2部门规则' ORDER BY id DESC LIMIT 1")
    st, r = api("/api/department", method="POST", body={"id": did, "name": dn2, "sort": 0}, token=admin)
    check("部门改名成功", r.get("code") == 200, r)
    check("部门改名后规则范围同步", q1("SELECT scope_value FROM att_rule WHERE id=?", (rid3,)) == dn2,
          q1("SELECT scope_value FROM att_rule WHERE id=?", (rid3,)))
    st, r = api(f"/api/department/{did}", method="DELETE", token=admin)
    check("删除被规则独占引用的部门被拒", r.get("code") == 400, r)

    # ---- 7) 迟到分钟数 ----
    # 用「已过去的最近工作日」而不是写死今天：早上跑回归时 09:40 还没到，会被系统正确拒收
    today = recent_workday("09:40:00")
    att = f"M2L{ts % 100000}"
    st, r = api("/api/record/webhook", "POST",
                {"attNumber": att, "name": "迟到分钟回归", "punchTime": today + " 09:40:00"})
    check("上报迟到打卡", r.get("code") == 200, r)
    st, r = api("/api/record/webhook", "POST",
                {"attNumber": att + "I", "name": "ISO格式回归", "punchTime": today + "T09:41:00"})
    check("ISO 8601 时间(T 分隔)也能接入", r.get("code") == 200, r)
    st, r = api(f"/api/daily/byDate?date={today}", token=admin)
    row = next((x for x in (r.get("data") or []) if x.get("attNumber") == att), None)
    check("日内判定为迟到", bool(row) and (row.get("lateCount") or 0) >= 1, row)
    check("迟到分钟数 > 0", bool(row) and (row.get("lateMinutes") or 0) > 0,
          row.get("lateMinutes") if row else None)
    check("日汇总带适用规则名", bool(row) and row.get("ruleName"), row.get("ruleName") if row else None)

    # ---- 8) 规则编辑 null 清空 + 重叠校验（12-14 审计回归）----
    # P2-1: 生效日期清空必须真正写入 null（updateById 默认跳过 null 会静默失效）
    st, r = api("/api/rule", method="POST", token=admin, body={
        "rule": {"ruleName": "M2日期清空", "scopeType": "GLOBAL", "enabled": 0,
                 "effectiveFrom": "2026-01-01", "effectiveTo": "2026-12-31"},
        "periods": [{"periodName": "上午", "inStart": "08:00:00", "inEnd": "09:00:00", "noJudge": 0}]
    })
    check("M2日期清空规则创建", st == 200 and r.get("code") == 200, r)
    rc = q1("SELECT id FROM att_rule WHERE rule_name='M2日期清空' ORDER BY id DESC LIMIT 1")
    st, r = api("/api/rule", method="POST", token=admin, body={
        "rule": {"id": rc, "ruleName": "M2日期清空", "scopeType": "GLOBAL", "enabled": 0,
                 "effectiveFrom": None, "effectiveTo": None},
        "periods": [{"periodName": "上午", "inStart": "08:00:00", "inEnd": "09:00:00", "noJudge": 0}]
    })
    check("M2清空生效日期保存返回 200", r.get("code") == 200, r)
    check("★ 生效日期确实清空(null 写入生效)",
          q1("SELECT effective_from FROM att_rule WHERE id=?", (rc,)) is None
          and q1("SELECT effective_to FROM att_rule WHERE id=?", (rc,)) is None,
          (q1("SELECT effective_from FROM att_rule WHERE id=?", (rc,)),
           q1("SELECT effective_to FROM att_rule WHERE id=?", (rc,))))
    # P2-2: DEPT 改 GLOBAL 后 scopeValue 必须清空
    st, r = api("/api/rule", method="POST", token=admin, body={
        "rule": {"ruleName": "M2范围清空", "scopeType": "DEPT", "scopeValue": dn2, "enabled": 0},
        "periods": [{"periodName": "上午", "inStart": "08:00:00", "inEnd": "09:00:00", "noJudge": 0}]
    })
    rs = q1("SELECT id FROM att_rule WHERE rule_name='M2范围清空' ORDER BY id DESC LIMIT 1")
    st, r = api("/api/rule", method="POST", token=admin, body={
        "rule": {"id": rs, "ruleName": "M2范围清空", "scopeType": "GLOBAL", "scopeValue": None, "enabled": 0},
        "periods": [{"periodName": "上午", "inStart": "08:00:00", "inEnd": "09:00:00", "noJudge": 0}]
    })
    check("★ DEPT 改 GLOBAL 后 scopeValue 清空",
          q1("SELECT scope_value FROM att_rule WHERE id=?", (rs,)) is None,
          q1("SELECT scope_value FROM att_rule WHERE id=?", (rs,)))
    # P2-3: 后段只配签退窗时，与重叠签退窗必须被拒
    st, r = api("/api/rule", method="POST", token=admin, body={
        "rule": {"ruleName": "M2重叠拒绝", "scopeType": "GLOBAL", "enabled": 0},
        "periods": [
            {"periodName": "上午", "inStart": "08:00:00", "inEnd": "09:00:00",
             "outStart": "11:30:00", "outEnd": "12:00:00", "noJudge": 0},
            {"periodName": "下午", "outStart": "11:00:00", "outEnd": "18:00:00", "noJudge": 0}
        ]
    })
    check("★ 后段仅签退窗的重叠配置被拒(400)", r.get("code") == 400 and "重叠" in (r.get("msg") or ""), r)

    # ---- 清理 ----
    for name in ("M2多值规则", "M2未来生效", "M2部门规则", "M2日期清空", "M2范围清空", "M2重叠拒绝"):
        api(f"/api/rule/{q1('SELECT id FROM att_rule WHERE rule_name=? ORDER BY id DESC LIMIT 1', (name,))}",
            method="DELETE", token=admin)
    api(f"/api/department/{did}", method="DELETE", token=admin)


def upload_to(path, token, filepath):
    """通用 multipart 上传（人员花名册导入等）"""
    out = subprocess.run(
        ["curl", "-s", "--noproxy", "*", "-X", "POST", BASE + path,
         "-H", "Authorization: Bearer " + token, "-F", "file=@" + filepath],
        capture_output=True, text=True, timeout=180)
    try:
        return json.loads(out.stdout)
    except Exception:
        return {"_raw": out.stdout[:300], "_err": out.stderr[:200]}


def recent_workday(hhmm="09:40:00"):
    """
    选一个「该时刻确实已经过去」的工作日，用于构造迟到打卡。

    原来直接写 date.today() + 固定的 09:40：在 00:00–09:40 之间运行，09:40 属于未来时刻，
    系统会正确拒收（「打卡时间在未来」），连带 3 项断言一起失败 —— 是测试的脆弱性，不是系统缺陷。
    同时跳过周末与法定休息日：休息日不计应出勤，日汇总里不会出现该行，后面「判为迟到」同样会失败。
    """
    import datetime
    now = datetime.datetime.now()
    hh, mm = [int(x) for x in hhmm.split(":")[:2]]
    d = now.date()
    if (now.hour, now.minute) < (hh, mm):
        d -= datetime.timedelta(days=1)  # 今天该时刻还没到，退回昨天
    for _ in range(14):
        rest = q1("SELECT COUNT(*) FROM att_holiday WHERE date=? AND type<>'WORK'", (d.isoformat(),)) > 0
        if d.weekday() < 5 and not rest:
            return d.isoformat()
        d -= datetime.timedelta(days=1)  # 回退后时刻必然已过去，不必再审时刻
    return d.isoformat()


def group_person_admin(admin, viewer, manager):
    print("\n[M3] 人员批量导入 / 花名册导出 / 改号联动 / 重置密码 / 审计增强")
    import datetime
    import tempfile
    ts = int(time.time())
    tag = ts % 1000000  # 6 位唯一后缀，避免 4 位后缀在基线库中碰撞
    tmpdir = tempfile.mkdtemp(prefix="attimp")
    today = datetime.date.today().isoformat()

    # ---------- 人员批量导入 ----------
    newdept = f"M3部门{tag}"
    p1 = os.path.join(tmpdir, "roster.csv")
    csv(p1, "姓名,考勤号,部门,入职日期\n"
           f"M3甲,M3{tag}A,办公室,2024-03-01\n"
           f"M3乙,M3{tag}B,办公室,2023-07-15\n"
           f"M3丙,M3{tag}C,{newdept},\n")
    r = upload_to("/api/person/import", admin, p1)
    d = r.get("data") or {}
    check("花名册导入 3 人", r.get("code") == 200 and d.get("importedRows") == 3, r)
    check("导入时自动建档缺失部门", newdept in (d.get("createdDepartments") or []), d.get("createdDepartments"))
    check("导入后部门表存在该部门",
          q1("SELECT COUNT(*) FROM att_department WHERE name=?", (newdept,)) == 1)
    check("导入人员可按考勤号查到",
          q1("SELECT COUNT(*) FROM att_person WHERE att_number=?", (f"M3{tag}A",)) == 1)
    check("导入写入入职日期",
          q1("SELECT hire_date FROM att_person WHERE att_number=?", (f"M3{tag}A",)) == "2024-03-01")

    # 重复导入：考勤号已存在，全部跳过并给出原因
    r2 = upload_to("/api/person/import", admin, p1)
    d2 = r2.get("data") or {}
    check("重复导入全部跳过", r2.get("code") == 200 and d2.get("importedRows") == 0
          and d2.get("skippedRows") == 3, d2)
    check("跳过原因指明考勤号已占用",
          bool(d2.get("errors")) and "已被" in d2["errors"][0].get("reason", ""),
          (d2.get("errors") or [{}])[0].get("reason"))

    # 文件内考勤号重复：只进第一行
    p2 = os.path.join(tmpdir, "dup.csv")
    sufix = f"M3{tag}D"
    csv(p2, f"姓名,考勤号\nM3丁,{sufix}\nM3戊,{sufix}\n")
    r3 = upload_to("/api/person/import", admin, p2)
    d3 = r3.get("data") or {}
    check("文件内考勤号重复只导 1 行", d3.get("importedRows") == 1 and d3.get("skippedRows") == 1, d3)
    check("重复行给出原因",
          bool(d3.get("errors")) and "重复" in d3["errors"][0].get("reason", ""),
          (d3.get("errors") or [{}])[0].get("reason"))

    # 表头缺考勤号 → 明确拒绝
    p3 = os.path.join(tmpdir, "bad.csv")
    csv(p3, "姓名,部门\nM3己,办公室\n")
    r4 = upload_to("/api/person/import", admin, p3)
    check("表头缺考勤号被拒绝(400)", r4.get("code") == 400 and "考勤号" in (r4.get("msg") or ""), r4)

    # 无权限账号不能导入
    r5 = upload_to("/api/person/import", viewer, p1)
    check("查看员导入人员被拒(403)", r5.get("code") == 403, r5)

    # ---------- 花名册导出 ----------
    st, raw = api("/api/export/person", raw=True, token=admin)
    check("管理员导出花名册(200+xlsx)", st == 200 and len(raw) > 3000
          and raw[:2] == b"PK", f"status={st} bytes={len(raw)}")
    # 查看员模板含 person.view，花名册属只读数据，导出应放行
    st, raw = api("/api/export/person", raw=True, token=viewer)
    check("查看员可导出花名册(200+xlsx)", st == 200 and raw[:2] == b"PK",
          f"status={st} bytes={len(raw)}")

    # ---------- 改考勤号联动 ----------
    old_att = f"M3L{tag}"
    new_att = f"M3N{tag}"
    st, r = api("/api/person", "POST", {"name": "M3改号员", "attNumber": old_att, "department": "办公室"}, token=admin)
    check("创建改号测试人员", st == 200 and r.get("code") == 200, r)
    pid = q1("SELECT id FROM att_person WHERE att_number=?", (old_att,))
    # 造打卡要用「已经过去的」工作日：早上 09:40 之前跑时，today+09:40 是未来时刻会被正确拒收
    punch_day = recent_workday("09:40:00")
    st, r = api("/api/record/webhook", "POST",
                {"attNumber": old_att, "name": "M3改号员", "punchTime": punch_day + " 09:40:00"})
    check("为改号人员造一条打卡", r.get("code") == 200, r)
    st, r = api("/api/whitelist", "POST", {"attNumber": old_att, "coverPeriod": "ALL", "enabled": 1}, token=admin)
    check("为改号人员建白名单", st == 200 and r.get("code") == 200, r)
    uname = f"m3user{tag}"
    st, r = api("/api/user", "POST",
                {"username": uname, "password": "m3pass123", "role": "EMPLOYEE",
                 "displayName": "M3改号员", "attNumber": old_att, "enabled": 1}, token=admin)
    check("为改号人员建登录账号", st == 200 and r.get("code") == 200, r)

    st, r = api("/api/person", "PUT",
                {"id": pid, "name": "M3改号员", "attNumber": new_att}, token=admin)
    d = r.get("data") or {}
    check("改考勤号返回迁移摘要", r.get("code") == 200 and d.get("changed") is True, r)
    check("打卡记录已迁移到新号",
          q1("SELECT COUNT(*) FROM att_record WHERE att_number=?", (new_att,)) >= 1
          and q1("SELECT COUNT(*) FROM att_record WHERE att_number=?", (old_att,)) == 0,
          d.get("records"))
    check("白名单已迁移到新号",
          q1("SELECT COUNT(*) FROM att_whitelist WHERE att_number=?", (new_att,)) >= 1
          and q1("SELECT COUNT(*) FROM att_whitelist WHERE att_number=?", (old_att,)) == 0,
          d.get("whitelist"))
    check("账号绑定已迁移到新号",
          q1("SELECT COUNT(*) FROM att_user WHERE att_number=?", (new_att,)) >= 1
          and q1("SELECT COUNT(*) FROM att_user WHERE att_number=?", (old_att,)) == 0,
          d.get("users"))
    check("改号写入审计 PERSON_ATT_NO_CHANGE",
          q1("SELECT COUNT(*) FROM att_op_log WHERE action='PERSON_ATT_NO_CHANGE' "
             "AND target LIKE ?", (f"%{old_att}%",)) >= 1)

    # 改成已被占用的人工号 → 拒绝
    st, r = api("/api/person", "PUT",
                {"id": pid, "name": "M3改号员", "attNumber": f"M3{tag}A"}, token=admin)
    check("改成已占用考勤号被拒", r.get("code") == 400, r)

    # 目标号在历史记录里已有孤儿数据 → 预检拒绝（防唯一索引冲突）
    orphan = f"M3O{tag}"
    exec_sql("INSERT INTO att_record (att_number, person_name, punch_time, source, create_time) "
             "VALUES (?,?,?,?,?)", (orphan, "孤儿", today + " 08:30:00", "DEVICE",
                                    today + " 08:31:00"))
    st, r = api("/api/person", "PUT",
                {"id": pid, "name": "M3改号员", "attNumber": orphan}, token=admin)
    check("目标号有历史记录时拒绝迁移(400)", r.get("code") == 400
          and "已有" in (r.get("msg") or ""), r)
    exec_sql("DELETE FROM att_record WHERE att_number=?", (orphan,))

    # ---------- 管理员重置密码 ----------
    st, r = api(f"/api/user/{q1('SELECT id FROM att_user WHERE username=?', (uname,))}/resetPassword",
                "PUT", {}, token=admin)
    d = r.get("data") or {}
    newpwd = d.get("password") or ""
    check("重置密码返回 8 位随机口令", r.get("code") == 200 and len(newpwd) == 8
          and d.get("generated") is True, d)
    check("重置后可用新密码登录", login(uname, newpwd) is not None)
    check("重置后旧密码失效", login(uname, "m3pass123") is None)
    check("重置密码写入审计",
          q1("SELECT COUNT(*) FROM att_op_log WHERE action='USER_RESET_PWD' AND target=?", (uname,)) >= 1)

    # 非超管不能重置超管
    st, r = api(f"/api/user/{q1('SELECT id FROM att_user WHERE role=? LIMIT 1', ('ADMIN',))}/resetPassword",
                "PUT", {}, token=manager)
    check("考勤管理员重置超管密码被拒(403)", r.get("code") == 403, r)
    # 长度不足拒绝
    st, r = api(f"/api/user/{q1('SELECT id FROM att_user WHERE username=?', (uname,))}/resetPassword",
                "PUT", {"password": "abc"}, token=admin)
    check("重置为过短密码被拒(400)", r.get("code") == 400, r)

    # ---------- 审计增强 ----------
    st, r = api(f"/api/oplog/page?startDate={today}&endDate={today}&size=5", token=admin)
    check("审计按日期区间查询可用", r.get("code") == 200 and (r.get("data") or {}).get("total", 0) >= 1,
          (r.get("data") or {}).get("total"))
    st, r = api("/api/oplog/page?startDate=2000-01-01&endDate=2000-01-02", token=admin)
    check("区间外查询返回 0 条", r.get("code") == 200 and (r.get("data") or {}).get("total") == 0,
          (r.get("data") or {}).get("total"))
    st, r = api(f"/api/oplog/page?username=admin&size=3", token=admin)
    check("审计按操作人筛选可用", r.get("code") == 200, r)
    st, raw = api(f"/api/oplog/export?startDate={today}&endDate={today}", raw=True, token=admin)
    check("审计导出 Excel(200+PK)", st == 200 and len(raw) > 3000 and raw[:2] == b"PK",
          f"status={st} bytes={len(raw)}")
    st, raw = api(f"/api/oplog/export?startDate=2000-01-01&endDate=2000-01-02", raw=True, token=admin)
    check("空区间导出不报错", st == 200, f"status={st}")

    # 休息日增删必须有审计（配置类高影响操作）
    # 动态挑选一个未来空闲工作日，避免固定 today+N 撞上内置节假日（如 2027 春节）
    hd = None
    for delta in range(40, 160):
        cand = datetime.date.today() + datetime.timedelta(days=delta)
        if cand.weekday() >= 5:
            continue
        if q1("SELECT COUNT(*) FROM att_holiday WHERE date=?", (cand.isoformat(),)) == 0:
            hd = cand.isoformat()
            break
    assert hd, "未找到可用于回归的空闲工作日"
    st, r = api("/api/holiday", "POST", {"date": hd, "type": "REST", "remark": "M3回归休息日"}, token=admin)
    check("新增休息日成功", r.get("code") == 200, r)
    check("新增休息日写入审计",
          q1("SELECT COUNT(*) FROM att_op_log WHERE action='HOLIDAY_CREATE' AND target=?", (hd,)) == 1)
    hid = q1("SELECT id FROM att_holiday WHERE date=?", (hd,))
    st, r = api(f"/api/holiday/{hid}", method="DELETE", token=admin)
    check("删除休息日成功", r.get("code") == 200, r)
    check("删除休息日写入审计",
          q1("SELECT COUNT(*) FROM att_op_log WHERE action='HOLIDAY_DELETE' AND target=?", (hd,)) == 1)

    # ---------- 部门汇总报表 ----------
    s = (datetime.date.today() - datetime.timedelta(days=6)).isoformat()
    st, r = api(f"/api/daily/summary/dept?startDate={s}&endDate={today}", token=admin)
    rows = r.get("data") or []
    check("部门汇总接口返回列表", r.get("code") == 200 and isinstance(rows, list) and len(rows) >= 1,
          len(rows) if isinstance(rows, list) else r)
    check("部门汇总含出勤率与人数",
          bool(rows) and all(k in rows[0] for k in ("department", "total", "attendanceRate", "missing")),
          rows[0] if rows else None)

    # ---------- 最后打卡口径：白名单人员取最后一次自动生成时间 ----------
    wl_att, nr_att = f"M3W{tag}", f"M3R{tag}"
    for att, nm in ((wl_att, "M3白名单"), (nr_att, "M3普通")):
        api("/api/person", "POST", {"name": nm, "attNumber": att, "department": "办公室", "status": 1}, token=admin)
    wl_pid = q1("SELECT id FROM att_person WHERE att_number=?", (wl_att,))
    exec_sql("INSERT INTO att_whitelist(person_id,person_name,att_number,cover_period,enabled) "
             "VALUES(?,?,?,'ALL',1)", (wl_pid, "M3白名单", wl_att))
    exec_sql("INSERT INTO att_record(person_name,att_number,department,punch_time,punch_type,source) "
             "VALUES('M3白名单',?,'办公室','2026-12-01 08:30:00','MORNING_IN','DEVICE')", (wl_att,))
    exec_sql("INSERT INTO att_record(person_name,att_number,department,punch_time,punch_type,source) "
             "VALUES('M3白名单',?,'办公室','2026-12-24 17:01:00','AFTERNOON_OUT','EXEMPT')", (wl_att,))
    exec_sql("INSERT INTO att_record(person_name,att_number,department,punch_time,punch_type,source) "
             "VALUES('M3普通',?,'办公室','2026-12-20 08:30:00','MORNING_IN','DEVICE')", (nr_att,))
    exec_sql("INSERT INTO att_record(person_name,att_number,department,punch_time,punch_type,source) "
             "VALUES('M3普通',?,'办公室','2026-12-24 17:02:00','AFTERNOON_OUT','EXEMPT')", (nr_att,))
    st, r = api(f"/api/person/page?keyword={wl_att}&size=5", token=admin)
    wl_row = next((x for x in ((r.get("data") or {}).get("records") or [])
                   if x.get("attNumber") == wl_att), {})
    st, r = api(f"/api/person/page?keyword={nr_att}&size=5", token=admin)
    nr_row = next((x for x in ((r.get("data") or {}).get("records") or [])
                   if x.get("attNumber") == nr_att), {})
    check("白名单人员最后打卡取最后一次自动生成时间",
          str(wl_row.get("lastPunchTime") or "").startswith("2026-12-24 17:01"), wl_row.get("lastPunchTime"))
    check("非白名单人员最后打卡仍排除 EXEMPT 自动卡",
          str(nr_row.get("lastPunchTime") or "").startswith("2026-12-20 08:30"), nr_row.get("lastPunchTime"))
    # 停用白名单：自动卡不再计入「最后一次打卡」，回退到最后一次真实打卡
    wl_id = q1("SELECT id FROM att_whitelist WHERE att_number=?", (wl_att,))
    st, r = api(f"/api/whitelist/{wl_id}/enabled?enabled=0", "PUT", token=admin)
    st, r = api(f"/api/person/page?keyword={wl_att}&size=5", token=admin)
    wl_row_off = next((x for x in ((r.get("data") or {}).get("records") or [])
                       if x.get("attNumber") == wl_att), {})
    check("白名单停用后最后打卡恢复真实打卡",
          str(wl_row_off.get("lastPunchTime") or "").startswith("2026-12-01 08:30"),
          wl_row_off.get("lastPunchTime"))

    # ---------- 清理 ----------
    exec_sql("DELETE FROM att_record WHERE att_number IN (?,?)", (wl_att, nr_att))
    exec_sql("DELETE FROM att_whitelist WHERE att_number=?", (wl_att,))
    exec_sql("DELETE FROM att_person WHERE att_number IN (?,?)", (wl_att, nr_att))
    for att in (f"M3{tag}A", f"M3{tag}B", f"M3{tag}C",
                f"M3{tag}D", new_att):
        pid2 = q1("SELECT id FROM att_person WHERE att_number=?", (att,))
        if pid2:
            api(f"/api/person/{pid2}", method="DELETE", token=admin)
    did = q1("SELECT id FROM att_department WHERE name=?", (newdept,))
    if did:
        api(f"/api/department/{did}", method="DELETE", token=admin)


def group_orphan_archive(admin):
    """P3 孤儿打卡口径：人员删除后历史打卡保留，两处都要能自解释。

    反面：记录页能看到打卡、汇总里整个部门消失（人天 1→0），管理员只会当成数据错乱；
    记录行也没有任何人员状态标记，姓名是"查不到的人"。
    """
    print("\n[P3] 人员删除后的孤儿打卡口径")
    dept, att, ghost = "孤儿口径部", "OBS900", "GHOST900"
    date = "2026-12-08"   # 周二，非休息日

    st, r = api("/api/person", "POST", {"name": "孤儿甲", "attNumber": att, "department": dept, "status": 1}, admin)
    check("孤儿场景：建档成功", st == 200 and r.get("code") == 200, r)
    for t in ("08:20:00", "17:40:00"):
        api("/api/record/webhook", "POST", {"attNumber": att, "name": "孤儿甲", "punchTime": f"{date} {t}"}, admin)
    pid = q1("SELECT id FROM att_person WHERE att_number=?", (att,))

    st, r = api(f"/api/record/page?attNumber={att}&startDate={date}&endDate={date}&size=20", token=admin)
    recs = (r.get("data") or {}).get("records") or []
    check("孤儿场景：删除前记录页 2 条", len(recs) == 2, len(recs))
    check("孤儿场景：在职人员不打人员状态标", all(x.get("personState") is None for x in recs),
          [x.get("personState") for x in recs])
    st, r = api(f"/api/daily/summary/dept?startDate={date}&endDate={date}", token=admin)
    before = [x for x in (r.get("data") or []) if x.get("department") == dept]
    check("孤儿场景：删除前汇总含该部门", len(before) == 1, before[:1])
    # 此前分组可能已留下别的已删除人员打卡，因此用差值断言而不是写死条数
    base_arch = [x for x in (r.get("data") or []) if x.get("archivedOnly")]
    base_days = sum(int(x.get("total") or 0) for x in base_arch)
    base_persons = sum(int(x.get("personCount") or 0) for x in base_arch)

    st, r = api(f"/api/person/{pid}", "DELETE", token=admin)
    check("孤儿场景：删除人员成功", st == 200 and r.get("code") == 200, r)
    check("孤儿场景：打卡记录未被联动删除（历史存档）",
          q1("SELECT COUNT(*) FROM att_record WHERE att_number=?", (att,)) == 2,
          q1("SELECT COUNT(*) FROM att_record WHERE att_number=?", (att,)))

    st, r = api(f"/api/record/page?attNumber={att}&startDate={date}&endDate={date}&size=20", token=admin)
    recs = (r.get("data") or {}).get("records") or []
    check("孤儿场景：删除后记录页仍可见 2 条", len(recs) == 2, len(recs))
    check("孤儿场景：记录行标注人员已删除（personState=DELETED）",
          bool(recs) and recs[0].get("personState") == "DELETED",
          recs[0].get("personState") if recs else None)
    check("孤儿场景：标注文案为「人员已删除」",
          bool(recs) and recs[0].get("personStateText") == "人员已删除",
          recs[0].get("personStateText") if recs else None)

    st, r = api(f"/api/daily/summary/dept?startDate={date}&endDate={date}", token=admin)
    rows = r.get("data") or []
    check("孤儿场景：原部门不再出现（已无在册人员）",
          all(x.get("department") != dept for x in rows), [x.get("department") for x in rows])
    arch = [x for x in rows if x.get("archivedOnly")]
    check("孤儿场景：汇总新增「已删除人员」分组", len(arch) == 1, [x.get("department") for x in rows])
    if arch:
        a = arch[0]
        check("孤儿场景：人天数按差值增加 1（与记录页打卡天数一致）",
              a.get("total") == base_days + 1, f"预期 {base_days + 1}，实际 {a.get('total')}")
        check("孤儿场景：存档分组不给臆造出勤率", a.get("attendanceRate") is None, a.get("attendanceRate"))
        check("孤儿场景：存档分组带不计入出勤率说明", "不计入出勤率" in str(a.get("note")), a.get("note"))
        check("孤儿场景：存档分组人数按差值增加 1",
              a.get("personCount") == base_persons + 1,
              f"预期 {base_persons + 1}，实际 {a.get('personCount')}")
        check("孤儿场景：存档分组迟到/早退/缺卡均为 0（无规则可依不推算）",
              a.get("late") == 0 and a.get("early") == 0 and a.get("missing") == 0, a)

    # 极端：考勤号在 att_person 里完全不存在（历史遗留/人员行被物理清理）
    c = __import__("sqlite3").connect(DB)
    c.execute("INSERT INTO att_record(person_name,att_number,department,punch_time,punch_type,source) "
              "VALUES('幽灵',?,'幽灵部',?,'MORNING_IN','DEVICE')", (ghost, f"{date} 08:30:00"))
    c.commit()
    c.close()
    st, r = api(f"/api/record/page?attNumber={ghost}&startDate={date}&endDate={date}", token=admin)
    recs = (r.get("data") or {}).get("records") or []
    check("孤儿场景：无档案打卡记录页可见（数据未丢）", len(recs) == 1, len(recs))
    check("孤儿场景：无档案打卡标为「无人员档案」",
          bool(recs) and recs[0].get("personState") == "MISSING",
          recs[0].get("personState") if recs else None)
    st, r = api(f"/api/daily/summary/dept?startDate={date}&endDate={date}", token=admin)
    rows = r.get("data") or []
    nano = [x for x in rows if x.get("department") == "无档案遗留打卡"]
    check("孤儿场景：无档案打卡归入独立分组", len(nano) == 1, [x.get("department") for x in rows])
    check("孤儿场景：无档案打卡不冒充正常部门", all(x.get("department") != "幽灵部" for x in rows),
          [x.get("department") for x in rows])

    # 单人明细仍可查：离职结算、劳动争议都要这段记录
    st, r = api(f"/api/daily/byPerson?attNumber={att}&startDate={date}&endDate={date}", token=admin)
    check("孤儿场景：已删除人员单人明细仍可查", st == 200 and r.get("code") == 200 and (r.get("data") or []),
          (st, str(r)[:120]))

    # 清理：删掉现场，避免影响后续分组的汇总断言
    c = __import__("sqlite3").connect(DB)
    c.execute("DELETE FROM att_record WHERE att_number IN (?,?)", (att, ghost))
    c.execute("DELETE FROM att_person WHERE att_number=?", (att,))
    c.commit()
    c.close()


def group_consistency(admin, manager):
    print("\n[N] 口径一致性与事务边界（P1-1 出勤率 / P1-2 部门事务 / P2-3 人员联动 / P2-7 节假日）")
    import datetime, json as _json

    # ============ 1) 部门汇总出勤率必须与日汇总同口径 ============
    # 取最近 30 天里有记录的一个工作日作为样本，避免依赖某个固定日期
    d = qall("SELECT DATE(punch_time) d, COUNT(*) n FROM att_record "
             "WHERE DATE(punch_time) >= date('now','-30 day') "
             "GROUP BY d ORDER BY n DESC LIMIT 1")
    day = d[0]["d"] if d else None
    check("存在可用于口径比对的样本日期", day is not None, day)
    if day:
        st, r = api(f"/api/daily/byDate?date={day}", token=admin)
        rows = r.get("data") or []
        st2, r2 = api(f"/api/daily/summary/dept?startDate={day}&endDate={day}", token=admin)
        drows = r2.get("data") or []

        # 用日汇总的原始明细自算一遍：有任意打卡的人天 = 出勤
        agg = {}
        for x in rows:
            k = x.get("department") or "未分配部门"
            a = agg.setdefault(k, [0, 0])
            a[0] += 1
            if any((p or {}).get("punchTime") for p in (x.get("points") or [])):
                a[1] += 1

        normal = [x for x in drows if not x.get("archivedOnly")]
        bad = []
        for x in normal:
            name = x.get("department")
            t, a = agg.get(name, [0, 0])
            if t == 0:
                bad.append((name, "日汇总无此部门", x.get("attendanceRate")))
                continue
            expect = "%.1f%%" % (a / t * 100)
            got = x.get("attendanceRate")
            if expect != got:
                bad.append((name, expect, got))
        check("部门汇总出勤率与日汇总逐部门一致", not bad, bad[:5])

        # 合计也要对得上：应出勤人天 = 日汇总行数，出勤人天 = 有打卡行数
        sum_total = sum(int(x.get("total") or 0) for x in normal)
        sum_att = sum(int(x.get("attended") or 0) for x in normal)
        expect_att = sum(1 for x in rows if any((p or {}).get("punchTime") for p in (x.get("points") or [])))
        check("部门汇总应出勤人天合计 = 日汇总行数", sum_total == len(rows),
              f"{sum_total} vs {len(rows)}")
        check("部门汇总出勤人天合计 = 日汇总有打卡行数", sum_att == expect_att,
              f"{sum_att} vs {expect_att}")

        # 看板出勤率 == 同日部门汇总整体出勤率（三处口径同源）
        st, r3 = api(f"/api/daily/dashboard?date={day}", token=admin)
        ds = r3.get("data") or {}
        expect_rate = "%.1f%%" % (expect_att / len(rows) * 100) if rows else "0%"
        check("看板出勤率与部门汇总整体出勤率一致",
              ds.get("attendanceRate") == expect_rate, f"{ds.get('attendanceRate')} vs {expect_rate}")
        check("部门汇总下发 attended 字段（前端合计需要）",
              all("attended" in x for x in normal), [list(x.keys()) for x in normal[:1]])

        # ============ 1b) 日汇总/部门汇总的部门筛选 ============
        # 此前 api.daily.byDate 漏传 department（前端签名 bug），summary/dept 无部门参数——两个视图筛选全失效。
        pick = next((x for x in normal if x.get("department") and x.get("total", 0) > 0), None)
        if pick:
            dp = pick["department"]
            st, rf = api(f"/api/daily/byDate?date={day}&department={urllib.parse.quote(dp)}", token=admin)
            frows = rf.get("data") or []
            check("日汇总 byDate 按部门筛选生效（明细视图）",
                  frows and all(x.get("department") == dp for x in frows),
                  f"筛选 {dp} 得 {len(frows)} 行，来源应={pick.get('total')}")
            st, rf2 = api(f"/api/daily/summary/dept?startDate={day}&endDate={day}&department={urllib.parse.quote(dp)}", token=admin)
            fdept = [x for x in (rf2.get("data") or []) if not x.get("archivedOnly")]
            check("部门汇总 summary/dept 按部门筛选生效（汇总视图）",
                  len(fdept) == 1 and fdept[0].get("department") == dp
                  and int(fdept[0].get("total") or 0) == pick.get("total"),
                  fdept[:1])
            raw = rf2.get("data") or []
            check("按部门筛选时不含存档组（已删除/无档案不属于任何部门）",
                  all(not x.get("archivedOnly") for x in raw), [x.get("department") for x in raw if x.get("archivedOnly")])
        # 无部门人员筛选：虚拟名「未分配部门」要能筛到 department 为空的人
        st, ru = api("/api/daily/byDate?date=" + day + "&department=" + urllib.parse.quote("未分配部门"), token=admin)
        urows = ru.get("data") or []
        empty_depts = q1("SELECT COUNT(*) n FROM att_person WHERE deleted=0 AND (department IS NULL OR TRIM(department)='')")
        if empty_depts > 0:
            check("按「未分配部门」筛选能查到无部门人员", len(urows) == empty_depts, f"{len(urows)} vs 库中无部门人员 {empty_depts}")
        else:
            check("按「未分配部门」筛选返回空（全员均有部门，行为正确）", len(urows) == 0, len(urows))

    # ============ 2) 部门删除：中途失败必须回滚已改的规则（P1-2） ============
    ts = int(time.time())
    da, db = f"回归事务A{ts % 100000}", f"回归事务B{ts % 100000}"
    st, r = api("/api/department", method="POST", body={"name": da, "sort": 900}, token=admin)
    check("事务测试：部门A创建成功", r.get("code") == 200, r)
    st, r = api("/api/department", method="POST", body={"name": db, "sort": 901}, token=admin)
    check("事务测试：部门B创建成功", r.get("code") == 200, r)
    ida = q1("SELECT id FROM att_department WHERE name=?", (da,))

    # 规则1 挂 A+B（可摘）；规则2 独占 A（摘完会空 → 必须拒绝）
    st, r = api("/api/rule", method="POST", token=admin, body={
        "rule": {"ruleName": f"回归事务规则AB{ts}", "scopeType": "DEPT",
                 "scopeValue": da + "," + db, "enabled": 1},
        "periods": [{"periodName": "上午", "inStart": "08:00:00", "inEnd": "09:00:00", "noJudge": 0}]})
    check("事务测试：A+B 规则创建成功", r.get("code") == 200, r)
    r1 = q1("SELECT id FROM att_rule WHERE rule_name=? ORDER BY id DESC LIMIT 1", (f"回归事务规则AB{ts}",))
    st, r = api("/api/rule", method="POST", token=admin, body={
        "rule": {"ruleName": f"回归事务规则独占{ts}", "scopeType": "DEPT",
                 "scopeValue": da, "enabled": 1},
        "periods": [{"periodName": "上午", "inStart": "08:10:00", "inEnd": "09:10:00", "noJudge": 0}]})
    check("事务测试：独占 A 规则创建成功", r.get("code") == 200, r)
    r2 = q1("SELECT id FROM att_rule WHERE rule_name=? ORDER BY id DESC LIMIT 1", (f"回归事务规则独占{ts}",))

    before = q1("SELECT scope_value FROM att_rule WHERE id=?", (r1,)) if r1 else None
    if ida and r1 and r2:
        st, r = api(f"/api/department/{ida}", method="DELETE", token=admin)
        check("独占引用的部门删除被拒", r.get("code") == 400 and "独占" in (r.get("msg") or ""), r)
        after = q1("SELECT scope_value FROM att_rule WHERE id=?", (r1,))
        # 关键断言：没有事务时，第一条规则会被摘成只剩 B，用户却只看到"删不掉"
        check("删除失败后规则1范围未被改动（事务回滚生效）", after == before,
              f"before={before} after={after}")
        check("删除失败后部门A仍在", q1("SELECT COUNT(*) FROM att_department WHERE name=?", (da,)) == 1)
    else:
        check("事务测试：前置数据缺失，跳过", False, (ida, r1, r2))

    # 清理：删规则 → 删部门
    for rid in (r1, r2):
        if rid:
            api(f"/api/rule/{rid}", method="DELETE", token=admin)
    for name in (da, db):
        did = q1("SELECT id FROM att_department WHERE name=?", (name,))
        if did:
            api(f"/api/department/{did}", method="DELETE", token=admin)
    check("事务测试现场已清理",
          q1("SELECT COUNT(*) FROM att_department WHERE name IN (?,?)", (da, db)) == 0)

    # ============ 3) 人员删除联动停用白名单（同一事务，P2-3） ============
    patt = f"RGT{ts % 1000000}"
    st, r = api("/api/person", method="POST",
                body={"name": "回归联动删员", "attNumber": patt, "department": "测试部"}, token=admin)
    check("联动测试：人员创建成功", r.get("code") == 200, r)
    st, r = api("/api/whitelist", "POST",
                {"attNumber": patt, "coverPeriod": "ALL", "enabled": 1}, token=admin)
    check("联动测试：白名单条目创建成功", r.get("code") == 200, r)
    pid = q1("SELECT id FROM att_person WHERE att_number=?", (patt,))
    st, r = api(f"/api/person/{pid}", "DELETE", token=admin)
    check("删除人员成功", r.get("code") == 200, r)
    check("删除人员后其白名单已停用（联动在同一事务内）",
          q1("SELECT COUNT(*) FROM att_whitelist WHERE att_number=? AND enabled=1", (patt,)) == 0,
          q1("SELECT enabled FROM att_whitelist WHERE att_number=?", (patt,)))
    # 已停用的条目仍保留，便于追溯「为什么停了」
    check("白名单条目本身未被删除（可追溯）",
          q1("SELECT COUNT(*) FROM att_whitelist WHERE att_number=?", (patt,)) == 1)
    c = __import__("sqlite3").connect(DB)
    c.execute("DELETE FROM att_whitelist WHERE att_number=?", (patt,))
    c.execute("DELETE FROM att_person WHERE att_number=?", (patt,))
    c.commit()
    c.close()

    # ============ 4) 节假日跨年兜底（P2-7） ============
    # 4.1 内置资源必须备到明年，否则外网不可达时整年判定都错
    import os as _os
    this_year = datetime.date.today().year
    next_year = this_year + 1
    res = _os.path.join(_os.path.dirname(WORK), "att-backend", "src", "main", "resources",
                        "holiday", f"{next_year}.json")
    check(f"内置节假日资源已备到 {next_year} 年", _os.path.exists(res), res)
    if _os.path.exists(res):
        with open(res, encoding="utf-8") as fh:
            hj = _json.load(fh)
        days = hj.get("days") or []
        check("内置资源结构完整（days 数组）", isinstance(days, list) and len(days) >= 20, len(days))
        check("内置资源年份正确", hj.get("year") == next_year, hj.get("year"))
        has_off = any(x.get("isOffDay") and str(x.get("date", "")).startswith(f"{next_year}-01-01") for x in days)
        check(f"内置资源含 {next_year}-01-01 放假（元旦）", has_off, days[:2])
        has_work = any((not x.get("isOffDay")) for x in days)
        check("内置资源含调休上班日", has_work, [x for x in days if not x.get("isOffDay")][:2])

    # 4.2 同步接口可用，且落库后 hasYear 判定生效
    st, r = api(f"/api/holiday/sync?year={next_year}", "POST", token=admin)
    check(f"{next_year} 年节假日同步成功", r.get("code") == 200, r)
    s = r.get("data") or {}
    check("同步返回来源字段", bool(s.get("source")), s)
    n_next = q1("SELECT COUNT(*) FROM att_holiday WHERE date >= ? AND date < ?",
                (f"{next_year}-01-01", f"{next_year + 1}-01-01"))
    check(f"库中已有 {next_year} 年节假日记录", n_next >= 20, n_next)

    # 4.3 幂等：再同步一次不应重复插入
    st, r = api(f"/api/holiday/sync?year={next_year}", "POST", token=admin)
    s2 = r.get("data") or {}
    check("重复同步幂等（新增 0 条）", s2.get("inserted") == 0, s2)

    # ============ 5) punch_type 重算 ============
    # 背景：punch_type 入库固化，规则修订后历史记录不更新，记录页与实时判定分叉。
    # 重算接口按当前规则 resolveRule→judgePunchType 重推类型（与改时间接口同一口径）。
    print("\n[N5] punch_type 按当前规则重算")
    # 5.1 造一条「窗口外」打卡：12:30 在上午补匹配截止(11:00)之后、下午签到窗(13:00)之前，
    #     judgePunchType 返回 null → 重算后 punch_type 应置空（不参与判定，记录页显示未匹配）
    ts = int(time.time())
    recalc_att = f"RGRC{ts % 100000}"
    st, r = api("/api/person", "POST", {"name": "重算回归员", "attNumber": recalc_att,
                                        "department": "测试部"}, token=admin)
    check("重算场景：建档成功", st == 200 and r.get("code") == 200, r)
    day = recent_workday("13:00:00")
    st, r = api("/api/record/webhook", "POST",
                {"attNumber": recalc_att, "name": "重算回归员", "punchTime": f"{day} 12:30:00"})
    check("重算场景：造 12:30 窗口外打卡", r.get("code") == 200, r)
    rid = q1("SELECT id FROM att_record WHERE att_number=? AND punch_time=?",
             (recalc_att, f"{day} 12:30:00"))
    live_type = q1("SELECT punch_type FROM att_record WHERE id=?", (rid,))
    check("新入库卡按当前规则实时判定为空（12:30 不属于任何时段）", live_type in (None, ""), live_type)
    # 模拟历史脏数据：旧判定逻辑会把 12 点卡固化为 MORNING_IN（83 条同类遗留）
    c = sqlite3.connect(DB)
    c.execute("UPDATE att_record SET punch_type='MORNING_IN' WHERE id=?", (rid,))
    c.commit(); c.close()
    old_type = q1("SELECT punch_type FROM att_record WHERE id=?", (rid,))
    check("预置历史固化值 MORNING_IN 成功", old_type == "MORNING_IN", old_type)

    # 5.2 权限：非超管 403
    mgr = login("manager", MANAGER_PWD)
    st, r = api("/api/record/recalcType", "POST",
                {"startDate": day, "endDate": day}, token=mgr)
    check("重算接口非超管 403", st == 403, (st, r))
    st, r = api("/api/record/recalcType", "POST",
                {"startDate": day, "endDate": day}, token=login(*VIEWER))
    check("重算接口查看员 403", st == 403, (st, r))

    # 5.3 参数校验：缺日期 400；超 366 天 400（业务错误统一 HTTP 200 + code 400）
    st, r = api("/api/record/recalcType", "POST", {}, token=admin)
    check("重算接口缺日期参数 400", st == 200 and r.get("code") == 400, (st, r))
    st, r = api("/api/record/recalcType", "POST",
                {"startDate": "2000-01-01", "endDate": day}, token=admin)
    check("重算接口范围超 366 天 400", st == 200 and r.get("code") == 400, (st, r))

    # 5.4 执行重算：12:30 应被置空（judge 返回 null）
    st, r = api("/api/record/recalcType", "POST",
                {"startDate": day, "endDate": day}, token=admin)
    check("重算接口调用成功", r.get("code") == 200, r)
    data = r.get("data") or {}
    check("重算扫描了当天的记录", (data.get("scanned") or 0) >= 1, data)
    new_type = q1("SELECT punch_type FROM att_record WHERE id=?", (rid,))
    check("12:30 窗口外卡重算后 punch_type 置空", new_type in (None, ""), new_type)
    sample = next((s for s in (data.get("samples") or []) if s.get("attNumber") == recalc_att), None)
    check("重算样例含该卡（oldType=MORNING_IN → newType=null）",
          sample is not None and sample.get("oldType") == "MORNING_IN" and sample.get("newType") is None, sample)

    # 5.5 幂等：再跑一次 changed 应为 0
    st, r = api("/api/record/recalcType", "POST",
                {"startDate": day, "endDate": day}, token=admin)
    check("重复重算幂等（changed=0）", (r.get("data") or {}).get("changed") == 0, r.get("data"))

    # 5.6 白名单产物不被重算：EXEMPT 卡类型保持不变
    exempt = qall("SELECT id, punch_type FROM att_record WHERE source='EXEMPT' AND DATE(punch_time)=?", (day,))
    if exempt:
        before_types = {x["id"]: x["punch_type"] for x in exempt}
        st, r = api("/api/record/recalcType", "POST",
                    {"startDate": day, "endDate": day}, token=admin)
        after_types = {x["id"]: x["punch_type"] for x in
                       qall("SELECT id, punch_type FROM att_record WHERE source='EXEMPT' AND DATE(punch_time)=?", (day,))}
        check("白名单 EXEMPT 产物类型未被重算改动", before_types == after_types,
              (before_types, after_types))
    else:
        check("当天无 EXEMPT 卡，跳过白名单豁免断言", True, None)

    # 5.7 实时判定修复验证：预置 MORNING_IN 的 12:30 卡不得被收进上午统计点冤枉迟到。
    #     旧实现按固化 punch_type 匹配统计点 → 12:30 判 LATE 210 分钟；
    #     修复后统计点按 judgePunchType 实时归类，12:30 是窗口外卡 → 上午签到 MISSING（真缺卡）
    st, r = api(f"/api/daily/byDate?date={day}", token=admin)
    row = next((x for x in (r.get("data") or []) if x.get("attNumber") == recalc_att), None)
    check("12:30 卡不冤枉迟到（实时判定排除窗口外卡）",
          bool(row) and (row.get("lateCount") or 0) == 0, row)
    morning_pt = next((p for p in (row.get("points") or [])
                       if p.get("kind") == "IN" and p.get("periodNo") == 1), None) if row else None
    check("上午统计点判 MISSING（12:30 不属于上午）",
          morning_pt is not None and morning_pt.get("status") == "MISSING", morning_pt)

    # 5.8 审计留痕
    st, r = api("/api/oplog/page?action=RECORD_TYPE_RECALC&size=5", token=admin)
    logs = ((r.get("data") or {}).get("records") or (r.get("data") or {}).get("list") or [])
    check("重算写审计 RECORD_TYPE_RECALC", len(logs) >= 1, len(logs))


def group_health_login_audit(admin):
    """健康检查探针 + 登录失败审计。

    两类回归：
    1) /api/health/live 免鉴权可用、/api/health/ready 校验数据库；
    2) 错误密码登录必须在 att_op_log 留 LOGIN_FAIL，达到阈值留 LOGIN_LOCKED。
    用随机不存在的账号名，避免污染真实账号的锁定计数（脚本可重复执行）。
    """
    print("\n[H] 健康检查与登录审计")
    # --- 健康检查（无需 Token） ---
    st, r = api("/api/health/live")
    check("健康检查 /live 免鉴权可访问(200)", st == 200 and r.get("code") == 200, f"status={st}")
    check("/live 返回 status=UP", ((r.get("data") or {}).get("status")) == "UP", r.get("data"))
    st, r = api("/api/health/ready")
    check("健康检查 /ready 免鉴权可访问(200)", st == 200 and r.get("code") == 200, f"status={st}")
    check("/ready 数据库 UP", ((r.get("data") or {}).get("database")) == "UP", r.get("data"))

    # --- 登录失败审计 ---
    uname = "rg_audit_%d" % int(time.time() * 1000 % 100000000)
    before = q1("SELECT COUNT(*) FROM att_op_log WHERE action='LOGIN_FAIL' AND username=?", (uname,))
    for i in range(3):
        api("/api/auth/login", "POST", {"username": uname, "password": "wrong-%d" % i})
    after = q1("SELECT COUNT(*) FROM att_op_log WHERE action='LOGIN_FAIL' AND username=?", (uname,))
    check("错误登录写入 LOGIN_FAIL 审计", (after - before) == 3, f"新增 {after - before} 条")
    detail = q1("SELECT detail FROM att_op_log WHERE action='LOGIN_FAIL' AND username=? ORDER BY id DESC LIMIT 1", (uname,))
    check("LOGIN_FAIL 记录来源 IP", detail is not None and "IP" in (detail or ""), detail)

    # --- 锁定事件（第 5 次触发 LOGIN_LOCKED，第 6 次返回 429） ---
    for i in range(2):  # 已失败 3 次，再 2 次达阈值 5
        api("/api/auth/login", "POST", {"username": uname, "password": "wrong-x%d" % i})
    locked = q1("SELECT COUNT(*) FROM att_op_log WHERE action='LOGIN_LOCKED' AND username=?", (uname,))
    check("达到阈值写入 LOGIN_LOCKED 审计", (locked or 0) >= 1, f"count={locked}")
    st, r = api("/api/auth/login", "POST", {"username": uname, "password": "wrong-last"})
    check("锁定后登录返回 429", r.get("code") == 429, f"code={r.get('code')} status={st}")


def group_super_ops_single_source(admin, mgr):
    """超管专属操作只走权限点（不再叠加角色硬编码闸门）。

    历史问题：record.delete / exception.fix 既在 MANAGER 模板里、后端接口又硬编码
    if(role==ADMIN) 拒绝 —— 页面显示按钮、点击必 403。收敛后：
      模板不再给考勤管理员这两项 → 接口只认 @RequirePerm → 行为与修复前一致且单一真相。
    同时校验数据分级（设备原始状态仅超管可见）未被误放开。
    """
    print("\n[M] 超管操作收敛：权限点即真相")
    check("考勤管理员可登录（供后续断言）", mgr is not None)

    st, r = api("/api/auth/info", token=mgr)
    perms = set((r.get("data") or {}).get("perms") or [])
    check("MANAGER 有效权限不含 record.delete", "record.delete" not in perms,
          [p for p in sorted(perms) if "record" in p])
    check("MANAGER 有效权限不含 exception.fix", "exception.fix" not in perms,
          [p for p in sorted(perms) if "exception" in p])
    check("MANAGER 仍保留 daily.handle（走日汇总处置，不失去处理能力）", "daily.handle" in perms)

    st, r = api("/api/fix", "POST", {"attNumber": "RG01", "date": "2026-10-09", "periodNo": 2,
                                     "kind": "OUT", "fixType": "开会", "remark": "越权试探"}, token=mgr)
    check("MANAGER 调修正接口被拒(403)", st == 403 or r.get("code") == 403,
          f"status={st} code={r.get('code')}")

    st, r = api("/api/fix?attNumber=RG01&date=2026-10-09&periodNo=2&kind=OUT", "DELETE", token=mgr)
    check("MANAGER 调撤销修正被拒(403)", st == 403 or r.get("code") == 403,
          f"status={st} code={r.get('code')}")

    rid = q1("SELECT id FROM att_record LIMIT 1") or 1
    st, r = api("/api/record/%s" % rid, "DELETE", token=mgr)
    check("MANAGER 删除打卡记录被拒(403)", st == 403 or r.get("code") == 403,
          f"status={st} code={r.get('code')}")

    st, r = api("/api/record/count", token=mgr)
    check("MANAGER 删除前计数被拒(403)——与删除同权", st == 403 or r.get("code") == 403,
          f"status={st} code={r.get('code')}")

    # 数据分级：设备原始状态/导入批次属内部技术字段，仍仅超管可见
    st, r = api("/api/record/byDate?date=2026-10-09", token=mgr)
    rows = r.get("data") or []
    check("MANAGER 记录页已剔除设备内部字段",
          all(x.get("rawStatus") is None and x.get("importBatch") is None for x in rows), f"rows={len(rows)}")

    # 静态守卫：Controller 不得再出现「角色硬编码闸门」，否则又回到两套机制
    root = os.path.dirname(WORK)
    cdir = os.path.join(root, "att-backend/src/main/java/com/att/controller")
    bad = []
    if os.path.isdir(cdir):
        for fn in os.listdir(cdir):
            if not fn.endswith(".java"):
                continue
            src = open(os.path.join(cdir, fn), encoding="utf-8").read()
            if '"ADMIN".equals(request.getAttribute("role"))' in src:
                bad.append(fn)
    check("Controller 无 ADMIN 角色硬编码闸门", not bad, bad)


def group_user_perm_guard():
    """用户管理页权限守卫（静态检查）：

    panchao（MANAGER，无 role.template.edit）点进用户管理会弹「权限不足」，
    根因是 onMounted 无条件请求了 /perm/roles（需 role.template.edit）。
    后端收口本就正确，问题在前端无权限仍发请求 → 全局拦截器弹窗。
    此处直接读源码断言守卫存在，防止以后误删导致回归。
    """
    print("\n[U1] 用户管理页权限守卫（前端静态检查）")
    src_path = os.path.join(os.path.dirname(WORK), "att-frontend", "src", "views", "UserManage.vue")
    try:
        with open(src_path, "r", encoding="utf-8") as f:
            src = f.read()
    except OSError as e:
        check("UserManage.vue 可读", False, str(e))
        return
    check("UserManage.vue 可读", True)

    def fn_body(name):
        """取 const name = async () => { ... } 的函数体（到下一个顶层 const/onMounted 前）"""
        i = src.find(f"const {name} = async")
        if i < 0:
            return ""
        j = src.find("\nconst ", i + 1)
        if j < 0:
            j = src.find("\nonMounted", i + 1)
        return src[i:j if j > 0 else len(src)]

    rt = fn_body("loadRoleTemplates")
    check("loadRoleTemplates 存在 hasPerm('role.template.edit') 守卫",
          "role.template.edit" in rt and "hasPerm" in rt, rt[:160])
    aa = fn_body("loadAssignable")
    check("loadAssignable 存在 hasPerm('user.create') 守卫",
          "user.create" in aa and "hasPerm" in aa, aa[:160])
    # 角色模板卡片本身也应按权限隐藏（双保险）
    check("角色模板卡片 v-if 按 role.template.edit 隐藏",
          "v-if=\"hasPerm('role.template.edit')\"" in src,
          "缺少 v-if 守卫")


def group_unhandle(admin, viewer):
    """撤销处置：恢复待处置 + 按 handle_ref 精确回滚修正。

    回归要点（都是"错了会毁数据"的路径）：
      1) 处置写入 handle_ref，撤销按它精确删除本次修正，不误删请假/外出的手工修正；
      2) 撤销后 handled/handle_type/handle_remark 全清（updateById 会跳过 null 留旧值）；
      3) 撤销写操作审计、与处置同权（VIEWER 无权）。
    """
    print("\n[X] 撤销处置")
    st, r = api("/api/daily/page?date=2026-10-09&handled=0&size=200", token=admin)
    rows = (r.get("data") or {}).get("records") or []
    target = None
    for row in rows:
        ab = [p for p in (row.get("points") or [])
              if p.get("status") in ("MISSING", "LATE", "EARLY")]
        if ab:
            target = (row, ab[0])
            break
    check("存在可处置的异常记录", target is not None, f"候选 {len(rows)} 行")
    if not target:
        return
    row, pt = target
    att, date = row["attNumber"], row["date"]
    body = {"attNumber": att, "date": date, "type": "CORRECT", "remark": "回归-撤销测试",
            "points": [{"periodNo": pt["periodNo"], "kind": pt["kind"]}]}

    st, r = api("/api/daily/handle", "PUT", body, token=admin)
    check("处置成功", st == 200 and r.get("code") == 200, r)
    ref = q1("SELECT handle_ref FROM att_daily WHERE att_number=? AND date=?", (att, date))
    check("处置写入引用号 handle_ref", bool(ref), ref)
    n_fix = q1("SELECT COUNT(*) FROM att_status_fix WHERE handle_ref=?", (ref,)) if ref else -1
    check("修正记录携带同一引用号", n_fix == 1, f"fix={n_fix}")

    st, r = api("/api/daily/unhandle", "PUT",
                {"attNumber": att, "date": date, "remark": "回归撤销"}, token=viewer)
    check("VIEWER 撤销被拒(403)", st == 403, f"status={st} body={r}")

    st, r = api("/api/daily/unhandle", "PUT",
                {"attNumber": att, "date": date, "remark": "回归撤销"}, token=admin)
    d = r.get("data") or {}
    check("撤销成功", st == 200 and r.get("code") == 200 and d.get("ok") is True, r)
    check("回滚修正 1 条", d.get("revertedFixes") == 1, d.get("revertedFixes"))
    check("非 legacy 路径", d.get("legacy") is False, d.get("legacy"))
    left = q1("SELECT COUNT(*) FROM att_status_fix WHERE handle_ref=?", (ref,)) if ref else -1
    check("修正记录已按引用号删除", left == 0, f"剩下 {left}")
    handled = q1("SELECT handled FROM att_daily WHERE att_number=? AND date=?", (att, date))
    check("记录恢复为待处置", handled == 0, handled)
    htype = q1("SELECT handle_type FROM att_daily WHERE att_number=? AND date=?", (att, date))
    hremark = q1("SELECT handle_remark FROM att_daily WHERE att_number=? AND date=?", (att, date))
    check("处置方式与备注已清空", htype is None and hremark is None, f"{htype}/{hremark}")
    n_log = q1("SELECT COUNT(*) FROM att_op_log WHERE action='DAILY_UNHANDLE'") or 0
    check("撤销写入操作审计", n_log >= 1, f"count={n_log}")


def group_import_rollback(admin, viewer):
    """[Y] 导入批次撤销：只删本批、保留同人其他日期与同天他人数据、清理失效处置标记。

    这是"误导入一整批"的救援路径，改错就会删掉真实打卡：
      - 只能按 import_batch 删，不能按「人+日期」整片删；
      - 撤销前清理的 att_daily 标记仅限"删完本批后已无任何打卡"的人天；
      - 人工修正不随撤销删除（请假/外出是真实业务），只回报条数；
      - 与导入同权（VIEWER 403），并写审计。
    """
    print("\n[Y] 导入批次撤销")
    import tempfile
    subj = qall("SELECT att_number, name AS person_name, department FROM att_person "
                "WHERE deleted=0 AND status=1 ORDER BY id LIMIT 1")
    if not subj:
        check("存在可测试的在职人员", False, "att_person 为空")
        return
    att = subj[0]["att_number"]
    name = subj[0]["person_name"]
    dept = subj[0]["department"] or ""
    other = qall("SELECT att_number, name AS person_name FROM att_person "
                 "WHERE deleted=0 AND status=1 AND att_number<>? ORDER BY id LIMIT 1", (att,))
    date_imp = "2025-02-03"   # 周一，且远离其他用例的日期
    date_keep = "2025-02-04"

    # 对照数据：同人另一天的设备打卡 + 同一天另一人的设备打卡，撤销后必须都还在
    exec_sql("DELETE FROM att_record WHERE punch_time IN (?,?)",
             (date_keep + " 09:00:00", date_imp + " 09:00:00"))
    exec_sql("INSERT INTO att_record(person_name,att_number,department,punch_time,source) VALUES(?,?,?,?,'DEVICE')",
             (name, att, dept, date_keep + " 09:00:00"))
    if other:
        exec_sql("INSERT INTO att_record(person_name,att_number,department,punch_time,source) VALUES(?,?,?,?,'DEVICE')",
                 (other[0]["person_name"], other[0]["att_number"], dept, date_imp + " 09:00:00"))

    # 预置一条人工修正（模拟请假/外出登记）：撤销导入绝不能顺手把它删掉
    exec_sql("DELETE FROM att_status_fix WHERE att_number=? AND date=? AND period='1_IN'", (att, date_imp))
    exec_sql("INSERT INTO att_status_fix(att_number,date,period,period_no,kind,fix_user,remark) "
             "VALUES(?,?,?,?,'IN','回归','请假登记-须保留')", (att, date_imp, "1_IN", 1))

    # 预置一条处置标记：撤销后若该人天已无任何打卡，标记必须一起清掉
    exec_sql("DELETE FROM att_daily WHERE att_number=? AND date=?", (att, date_imp))
    pid = q1("SELECT id FROM att_person WHERE att_number=?", (att,))
    exec_sql("INSERT INTO att_daily(person_id,person_name,att_number,department,date,handled,handle_type) "
             "VALUES(?,?,?,?,?,1,'CONFIRM')", (pid, name, att, dept, date_imp))

    tmp = tempfile.mkdtemp(prefix="rollback")
    path = tmp + "/rollback.csv"
    csv(path, HEADER + "\n"
        + f"{dept},{name},{att},{date_imp} 08:20:00,上班签到,1,1,0,面部,1001,0,36\n"
        + f"{dept},{name},{att},{date_imp} 17:35:00,下班签退,1,2,0,面部,1001,0,36\n")

    r = upload(path, admin)
    batch = (r.get("data") or {}).get("batchNo")
    imported = (r.get("data") or {}).get("importedRows")
    check("导入测试批次成功", r.get("code") == 200 and imported == 2, r)
    if not batch:
        return
    check("批次号形如 IMP-*", str(batch).startswith("IMP-"), batch)

    st, r = api("/api/record/importBatches?limit=20", token=admin)
    rows = r.get("data") or []
    hit = [x for x in rows if x.get("batchNo") == batch]
    check("批次列表包含本批", len(hit) == 1, f"返回 {len(rows)} 批")
    if hit:
        check("批次记录数=2、人数=1", int(hit[0].get("recordCount")) == 2
              and int(hit[0].get("personCount")) == 1, hit[0])

    st, r = api("/api/record/rollbackBatch", "POST", {"batchNo": batch}, token=viewer)
    check("VIEWER 撤销被拒(403)", st == 403, f"status={st}")

    st, r = api("/api/record/rollbackBatch", "POST",
                {"batchNo": batch, "remark": "回归-误导入撤销"}, token=admin)
    d = r.get("data") or {}
    check("撤销成功", st == 200 and r.get("code") == 200, r)
    check("删除 2 条本批记录", d.get("deletedRecords") == 2, d.get("deletedRecords"))
    check("报告涉及 1 人", d.get("persons") == 1, d.get("persons"))
    check("清理失效处置标记 1 条", d.get("clearedDailyMarkers") == 1, d.get("clearedDailyMarkers"))
    check("回报保留人工修正 1 条", d.get("remainingFixes") == 1, d.get("remainingFixes"))
    fix_left = q1("SELECT COUNT(*) FROM att_status_fix WHERE att_number=? AND date=? AND period='1_IN'",
                  (att, date_imp))
    check("人工修正（请假/外出）未被撤销连带删除", fix_left == 1, f"剩 {fix_left}")

    left = q1("SELECT COUNT(*) FROM att_record WHERE import_batch=?", (batch,))
    check("本批记录已清空", left == 0, f"剩 {left}")
    keep = q1("SELECT COUNT(*) FROM att_record WHERE att_number=? AND punch_time=?",
              (att, date_keep + " 09:00:00"))
    check("同人其他日期打卡未被误删", keep == 1, f"剩 {keep}")
    if other:
        decoy = q1("SELECT COUNT(*) FROM att_record WHERE att_number=? AND punch_time=?",
                   (other[0]["att_number"], date_imp + " 09:00:00"))
        check("同一天他人打卡未被误删", decoy == 1, f"剩 {decoy}")
    marker = q1("SELECT COUNT(*) FROM att_daily WHERE att_number=? AND date=?", (att, date_imp))
    check("已无打卡的人天标记被清理", marker == 0, f"剩 {marker}")

    n_log = q1("SELECT COUNT(*) FROM att_op_log WHERE action='RECORD_IMPORT_ROLLBACK' AND target=?",
               ("批次:" + batch,)) or 0
    check("撤销写入审计", n_log >= 1, f"count={n_log}")

    st, r = api("/api/record/rollbackBatch", "POST", {"batchNo": batch}, token=admin)
    check("重复撤销被拒(业务码 400)", r.get("code") == 400, f"status={st} {r}")

    # 清理对照数据，避免污染后续统计
    exec_sql("DELETE FROM att_record WHERE punch_time IN (?,?)",
             (date_keep + " 09:00:00", date_imp + " 09:00:00"))
    exec_sql("DELETE FROM att_daily WHERE att_number=? AND date=?", (att, date_imp))
    exec_sql("DELETE FROM att_status_fix WHERE att_number=? AND date=? AND period='1_IN'", (att, date_imp))


def group_rule_sandbox(admin, viewer):
    """[I6] 规则沙盘试算：同源判定、what-if 差异、只读不落库。"""
    print("\n[I6] 规则沙盘试算")
    people = qall("SELECT att_number,name,department FROM att_person "
                  "WHERE deleted=0 AND status=1 ORDER BY id LIMIT 1")
    if not people:
        check("沙盘试算可用人员在场", False, "没有在职人员")
        return
    p = people[0]
    att, day = p["att_number"], "2026-12-07"
    q = urllib.parse.urlencode({"attNumber": att, "date": day})

    st, r = api("/api/rule/sandbox/context?" + q, token=admin)
    ctx = (r.get("data") or {}) if r.get("code") == 200 else {}
    check("沙盘上下文按人/日期返回生效规则", st == 200 and r.get("code") == 200
          and ctx.get("rule") is not None and len(ctx.get("periods") or []) >= 1,
          f"status={st} code={r.get('code')} msg={r.get('msg')}")

    periods = ctx.get("periods") or []
    first = periods[0]
    grace = int(first.get("lateGraceMin") or 0)
    hh, mm = [int(x) for x in str(first.get("inEnd") or "09:00:00").split(":")[:2]]
    punch_min = hh * 60 + mm + grace + 5  # 恰好超过当前迟到线 5 分钟
    punch = f"{punch_min // 60:02d}:{punch_min % 60:02d}:00"

    candidate = json.loads(json.dumps(periods))
    for item in candidate:
        item["lateGraceMin"] = grace + 10
    payload = {
        "attNumber": att, "date": day, "punches": [punch], "useActual": False,
        "candidateRule": ctx.get("rule"), "candidatePeriods": candidate
    }
    before_rule = q1("SELECT COUNT(*) FROM att_rule WHERE deleted=0")
    before_period = q1("SELECT COUNT(*) FROM att_rule_period")
    before_log = q1("SELECT COUNT(*) FROM att_op_log")

    st, r = api("/api/rule/sandbox/simulate", "POST", payload, token=admin)
    data = (r.get("data") or {}) if r.get("code") == 200 else {}
    check("沙盘试算接口返回前后两组判定", st == 200 and r.get("code") == 200
          and data.get("before") and data.get("after"), f"status={st} {r.get('msg')}")

    def point(row, key):
        for x in (row or {}).get("points") or []:
            if f'{x.get("periodNo")}_{x.get("kind")}' == key:
                return x
        return {}

    b, a = point(data.get("before"), "1_IN"), point(data.get("after"), "1_IN")
    check("宽限 +10 分钟后：原本迟到 5 分钟变成正常",
          b.get("status") == "LATE" and b.get("lateMinutes") == 5
          and a.get("status") == "NORMAL" and a.get("lateMinutes") == 0,
          f"before={b.get('status')}/{b.get('lateMinutes')} after={a.get('status')}/{a.get('lateMinutes')}")
    changes = data.get("changes") or []
    check("沙盘输出变化明细且状态自转", 
          any(c.get("from") == "LATE" and c.get("to") == "NORMAL" for c in changes), changes)
    check("每个统计点给出判定依据（非另写口径）",
          bool(a.get("reason")) and "宽限" in str(a.get("reason")), a.get("reason"))

    after_rule = q1("SELECT COUNT(*) FROM att_rule WHERE deleted=0")
    after_period = q1("SELECT COUNT(*) FROM att_rule_period")
    after_log = q1("SELECT COUNT(*) FROM att_op_log")
    check("试算不写规则/时段/审计（不落库）",
          (before_rule, before_period, before_log) == (after_rule, after_period, after_log),
          f"rule {before_rule}->{after_rule} period {before_period}->{after_period} log {before_log}->{after_log}")

    st, r = api("/api/rule/sandbox/simulate", "POST", payload, token=viewer)
    check("查看员可用只读沙盘（rule.view）", st == 200 and r.get("code") == 200,
          f"status={st} code={r.get('code')}")

    root = os.path.join(os.path.dirname(WORK), "att-frontend", "src")
    def read(rel):
        try:
            with open(os.path.join(root, rel), "r", encoding="utf-8") as f:
                return f.read()
        except OSError:
            return ""
    vue, api_js = read("views/RuleSandbox.vue"), read("api/index.js")
    router_js, list_vue = read("router/index.js"), read("views/RuleList.vue")
    check("沙盘页面带只读提示与双栏对比", "试算不落库" in vue and "候选规则" in vue and "当前规则（基线）" in vue)
    check("沙盘 API/路由/规则页入口已接",
          "sandboxSimulate" in api_js and "RuleSandbox" in router_js and "/rule/sandbox" in list_vue)


def group_explain_static():
    """[U2] 判定解释（前端静态检查）：

    解释文本必须与判定同源，且不能偷偷发请求或把口径写死在前端页面里。
    这里读源码断言：规则分支齐全、纯函数不发请求、两个页面都接了入口、复制有 http 兜底。
    """
    print("\n[U2] 判定解释（前端静态检查）")
    root = os.path.join(os.path.dirname(WORK), "att-frontend", "src")
    def read(rel):
        try:
            with open(os.path.join(root, rel), "r", encoding="utf-8") as f:
                return f.read()
        except OSError:
            return ""

    util = read("utils/explain.js")
    check("explain.js 可读", bool(util))
    for kw in ("LATE", "MISSING", "PENDING", "fixed", "结论：", "计算口径：", "缺卡说明："):
        check("解释覆盖 " + kw, kw in util, "缺失")
    check("解释为纯函数（不请求接口）", "api." not in util and "http" not in util)
    # 用户口径：出勤判定已取消早退，前端一律不出现「早退」说法
    leftovers = []
    for base_dir, _, files in os.walk(root):
        for fn in files:
            if fn.endswith((".vue", ".js")):
                p = os.path.join(base_dir, fn)
                with open(p, "r", encoding="utf-8") as f:
                    if "早退" in f.read():
                        leftovers.append(os.path.relpath(p, root))
    check("前端无「早退」残留字样", not leftovers, leftovers)

    dlg = read("components/ExplainDialog.vue")
    check("ExplainDialog 可读", bool(dlg))
    check("复制兼容 http（execCommand 兜底）", "execCommand" in dlg and "clipboard" in dlg)

    for page in ("views/ExceptionList.vue", "views/MyAttendance.vue"):
        src = read(page)
        check(page + " 接入说明弹窗", "ExplainDialog" in src and "explainVisible" in src, "未接入")
        check(page + " 有「解释」入口", "openExplain" in src and "解释" in src, "缺少按钮")


def group_mobile_static():
    """[U3] 移动端适配（前端静态检查）：

    手机端不是"缩一下桌面版"：侧栏必须换成抽屉、固定宽度弹窗必须让位、
    表单标签必须移到上方。这里读源码锁住这几条，防止以后改布局时悄悄退回。
    """
    print("\n[U3] 移动端适配（前端静态检查）")
    root = os.path.join(os.path.dirname(WORK), "att-frontend")
    def read(rel):
        try:
            with open(os.path.join(root, rel), "r", encoding="utf-8") as f:
                return f.read()
        except OSError:
            return ""

    css = read("src/styles/responsive.css")
    check("responsive.css 存在", bool(css))
    check("窄屏断点 900px", "max-width: 900px" in css, "缺断点")
    check("小屏断点 640px", "max-width: 640px" in css, "缺断点")
    check("弹窗宽度改为视口自适应", "width: calc(100vw - 24px) !important" in css, "弹窗仍固定宽")
    check("弹窗正文可滚动", "max-height: 70vh" in css and "overflow-y: auto" in css)
    check("筛选条竖排", ".filter-bar" in css)
    check("记录页筛选区竖排", ".rf-panel .rf-row" in css, "缺 .rf-panel .rf-row 竖排规则")
    check("防止整页横向拖动", "overflow-x: hidden" in css)

    main_js = read("src/main.js")
    check("全局响应式样式已引入", "styles/responsive.css" in main_js)
    check("引入顺序在 Element 样式之后",
          main_js.find("styles/responsive.css") > main_js.find("element-plus/dist/index.css"),
          "会被 Element 默认样式覆盖")

    layout = read("src/components/Layout.vue")
    check("Layout 含抽屉侧栏", "el-drawer" in layout)
    check("Layout 按断点切换", "matchMedia" in layout and "isMobile" in layout)
    check("桌面侧栏在手机隐藏", 'v-if="!isMobile"' in layout)
    check("跳转后自动收起抽屉", "drawerVisible.value = false" in layout)
    check("抽屉与桌面共用侧栏组件", layout.count("<AppSidebar") >= 2, "两套菜单会走偏")

    side = read("src/components/AppSidebar.vue")
    check("AppSidebar 可读", bool(side))
    check("AppSidebar 菜单支持路由跳转", "router" in side and "el-menu" in side)

    login = read("src/views/Login.vue")
    check("登录卡片不再固定 380px", "min(380px, 100%)" in login, "小屏会溢出")
    check("登录页有窄屏断点", "@media (max-width: 640px)" in login)

    mine = read("src/views/MyAttendance.vue")
    # 统计条已由旧 el-col :xs="12" 方案改为三列紧凑网格，手机端保持一行三列、块内纵向排布
    check("员工自助 KPI 响应式统计条",
          ".my-stats" in mine and "grid-template-columns: repeat(3" in mine
          and "@media (max-width: 640px)" in mine,
          "统计条需为三列网格且含手机断点")

    pages = ["views/DailyList.vue", "views/ExceptionList.vue", "views/HolidayList.vue",
             "views/LeaveWriteOff.vue", "views/MyAttendance.vue", "views/OpLog.vue",
             "views/UserManage.vue", "views/RuleList.vue"]
    # MyAttendance 使用组合类名 class="filter-bar my-filter"，按类名包含匹配而非精确字符串
    hit = [p for p in pages if 'filter-bar' in read("src/" + p)]
    check("筛选条已加统一类名（>=8 页）", len(hit) >= 8, f"仅 {len(hit)} 页: {hit}")


def group_rule_grace_persist(admin):
    """[I6-b] 落库验证：把迟到宽限从 0 真改成 10 写进数据库，确认 09:08 真不迟到。
    与沙盘（只读 what-if）互补：这里全程走真实保存 API，并读库核对落库值与版本递增。
    结束时恢复原宽限，避免污染后续判定用例。"""
    print("\n[I6-b] 规则宽限落库验证（宽限 0→10）")
    global_rule_id = q1("SELECT id FROM att_rule WHERE scope_type='GLOBAL' AND deleted=0 ORDER BY id LIMIT 1")
    if not global_rule_id:
        check("全局规则在场（落库验证前提）", False)
        return
    day = "2026-12-07"                      # 过去的工作日，避开 clockAware 实时语义
    att, att_b = "GRACEPERSIST01", "GRACEPERSIST02"

    def load_rule():
        _, rr = api(f"/api/rule/{global_rule_id}", token=admin)
        _, rp = api(f"/api/rule/{global_rule_id}/periods", token=admin)
        return (rr.get("data") or {}), (rp.get("data") or [])

    def save(rule, periods):
        return api("/api/rule", "POST", {"rule": rule, "periods": periods}, token=admin)

    def db_grace():
        return q1("SELECT late_grace_min FROM att_rule_period WHERE rule_id=? AND period_no=1",
                  (global_rule_id,))

    def point_in(att_number):
        _, r = api("/api/daily/byDate?date=" + day, token=admin)
        row = next((x for x in (r.get("data") or []) if x.get("attNumber") == att_number), None)
        for pt in (row or {}).get("points") or []:
            if pt.get("periodNo") == 1 and pt.get("kind") == "IN":
                return pt
        return None

    # 基线：显式把宽限设 0，保证本 group 可重复、不依赖前序用例留下的规则状态
    rule, periods = load_rule()
    for p in periods:
        if p.get("periodNo") == 1:
            p["lateGraceMin"] = 0
    _, r = save(rule, periods)
    check("基线：保存宽限=0成功", r.get("code") == 200 and db_grace() == 0,
          {"code": r.get("code"), "grace": db_grace()})

    _, r = api("/api/record/webhook", "POST",
               {"attNumber": att, "name": "宽限落库验证", "punchTime": day + " 09:08:00"}, token=admin)
    check("上报 09:08 打卡入库", r.get("code") == 200, r)
    before = point_in(att)
    check("宽限0：09:08 判迟到 8 分钟",
          before and before.get("status") == "LATE" and before.get("lateMinutes") == 8, before)

    # 真改规则：走保存 API 把时段1宽限改成 10（落库）
    rule, periods = load_rule()
    ver_before = rule.get("version")
    for p in periods:
        if p.get("periodNo") == 1:
            p["lateGraceMin"] = 10
    _, r = save(rule, periods)
    check("保存规则(宽限改10)接口成功", r.get("code") == 200, r)
    check("宽限10 真落库到数据库", db_grace() == 10, db_grace())
    rule_after, _ = load_rule()
    check("规则版本递增1", rule_after.get("version") == (ver_before or 0) + 1,
          {"before": ver_before, "after": rule_after.get("version")})

    # 同一条已入库打卡，判定应随库内规则变化
    after = point_in(att)
    check("宽限10：09:08 真不迟到（NORMAL/0分钟）",
          after and after.get("status") == "NORMAL" and after.get("lateMinutes") == 0, after)

    # 边界：09:11 超出 10 分钟宽限，仍应迟到 1 分钟
    _, r = api("/api/record/webhook", "POST",
               {"attNumber": att_b, "name": "宽限边界验证", "punchTime": day + " 09:11:00"}, token=admin)
    check("上报 09:11 打卡", r.get("code") == 200, r)
    edge = point_in(att_b)
    check("宽限10：09:11 仍迟到 1 分钟",
          edge and edge.get("status") == "LATE" and edge.get("lateMinutes") == 1, edge)

    # 恢复原规则宽限，避免污染后续 group；偶发 SQLITE_BUSY 写锁时短时重试（最多 3 次、间隔 0.3s）
    rule, periods = load_rule()
    for p in periods:
        if p.get("periodNo") == 1:
            p["lateGraceMin"] = 0
    last_save = (0, {})
    for attempt in range(3):
        last_save = save(rule, periods)
        st, r = last_save
        if st == 200 and r.get("code") == 200:
            break
        msg = json.dumps(r, ensure_ascii=False, default=str)
        busy = any(k in msg for k in ("SQLITE_BUSY", "database is locked",
                                      "database table is locked", "database is busy", "写锁"))
        if busy and attempt < 2:
            time.sleep(0.3)
            continue
        break
    grace = db_grace()
    check("恢复宽限=0（不污染后续用例）",
          last_save[0] == 200 and last_save[1].get("code") == 200 and grace == 0,
          {"save": last_save, "grace": grace})


def group_security_p0_p2(admin, viewer):
    """[安全回归 P0→P2] 2026-12-16 全面审计修复项：
    1) webhook 鉴权（@AllowAny 导致设备密钥校验失效，任意来源可伪造打卡）；
    2) 反代来源 IP 只取 XFF 最右一跳、拒绝非法字面量；
    3) /auth/info 与改密校验 enabled/tokenVersion、改密原密码失败限流；
    4) 新建账号口令强度（6~64）与用户名校验；
    5) adminEdit 参数校验前置 + 失败整体回滚（不允许半成功）；
    6) 登录失败审计使用解析后的真实来源 IP。
    """
    print("\n[安全 P0-P2] 鉴权边界与事务一致性")
    ts = int(time.time() * 1000) % 100000000

    # ---- 1) P0：webhook 鉴权（未配密钥时仅本机回环可用，伪造 XFF 必须被拒） ----
    att_wh = f"SQWH{ts % 1000000}"
    wh_body = {"attNumber": att_wh, "name": "webhook鉴权", "punchTime": "2026-12-14 08:01:00"}
    st, r = api("/api/record/webhook", "POST", wh_body, extra_headers={"X-Forwarded-For": "8.8.8.8"})
    check("webhook 非本机来源无密钥被拒(401)", st == 401 or r.get("code") == 401,
          f"status={st} code={r.get('code')}")
    cnt = q1("SELECT COUNT(*) FROM att_record WHERE att_number=?", (att_wh,))
    check("被拒的 webhook 未写入记录", (cnt or 0) == 0, cnt)
    st, r = api("/api/record/webhook", "POST", wh_body)
    check("本机回环无密钥 webhook 仍可用", r.get("code") == 200, r)

    # ---- 2) P1：反代来源 IP 取 XFF 最右一跳 ----
    st, r = api("/iclock/cdata?SN=SQXFF1", "POST", None,
                extra_headers={"X-Forwarded-For": "10.0.0.1, 8.8.8.8"})
    check("XFF 多段取最右侧公网地址→iclock 被拒(401)",
          st == 401 or r.get("code") == 401, f"status={st} code={r.get('code')}")
    st, r = api("/iclock/cdata?SN=SQXFF1", "POST", None,
                extra_headers={"X-Forwarded-For": "8.8.8.8, 10.0.0.1"})
    check("XFF 最右侧为内网地址→iclock 放行", st == 200, f"status={st} body={r}")
    st, r = api("/iclock/cdata?SN=SQXFF1", "POST", None,
                extra_headers={"X-Forwarded-For": "10.evil"})
    check("XFF 非法 IP 字面量不被当成内网→被拒(401)",
          st == 401 or r.get("code") == 401, f"status={st} code={r.get('code')}")

    # ---- 3) P2-2：新建账号口令强度与用户名校验 ----
    st, r = api("/api/user", "POST", {"username": f"rg_weak_{ts}", "password": "1", "role": "VIEWER"}, token=admin)
    check("新建账号弱口令(1位)被拒(400)", r.get("code") == 400 and "6" in (r.get("msg") or ""), r)
    st, r = api("/api/user", "POST", {"username": "   ", "password": "Rg@2026Ok", "role": "VIEWER"}, token=admin)
    check("空用户名被拒(400)", r.get("code") == 400, r)
    st, r = api("/api/user", "POST", {"username": f"rg has space {ts}", "password": "Rg@2026Ok", "role": "VIEWER"}, token=admin)
    check("含空格用户名被拒(400)", r.get("code") == 400, r)

    # ---- 4) P2-1：/auth/info 与改密令牌/停用校验 + 改密失败限流 ----
    sec_user = f"rg_sec_{ts}"
    sec_pwd = "Sec#2026Aa"
    st, r = api("/api/user", "POST",
                {"username": sec_user, "password": sec_pwd, "role": "VIEWER", "displayName": "安全回归"}, token=admin)
    check("创建安全回归账号成功", r.get("code") == 200, r)
    uid = q1("SELECT id FROM att_user WHERE username=?", (sec_user,))
    tok1 = login(sec_user, sec_pwd)
    check("安全回归账号可登录", tok1 is not None)
    st, r = api("/api/auth/info", token=tok1)
    check("正常Token查询 /auth/info 成功", r.get("code") == 200 and (r.get("data") or {}).get("username") == sec_user, r)

    # 停用后旧 Token 读取用户信息/权限必须失效
    api("/api/user", "PUT", {"id": uid, "enabled": 0}, token=admin)
    st, r = api("/api/auth/info", token=tok1)
    check("/auth/info 停用账号旧Token被拒(401)", r.get("code") == 401, f"status={st} code={r.get('code')}")
    st, r = api("/api/record/page?page=1&size=1", token=tok1)
    check("停用账号旧Token调业务接口被拒(401)", st == 401 or r.get("code") == 401, f"status={st} code={r.get('code')}")
    api("/api/user", "PUT", {"id": uid, "enabled": 1}, token=admin)

    tok2 = login(sec_user, sec_pwd)
    check("重新启用后可登录", tok2 is not None)
    # 改密原密码连续失败达到阈值后返回 429（防持有旧 Token 无限猜原密码）
    last = {}
    for i in range(6):
        st, r = api("/api/auth/changePassword", "POST",
                    {"oldPassword": f"wrong-{i}", "newPassword": "Sec#2026Bb"}, token=tok2)
        last = r
        if i < 5:
            check(f"改密原密码错误第{i + 1}次被拒(400)", r.get("code") == 400, f"code={r.get('code')}")
    check("改密原密码连续失败达阈值后锁定(429)", last.get("code") == 429, f"code={last.get('code')}")

    # 管理员重置密码（tokenVersion+1）后，旧 Token 调 /auth/info 必须失效
    st, r = api(f"/api/user/{uid}/resetPassword", "PUT", {}, token=admin)
    check("管理员重置密码成功", r.get("code") == 200, r)
    st, r = api("/api/auth/info", token=tok2)
    check("/auth/info 改密后旧Token被拒(401)", r.get("code") == 401, f"status={st} code={r.get('code')}")
    st, r = api("/api/auth/changePassword", "POST",
                {"oldPassword": "any", "newPassword": "Sec#2026Cc"}, token=tok2)
    check("改密后旧Token调 changePassword 被拒(401)", r.get("code") == 401, f"status={st} code={r.get('code')}")
    api(f"/api/user/{uid}", "DELETE", token=admin)

    # ---- 5) P2-3：adminEdit 参数非法时不得留下半成功修改 ----
    att_ed = f"SQED{ts % 1000000}"
    api("/api/record/webhook", "POST",
        {"attNumber": att_ed, "name": "编辑回滚", "punchTime": "2026-12-14 09:08:00"})
    before_t = q1("SELECT punch_time FROM att_record WHERE att_number=? ORDER BY id DESC LIMIT 1", (att_ed,))
    st, r = api("/api/fix/adminEdit", "POST", {
        "attNumber": att_ed, "date": "2026-12-14", "periodNo": 1, "kind": "IN",
        "punchTime": "2026-12-14 08:55:00", "status": "BOGUS", "reason": "回滚验证"}, token=admin)
    check("adminEdit 非法状态被拒(400)", r.get("code") == 400, r)
    after_t = q1("SELECT punch_time FROM att_record WHERE att_number=? ORDER BY id DESC LIMIT 1", (att_ed,))
    check("adminEdit 被拒后时间未被部分修改", before_t == after_t and after_t == "2026-12-14 09:08:00",
          f"{before_t} -> {after_t}")
    st, r = api("/api/fix/adminEdit", "POST", {
        "attNumber": att_ed, "date": "2026-12-14", "periodNo": 1, "kind": "IN",
        "punchTime": "2026-12-14 08:55:00", "status": "NORMAL", "reason": "合法编辑验证"}, token=admin)
    check("adminEdit 合法修改成功(200)", r.get("code") == 200, r)
    ok_t = q1("SELECT punch_time FROM att_record WHERE att_number=? ORDER BY id DESC LIMIT 1", (att_ed,))
    check("adminEdit 合法修改已落库", ok_t == "2026-12-14 08:55:00", ok_t)

    # ---- 6) P2-4：登录失败审计的 IP 用解析后的真实来源 ----
    ip_user = f"rg_secip_{ts}"
    api("/api/auth/login", "POST", {"username": ip_user, "password": "wrong"},
        extra_headers={"X-Forwarded-For": "203.0.113.9"})
    rows = qall("SELECT ip, detail FROM att_op_log WHERE action='LOGIN_FAIL' AND username=? ORDER BY id DESC LIMIT 1",
                (ip_user,))
    row = rows[0] if rows else {}
    joined = (str(row.get("ip") or "") + " " + str(row.get("detail") or "")).strip()
    check("登录失败审计 ip/detail 均记录真实来源", "203.0.113.9" in joined, joined)


def group_device_security_d1d4(admin, viewer):
    """[设备专项 D-3/D-4] 编辑字段白名单 + SSRF 加固。

    D-1/D-2 是纯协议解码缺陷，已由 Java 单测（ZK4370ProtocolDecodeTest）覆盖；
    这里覆盖需要真实 HTTP + 数据库的 D-3/D-4。
    """
    print("\n[设备安全 D3-D4] 字段白名单与 SSRF")
    ts = int(time.time() * 1000)

    # ---- D-3：管理员编辑不得覆盖运行时字段 ----
    machine = f"RG_D3_{ts % 1000000}"
    st, r = api("/api/device", "POST", {"machineNo": machine, "pullMode": "4370",
                                        "deviceIp": "10.255.254.7"}, token=admin)
    check("D3 设备创建成功", r.get("code") == 200, r)
    did = q1("SELECT id FROM att_device WHERE machine_no=?", (machine,))
    future = "2099-01-01 00:00:00"

    # 整包更新夹带未来水位/伪造在线状态 → 必须 400 拒绝
    st, r = api("/api/device", "PUT", {
        "id": did, "machineNo": machine, "pullMode": "4370", "deviceIp": "10.255.254.7",
        "lastPullPunch": future, "online": 1, "autoRegistered": 1,
        "lastHeartbeat": future, "createTime": future, "lastPullTime": future}, token=admin)
    check("D3 编辑夹带运行时字段被拒(400)", r.get("code") == 400 and "维护" in (r.get("msg") or ""),
          f"st={st} code={r.get('code')} msg={r.get('msg')}")
    check("D3 被拒后拉取水位未被污染",
          q1("SELECT last_pull_punch FROM att_device WHERE id=?", (did,)) is None,
          q1("SELECT last_pull_punch FROM att_device WHERE id=?", (did,)))

    # 正常编辑仍可用且业务字段落库
    st, r = api("/api/device", "PUT", {
        "id": did, "machineNo": machine, "pullMode": "4370", "deviceIp": "10.255.254.8",
        "model": "白名单回归"}, token=admin)
    check("D3 合法编辑成功", r.get("code") == 200, r)
    check("D3 业务字段已更新且水位仍为空",
          q1("SELECT device_ip FROM att_device WHERE id=?", (did,)) == "10.255.254.8"
          and q1("SELECT last_pull_punch FROM att_device WHERE id=?", (did,)) is None)

    api(f"/api/device/{did}", "DELETE", token=admin)

    # ---- D-3：HIK 设备密码空串=不修改 ----
    hik = f"RG_D3H_{ts % 1000000}"
    st, r = api("/api/device", "POST", {"machineNo": hik, "pullMode": "HIK",
                                        "deviceIp": "10.255.254.9", "httpPort": 80,
                                        "httpUser": "admin", "httpPass": "First@123",
                                        "httpPath": "/ISAPI/AccessControl/AcsEvent"}, token=admin)
    check("D3 HIK 设备创建成功", r.get("code") == 200, r)
    hid = q1("SELECT id FROM att_device WHERE machine_no=?", (hik,))
    enc_pass = q1("SELECT http_pass FROM att_device WHERE id=?", (hid,))
    check("D3/D15 HIK 初始密码已加密落库（非明文）",
          isinstance(enc_pass, str) and enc_pass.startswith("enc:v1:") and "First@123" not in enc_pass, enc_pass)
    # 编辑时 httpPass 传空串：应视为不修改，不得清空已保存密码
    st, r = api("/api/device", "PUT", {
        "id": hid, "machineNo": hik, "pullMode": "HIK", "deviceIp": "10.255.254.9",
        "httpPort": 80, "httpUser": "admin", "httpPass": "",
        "httpPath": "/ISAPI/AccessControl/AcsEvent"}, token=admin)
    check("D3 密码留空提交成功", r.get("code") == 200, r)
    check("D3 空串未清空已保存 Web 密码（密文保持一致）",
          q1("SELECT http_pass FROM att_device WHERE id=?", (hid,)) == enc_pass,
          q1("SELECT http_pass FROM att_device WHERE id=?", (hid,)))

    # ---- D-4：httpPath 注入改变 host 被拒 ----
    st, r = api("/api/device", "PUT", {
        "id": hid, "machineNo": hik, "pullMode": "HIK", "deviceIp": "10.255.254.9",
        "httpPort": 80, "httpUser": "admin", "httpPass": "",
        "httpPath": "@evil.example/x"}, token=admin)
    check("D4 @ 注入的 httpPath 被拒(400)", r.get("code") == 400, f"code={r.get('code')} msg={r.get('msg')}")
    st, r = api("/api/device", "PUT", {
        "id": hid, "machineNo": hik, "pullMode": "HIK", "deviceIp": "10.255.254.9",
        "httpPort": 80, "httpUser": "admin", "httpPass": "",
        "httpPath": "http://evil.example/x"}, token=admin)
    check("D4 绝对路径的 httpPath 被拒(400)", r.get("code") == 400, r.get("msg"))
    check("D4 被拒后 httpPath 保持原值",
          q1("SELECT http_path FROM att_device WHERE id=?", (hid,)) == "/ISAPI/AccessControl/AcsEvent",
          q1("SELECT http_path FROM att_device WHERE id=?", (hid,)))

    api(f"/api/device/{hid}", "DELETE", token=admin)

    # ---- D-4：健康探测权限收紧 + 端口校验 ----
    st, r = api("/api/device/healthCheck?ip=127.0.0.1&port=4370", token=viewer)
    check("D4 VIEWER 不能健康探测内网(403业务码)", r.get("code") == 403,
          f"st={st} code={r.get('code')} msg={r.get('msg')}")
    st, r = api("/api/device/healthCheck?ip=127.0.0.1&port=99999", token=admin)
    hd = r.get("data") or {}
    check("D4 非法端口被拒", hd.get("ok") is False and "端口" in (hd.get("error") or ""), hd)
    st, r = api("/api/device/healthCheck?ip=evil.example.com&port=4370", token=admin)
    hd = r.get("data") or {}
    check("D4 健康探测仍拒绝域名", hd.get("ok") is False and hd.get("error"), hd)


def group_device_security_d5d9(admin, viewer):
    """[设备专项 D-5~D-9] 在线语义/总开关闸门/前端权限/iclock 审计限流/拉取硬上限。

    D-5 的协议分支由 Java 单测 PullAdapterOnlineTest 覆盖；这里覆盖需要真实 HTTP + 数据库的
    D-6/D-8，以及对 D-7/D-9 的源码契约检查。
    """
    print("\n[设备安全 D5-D9] 在线语义与推送/拉取加固")
    ts = int(time.time() * 1000)
    root = os.path.dirname(WORK)

    def readf(rel):
        try:
            with open(os.path.join(root, rel), "r", encoding="utf-8") as f:
                return f.read()
        except OSError:
            return ""

    # ---- D-6：测试连接也受总开关约束 ----
    st, r = api("/api/device/pullConfig", token=admin)
    saved_cfg = r.get("data") or {}
    machine = f"RG_D6_{ts % 1000000}"
    st, r = api("/api/device", "POST", {"machineNo": machine, "pullMode": "HIK",
                                        "deviceIp": "10.255.254.10", "httpPort": 80,
                                        "httpUser": "admin"}, token=admin)
    check("D6 设备创建成功", r.get("code") == 200, r)
    did = q1("SELECT id FROM att_device WHERE machine_no=?", (machine,))
    off_cfg = {"enabled": False, "mode": "INTERVAL", "times": [],
               "windowStart": "", "windowEnd": "", "intervalMin": 15}
    api("/api/device/pullConfig", "PUT", off_cfg, token=admin)
    st, r = api(f"/api/device/{did}/test", "POST", {}, token=admin)
    check("D6 总开关关闭时测试连接被拒(409)", r.get("code") == 409 and "关闭" in (r.get("msg") or ""),
          f"st={st} code={r.get('code')} msg={r.get('msg')}")
    api("/api/device/pullConfig", "PUT", dict(off_cfg, enabled=True), token=admin)
    st, r = api(f"/api/device/{did}/test", "POST", {}, token=admin)
    check("D6 总开关开启后测试连接可返回失败原因", st == 200 and r.get("code") == 200,
          f"st={st} code={r.get('code')} data={r.get('data')}")
    api("/api/device/pullConfig", "PUT", saved_cfg, token=admin)
    api(f"/api/device/{did}", "DELETE", token=admin)

    # ---- D-7：设备页按钮权限指令与后端契约一致 ----
    dev = readf(os.path.join("att-frontend", "src", "views", "DeviceList.vue"))
    def line_of(tag):
        for ln in dev.splitlines():
            if tag in ln:
                return ln
        return ""
    pull_perm = "v-perm=\"'device.pull'\""
    edit_perm = "v-perm=\"'device.edit'\""
    check("D7 抓取总开关/设置表单按 device.pull 守卫",
          pull_perm in line_of("v-model=\"pullCfg.enabled\"") and "hasPerm('device.pull')" in dev,
          line_of("v-model=\"pullCfg.enabled\""))
    check("D7 立即拉取全部/行内拉取按 device.pull 守卫",
          pull_perm in line_of("立即拉取全部") and pull_perm in line_of("@click=\"pullOne(row)\""),
          line_of("立即拉取全部"))
    check("D7 编辑/删除/测试连接按 device.edit 守卫",
          all(edit_perm in line_of(t) for t in ("@click=\"openDialog(row)\"", "@click=\"del(row)\"",
                                               "@click=\"testOne(row)\"", "@click=\"testRow(row)\"")))
    check("D7 弹窗保存按 device.edit 守卫", edit_perm in line_of("@click=\"save\""))

    # ---- D-8：/iclock 自动注册/人员/打卡审计、body 与频控 ----
    sn = f"RG_D8_{ts % 1000000}"
    att = f"D8P{ts % 1000000}"
    payload = f"USERINFO {att}\t张三\n{att}\t2026-12-15 09:00:00\t0\t1\n"
    st, body = api_text(f"/iclock/cdata?SN={sn}", payload)
    check("D8 设备上报成功", st == 200 and "OK" in body, f"st={st} body={body}")
    check("D8 自动注册设备落库",
          q1("SELECT auto_registered FROM att_device WHERE machine_no=?", (sn,)) == 1)
    check("D8 自动注册写入操作审计",
          (q1("SELECT COUNT(*) FROM att_op_log WHERE action='DEVICE_AUTO_REGISTER' AND target=?", (sn,)) or 0) >= 1)
    check("D8 自动建人写入操作审计",
          (q1("SELECT COUNT(*) FROM att_op_log WHERE action='PERSON_AUTO_CREATE' AND target=?", (att,)) or 0) >= 1)
    check("D8 打卡入库且上报有审计",
          (q1("SELECT COUNT(*) FROM att_record WHERE att_number=?", (att,)) or 0) >= 1
          and (q1("SELECT COUNT(*) FROM att_op_log WHERE action='DEVICE_PUNCH_PUSH' AND target=?", (sn,)) or 0) >= 1)
    check("D8 人员姓名取自 USERINFO", q1("SELECT name FROM att_person WHERE att_number=?", (att,)) == "张三")

    api_text(f"/iclock/cdata?SN={sn}", f"USERINFO {att}\t王五\n")
    check("D8 已有姓名不被设备静默覆盖", q1("SELECT name FROM att_person WHERE att_number=?", (att,)) == "张三")
    check("D8 拒绝改名留有审计",
          (q1("SELECT COUNT(*) FROM att_op_log WHERE action='PERSON_AUTO_RENAME_REJECTED' AND target=?", (att,)) or 0) >= 1)

    big_sn = f"RG_D8B_{ts % 1000000}"
    st, _ = api_text(f"/iclock/cdata?SN={big_sn}", "x" * (2 * 1024 * 1024 + 16))
    check("D8 超大 body 被拒(413)", st == 413, st)
    check("D8 超大 body 未创建设备",
          q1("SELECT COUNT(*) FROM att_device WHERE machine_no=?", (big_sn,)) == 0)

    line_sn = f"RG_D8L_{ts % 1000000}"
    st, _ = api_text(f"/iclock/cdata?SN={line_sn}",
                     "\n".join(f"USERINFO D8X{i}\tN{i}" for i in range(5001)))
    check("D8 超行数 body 被拒(413)", st == 413, st)

    statuses = []
    for i in range(12):
        flood_sn = f"RG_D8F_{ts % 1000000}_{i}"
        s, _ = api_text(f"/iclock/cdata?SN={flood_sn}", "",
                        extra_headers={"X-Forwarded-For": "10.0.0.55"})
        statuses.append(s)
    check("D8 同来源 IP 自动注册触发限流(429)", 429 in statuses, statuses)

    # ---- D-9：适配器硬上限的源码契约（行为由 Java 单测覆盖） ----
    hik = readf(os.path.join("att-backend", "src", "main", "java", "com", "att", "service",
                             "HikvisionIsapiService.java"))
    dahua = readf(os.path.join("att-backend", "src", "main", "java", "com", "att", "service",
                               "DahuaCgiService.java"))
    zk = readf(os.path.join("att-backend", "src", "main", "java", "com", "att", "protocol",
                            "ZK4370Client.java"))
    check("D9 三个适配器均接入统一硬上限", all("PullLimits" in s for s in (hik, dahua, zk)))
    check("D9 HTTP 响应改为流式封顶读取",
          all("LimitedBodyHandler" in s for s in (hik, dahua)) and "BodyHandlers.ofString" not in hik + dahua)
    check("D9 ZK 批量读累计字节封顶", "appendCapped" in zk and "MAX_BULK_READ_BYTES" in zk)


def group_device_security_d10d16(admin, viewer):
    """[设备专项 D-10~D-16] 凭据加密与审计/字段校验/IPv6/Webhook 心跳/Digest/前端测试入口。"""
    print("\n[设备安全 D10-D16] 凭据加密、校验、IPv6、心跳与 Digest")
    ts = int(time.time() * 1000)
    root = os.path.dirname(WORK)

    def readf(rel):
        try:
            with open(os.path.join(root, rel), "r", encoding="utf-8") as f:
                return f.read()
        except OSError:
            return ""

    # ---- D-10 / D-15：httpPassSet 回填、凭据加密、审计摘要 ----
    hik = f"RG_D10_{ts % 1000000}"
    st, r = api("/api/device", "POST", {
        "machineNo": hik, "pullMode": "HIK", "deviceIp": "10.255.254.20",
        "httpPort": 80, "httpUser": "admin", "httpPass": "D10@Pass",
        "httpPath": "/ISAPI/AccessControl/AcsEvent"}, token=admin)
    check("D10 HIK 设备创建成功", r.get("code") == 200, r)
    did = q1("SELECT id FROM att_device WHERE machine_no=?", (hik,))
    raw_pass = q1("SELECT http_pass FROM att_device WHERE id=?", (did,))
    check("D15 Web 密码密文落库且不含明文",
          isinstance(raw_pass, str) and raw_pass.startswith("enc:v1:") and "D10@Pass" not in raw_pass, raw_pass)
    st, r = api("/api/device/list", token=admin)
    row = next((x for x in (r.get("data") or []) if x.get("id") == did), {})
    check("D10 列表回填 httpPassSet=true 且不返回明文/密文",
          row.get("httpPassSet") is True and row.get("httpPass") in (None, "") and row.get("commKeySet") is False,
          {k: row.get(k) for k in ("httpPassSet", "httpPass", "commKeySet")})
    st, r = api("/api/device", "PUT", {
        "id": did, "machineNo": hik, "pullMode": "HIK", "deviceIp": "10.255.254.20",
        "httpPort": 80, "httpUser": "admin2", "httpPass": "D10@NewPass",
        "httpPath": "/ISAPI/AccessControl/AcsEvent"}, token=admin)
    check("D10 修改 Web 账号/密码成功", r.get("code") == 200, r)
    detail = q1("SELECT detail FROM att_op_log WHERE action='DEVICE_UPDATE' AND target=? ORDER BY id DESC LIMIT 1", (hik,)) or ""
    check("D10 审计记录 Web 密码变更与账号变更且不含明文",
          "Web密码变更" in detail and "Web账号由" in detail and "D10@NewPass" not in detail and "D10@Pass" not in detail,
          detail)
    # SN 变更审计（push 设备）
    push = f"RG_D10P_{ts % 1000000}"
    api("/api/device", "POST", {"machineNo": push, "pullMode": "push", "sn": "SN-OLD"}, token=admin)
    pid = q1("SELECT id FROM att_device WHERE machine_no=?", (push,))
    api("/api/device", "PUT", {"id": pid, "machineNo": push, "pullMode": "push", "sn": "SN-NEW"}, token=admin)
    detail = q1("SELECT detail FROM att_op_log WHERE action='DEVICE_UPDATE' AND target=? ORDER BY id DESC LIMIT 1", (push,)) or ""
    check("D10 SN 变更写入审计摘要", "SN由SN-OLD变更" in detail, detail)
    check("D10/D15 创建设备审计不含 Web 密码明文",
          not any("D10@Pass" in (x.get("detail") or "") for x in
                  qall("SELECT detail FROM att_op_log WHERE action='DEVICE_CREATE' AND target=?", (hik,))))
    api(f"/api/device/{did}", "DELETE", token=admin)
    api(f"/api/device/{pid}", "DELETE", token=admin)

    # ---- D-11：字段白名单与范围校验 ----
    st, r = api("/api/device", "POST", {"machineNo": f"RG_D11_{ts % 1000000}", "pullMode": "hik2",
                                        "deviceIp": "10.0.0.1"}, token=admin)
    check("D11 非法 pullMode 被拒(400)", r.get("code") == 400, r.get("msg"))
    st, r = api("/api/device", "POST", {"machineNo": f"RG_D11P_{ts % 1000000}", "pullMode": "HIK",
                                        "deviceIp": "10.0.0.1", "httpUser": "admin", "httpPort": 70000}, token=admin)
    check("D11 httpPort 越界被拒(400)", r.get("code") == 400, r.get("msg"))
    st, r = api("/api/device", "POST", {"machineNo": f"RG_D11I_{ts % 1000000}", "pullMode": "4370",
                                        "deviceIp": "10.0.0.1", "pullIntervalMin": 0}, token=admin)
    check("D11 pullIntervalMin 越界被拒(400)", r.get("code") == 400, r.get("msg"))
    st, r = api("/api/device", "POST", {"machineNo": f"RG_D11M_{ts % 1000000}", "pullMode": "4370",
                                        "deviceIp": None}, token=admin)
    check("D11 拉取模式缺 IP 被拒(400)", r.get("code") == 400, r.get("msg"))
    st, r = api("/api/device", "POST", {"machineNo": f"RG_D11H_{ts % 1000000}", "pullMode": "HIK",
                                        "deviceIp": "10.0.0.1", "httpUser": None}, token=admin)
    check("D11 HTTP 拉取缺 Web 账号被拒(400)", r.get("code") == 400, r.get("msg"))
    st, r = api("/api/device", "POST", {"machineNo": f"RG_D11D_{ts % 1000000}", "pullMode": "DAHUA",
                                        "deviceIp": "10.0.0.1", "httpUser": "admin",
                                        "httpPath": "http://evil.example/x"}, token=admin)
    check("D11 大华查询串带协议头被拒(400)", r.get("code") == 400, r.get("msg"))
    st, r = api("/api/device", "POST", {"machineNo": "M" * 65, "pullMode": "push"}, token=admin)
    check("D11 机器号超长被拒(400)", r.get("code") == 400, r.get("msg"))

    # ---- D-12：IPv6 兼容 ----
    v6 = f"RG_D12V6_{ts % 1000000}"
    st, r = api("/api/device", "POST", {"machineNo": v6, "pullMode": "HIK", "deviceIp": "::1",
                                        "httpPort": 8080, "httpUser": "admin"}, token=admin)
    check("D12 IPv6 设备创建成功", r.get("code") == 200, r)
    v6id = q1("SELECT id FROM att_device WHERE machine_no=?", (v6,))
    check("D12 IPv6 地址正确落库", q1("SELECT device_ip FROM att_device WHERE id=?", (v6id,)) == "::1")
    api(f"/api/device/{v6id}", "DELETE", token=admin)
    st, r = api("/api/device", "POST", {"machineNo": f"RG_D12LL_{ts % 1000000}", "pullMode": "HIK",
                                        "deviceIp": "fe80::1", "httpUser": "admin"}, token=admin)
    check("D12 IPv6 链路本地被拒(400)", r.get("code") == 400, r.get("msg"))
    hik_src = readf(os.path.join("att-backend", "src", "main", "java", "com", "att", "service", "HikvisionIsapiService.java"))
    dahua_src = readf(os.path.join("att-backend", "src", "main", "java", "com", "att", "service", "DahuaCgiService.java"))
    check("D12 海康/大华 baseUrl 统一走 DeviceAddress",
          "DeviceAddress.httpBase" in hik_src and "DeviceAddress.httpBase" in dahua_src)

    # ---- D-13：Webhook 仅带 SN 也能刷新心跳 ----
    wm = f"RG_D13_{ts % 1000000}"
    wsn = f"RG_D13SN_{ts % 1000000}"
    att = f"D13P{ts % 1000000}"
    api("/api/device", "POST", {"machineNo": wm, "pullMode": "push", "sn": wsn}, token=admin)
    wid = q1("SELECT id FROM att_device WHERE machine_no=?", (wm,))
    exec_sql("UPDATE att_device SET online=0, last_heartbeat=NULL WHERE id=?", (wid,))
    st, r = api("/api/record/webhook", "POST", {
        "name": "D13回归员", "attNumber": att, "punchTime": "2026-12-15 09:00:00", "sn": wsn})
    check("D13 仅带 SN 的 Webhook 上报成功", r.get("code") == 200, r)
    check("D13 仅带 SN 也能刷新设备心跳与在线状态",
          q1("SELECT online FROM att_device WHERE id=?", (wid,)) == 1
          and q1("SELECT last_heartbeat FROM att_device WHERE id=?", (wid,)) is not None,
          q1("SELECT online, last_heartbeat FROM att_device WHERE id=?", (wid,)))
    exec_sql("DELETE FROM att_record WHERE att_number=?", (att,))
    exec_sql("DELETE FROM att_person WHERE att_number=?", (att,))
    api(f"/api/device/{wid}", "DELETE", token=admin)

    # ---- D-14：Digest 实现统一与随机 cnonce ----
    zk_src = readf(os.path.join("att-backend", "src", "main", "java", "com", "att", "protocol", "ZK4370Protocol.java"))
    check("D14 海康 Digest 不再硬编码固定 cnonce",
          "0a1b2c3d" not in hik_src and "HttpDigest.buildAuthorization" in hik_src)
    check("D14 大华/海康均使用统一 HttpDigest",
          "HttpDigest.buildAuthorization" in hik_src and "HttpDigest.buildAuthorization" in dahua_src)
    check("D14 40 字节 AttLog 注释与长度一致(reserved 2)", "reserved(2)" in zk_src and "reserved(3)" not in zk_src)

    # ---- D-16：设备页“测试”按模式路由 ----
    dev = readf(os.path.join("att-frontend", "src", "views", "DeviceList.vue"))
    check("D16 行内测试入口改走 testRow 且按模式路由",
          'v-perm="\'device.edit\'"' in next((ln for ln in dev.splitlines() if '@click="testRow(row)"' in ln), "")
          and "row.pullMode === 'HIK' || row.pullMode === 'DAHUA'" in dev
          and "testRow" in dev)


def group_pattern_analysis(admin, viewer):
    """[Z] 异常模式扩容：部门聚集 / 规则健康度 / 固定周几 / 设备漏采 + 统一提示结构。

    这些是"把报表变预警"的判断，报错会浪费排查时间、漏掉会掩盖规则配错或设备漏采：
      - 每项必须有 scope/kind/subject/detail（前端按它渲染，不靠猜）；
      - 系统级（规则/部门/周几/设备）排在个人名单之前；
      - 设备漏采必须在"有打卡数据的工作日"计空档，不能把整体断网日算成设备故障；
      - 只提示不改判定：调用前后同一天待处置行数/缺卡合计不变；
      - 同权 daily.view（VIEWER 可看）。
    """
    print("\n[Z] 异常模式扩容")
    st, r = api("/api/daily/analysis?date=2026-12-14", token=admin)
    items = r.get("data") or []
    check("admin 取异常模式成功", st == 200 and r.get("code") == 200, f"status={st} {str(r)[:160]}")
    check("返回提示项列表", isinstance(items, list) and len(items) > 0, len(items) if isinstance(items, list) else items)
    check("每条提示字段完整（scope/kind/subject/detail）",
          all(isinstance(x, dict) and x.get("scope") and x.get("kind") and x.get("subject") and x.get("detail")
              for x in items), items[:2])
    kinds = {x.get("kind") for x in items}
    check("基线数据命中部门异常聚集", "DEPT_CLUSTER" in kinds, sorted(kinds))
    dept_items = [x for x in items if x.get("kind") == "DEPT_CLUSTER"]
    check("部门聚集详情含样本与全公司对照",
          all("人天" in x["detail"] and "全公司" in x["detail"] for x in dept_items), dept_items[:1])
    check("部门聚集最多 3 条", len(dept_items) <= 3, len(dept_items))
    person = [x for x in items if x.get("scope") == "PERSON"]
    check("个人提示保留旧字段 attNumber/personName",
          all(x.get("attNumber") and x.get("personName") for x in person) if person else True, person[:1])
    sys_idx = [i for i, x in enumerate(items) if x.get("scope") in ("RULE", "DEPT", "WEEKDAY", "DEVICE")]
    per_idx = [i for i, x in enumerate(items) if x.get("scope") == "PERSON"]
    check("系统级预警排在个人名单之前",
          not sys_idx or not per_idx or max(sys_idx) < min(per_idx),
          f"sys={sys_idx[:5]} person={per_idx[:5]}")

    # 只提示不改判定
    _, before = api("/api/daily/page?date=2026-12-14&size=500&handled=0", token=admin)
    b_rows = (before.get("data") or {}).get("records") or []
    api("/api/daily/analysis?date=2026-12-14", token=admin)
    _, after = api("/api/daily/page?date=2026-12-14&size=500&handled=0", token=admin)
    a_rows = (after.get("data") or {}).get("records") or []
    check("分析不改变判定结果（待处置行数与缺卡合计不变）",
          len(b_rows) == len(a_rows)
          and sum((x.get("missingCount") or 0) for x in b_rows) == sum((x.get("missingCount") or 0) for x in a_rows),
          f"{len(b_rows)}/{len(a_rows)}")

    st, r = api("/api/daily/analysis?date=2026-12-14", token=viewer)
    check("VIEWER 可查看异常模式（daily.view）", st == 200 and r.get("code") == 200, f"status={st}")

    # 设备漏采：造 3 天上午历史 + 之后有数据但该机器仅下午一条记录
    subj = q1("SELECT att_number FROM att_person WHERE deleted=0 AND status=1 ORDER BY id LIMIT 1")
    name = q1("SELECT name FROM att_person WHERE att_number=?", (subj,))
    dept = q1("SELECT department FROM att_person WHERE att_number=?", (subj,)) or ""
    exec_sql("DELETE FROM att_record WHERE machine_no IN ('RG_NEW9','RG_OTHER')")
    for d in ("2026-11-24", "2026-11-25", "2026-11-26"):
        exec_sql("INSERT INTO att_record(person_name,att_number,department,punch_time,source,machine_no) "
                 "VALUES(?,?,?,?,'DEVICE','RG_NEW9')", (name, subj, dept, d + " 08:10:00"))
    exec_sql("INSERT INTO att_record(person_name,att_number,department,punch_time,source,machine_no) "
             "VALUES(?,?,?,?,'DEVICE','RG_NEW9')", (name, subj, dept, "2026-12-03 17:40:00"))
    try:
        st, r = api("/api/daily/analysis?date=2026-12-14", token=admin)
        dev = [x for x in (r.get("data") or []) if x.get("kind") == "DEVICE_MISSING"]
        hit = [x for x in dev if "RG_NEW9" in str(x.get("subject"))]
        check("设备漏采被识别（RG_NEW9）", len(hit) >= 1, [x.get("subject") for x in dev])
        if hit:
            d = str(hit[0].get("detail"))
            check("漏采提示 scope=DEVICE", hit[0].get("scope") == "DEVICE", hit[0].get("scope"))
            check("漏采详情含上午时段与有数据工作日口径", "06:00–11:00" in d and "有打卡数据的工作日" in d, d)
            check("漏采详情回报空档期非上午记录", "仍有 1 条非上午时段记录" in d, d)
    finally:
        exec_sql("DELETE FROM att_record WHERE machine_no IN ('RG_NEW9','RG_OTHER')")
    st, r = api("/api/daily/analysis?date=2026-12-14", token=admin)
    left = [x for x in (r.get("data") or []) if "RG_NEW9" in str(x.get("subject"))]
    check("清理测试记录后漏采提示消失", len(left) == 0, left[:1])


def group_import_reconcile(admin, viewer):
    """[AA] 导入后自动对账：本次文件 vs 设备推送原始记录（source=DEVICE）。

    对账结论直接决定 HR 要不要补导，错了比没有更糟：
      - 60 秒容差内算同一笔（导出只到分钟不会假差异）；重复跳过（库里已有）的行仍算文件侧有；
      - 「文件有卡、设备没有」只在当天有设备原始记录的日期判定，设备整体没推送的日子不刷屏；
      - 只读：对账不改导入条数、不改设备原始记录；
      - 范围内没有设备记录时明确 NO_DEVICE_DATA，不伪造差异。
    """
    print("\n[AA] 导入后自动对账")
    import tempfile
    p1 = qall("SELECT att_number, name, department FROM att_person WHERE deleted=0 AND status=1 ORDER BY id LIMIT 1")[0]
    p2 = qall("SELECT att_number, name, department FROM att_person WHERE deleted=0 AND status=1 AND att_number<>? ORDER BY id LIMIT 1",
              (p1["att_number"],))[0]
    att1, name1, dept1 = p1["att_number"], p1["name"], p1["department"] or ""
    att2, name2, dept2 = p2["att_number"], p2["name"], p2["department"] or ""

    exec_sql("DELETE FROM att_record WHERE machine_no IN ('RG-REC-A','RG-REC-B')")
    # 设备原始记录：07-14 两笔 + 07-15 一笔（p1）、07-14 一笔（p2）
    dev_rows = [
        (name1, att1, dept1, "2025-07-14 08:05:00", "RG-REC-A"),
        (name1, att1, dept1, "2025-07-14 17:30:00", "RG-REC-A"),
        (name1, att1, dept1, "2025-07-15 08:01:00", "RG-REC-A"),
        (name2, att2, dept2, "2025-07-14 07:55:00", "RG-REC-B"),
    ]
    for nm, att, dept, t, m in dev_rows:
        exec_sql("INSERT INTO att_record(person_name,att_number,department,punch_time,source,machine_no) "
                 "VALUES(?,?,?,?,'DEVICE',?)", (nm, att, dept, t, m))

    tmp = tempfile.mkdtemp(prefix="recon")
    path = tmp + "/recon.csv"
    csv(path, HEADER + "\n"
        + f"{dept1},{name1},{att1},2025-07-14 08:05:00,上班签到,RG-REC-A,1,1,0,面部,1001,0,36\n"   # 库内已有 → 重复跳过，仍算文件侧 → 匹配
        + f"{dept1},{name1},{att1},2025-07-14 13:05:00,上班签到,RG-REC-A,1,1,0,面部,1001,0,36\n"   # 文件有、设备没有
        + f"{dept1},{name1},{att1},2025-07-15 08:01:40,上班签到,RG-REC-A,1,1,0,面部,1001,0,36\n"   # 与 08:01:00 差 40 秒 → 容差匹配
        + f"{dept1},{name1},{att1},2025-07-16 08:10:00,上班签到,RG-REC-A,1,1,0,面部,1001,0,36\n"   # 07-16 无设备数据 → 不判差异
        + f"{dept1},{name1},,2025-07-14 08:30:00,上班签到,RG-REC-A,1,1,0,面部,1001,0,36\n")        # 缺考勤号 → 不进入文件侧

    r = upload(path, admin)
    d = r.get("data") or {}
    batch = d.get("batchNo")
    check("含对账结果的导入成功", r.get("code") == 200 and d.get("importedRows") == 3, r if r.get("code") != 200 else d.get("importedRows"))
    check("重复行与缺考勤号行照常计数", d.get("duplicateRows") == 1 and d.get("invalidRows") == 1,
          f"dup={d.get('duplicateRows')} invalid={d.get('invalidRows')}")
    rc = d.get("reconcile") or {}
    check("对账状态 COMPARED 且窗口取文件日期范围",
          rc.get("status") == "COMPARED" and rc.get("startDate") == "2025-07-14" and rc.get("endDate") == "2025-07-16", rc.get("status"))
    check("文件/设备/匹配条数正确（含重复行与容差匹配）",
          rc.get("fileRows") == 4 and rc.get("deviceRows") == 4 and rc.get("matchedRows") == 2,
          f"file={rc.get('fileRows')} dev={rc.get('deviceRows')} matched={rc.get('matchedRows')}")
    check("设备有卡文件没有 = 2 条（17:30 与另一人 07:55）",
          rc.get("deviceOnlyCount") == 2 and len(rc.get("deviceOnly") or []) == 2,
          rc.get("deviceOnlyCount"))
    check("文件有卡设备没有 = 1 条（13:05；07-16 无设备数据不判差异）",
          rc.get("fileOnlyCount") == 1 and len(rc.get("fileOnly") or []) == 1, rc.get("fileOnlyCount"))
    check("有设备数据的日期 = 2、未覆盖日期 = 1",
          rc.get("deviceActiveDays") == 2 and rc.get("fileUncoveredDays") == 1,
          f"active={rc.get('deviceActiveDays')} uncovered={rc.get('fileUncoveredDays')}")
    dev_only = rc.get("deviceOnly") or []
    file_only = rc.get("fileOnly") or []
    check("设备差异明细字段与排序（按时间升序）",
          len(dev_only) == 2 and dev_only[0].get("attNumber") == att2
          and dev_only[0].get("punchTime") == "2025-07-14 07:55:00"
          and dev_only[1].get("punchTime") == "2025-07-14 17:30:00"
          and dev_only[1].get("machineNo") == "RG-REC-A"
          and dev_only[1].get("personName") == name1 and dev_only[1].get("department") == dept1,
          dev_only)
    check("文件差异明细含时间/机器号/部门",
          len(file_only) == 1 and file_only[0].get("punchTime") == "2025-07-14 13:05:00"
          and file_only[0].get("machineNo") == "RG-REC-A" and file_only[0].get("personName") == name1,
          file_only)
    # 只读：设备原始记录仍 4 条，未被改动
    n_dev = q1("SELECT COUNT(*) FROM att_record WHERE machine_no IN ('RG-REC-A','RG-REC-B') AND source='DEVICE'")
    check("对账不改设备原始记录", n_dev == 4, f"device={n_dev}")
    if batch:
        exec_sql("DELETE FROM att_record WHERE import_batch=?", (batch,))
    exec_sql("DELETE FROM att_record WHERE machine_no IN ('RG-REC-A','RG-REC-B')")

    # 范围内无设备原始记录：明确 NO_DEVICE_DATA，不伪造差异
    path2 = tmp + "/recon2.csv"
    csv(path2, HEADER + "\n"
        + f"{dept1},{name1},{att1},2025-08-04 08:10:00,上班签到,RG-REC-A,1,1,0,面部,1001,0,36\n")
    r2 = upload(path2, admin)
    d2 = r2.get("data") or {}
    rc2 = d2.get("reconcile") or {}
    check("无设备记录时状态 NO_DEVICE_DATA",
          rc2.get("status") == "NO_DEVICE_DATA" and rc2.get("deviceOnlyCount") == 0 and rc2.get("fileOnlyCount") == 0
          and rc2.get("fileUncoveredDays") == 1, rc2.get("status"))
    check("无设备记录时导入不受影响", d2.get("importedRows") == 1, d2.get("importedRows"))
    if d2.get("batchNo"):
        exec_sql("DELETE FROM att_record WHERE import_batch=?", (d2.get("batchNo"),))

    # 前端静态检查：导入页必须展示对账结论与两类差异，不能只返回接口不展示
    try:
        with open(os.path.join(os.path.dirname(WORK), "att-frontend", "src", "views", "Import.vue"),
                  "r", encoding="utf-8") as f:
            vue = f.read()
    except OSError:
        vue = ""
    check("导入页展示自动对账区块", "自动对账" in vue and "value.reconcile" in vue and "rc.status" in vue, "缺少展示")
    check("导入页分别列出设备有/文件有差异",
          "设备有卡、文件没有" in vue and "文件有卡、设备没有" in vue and "deviceOnly" in vue and "fileOnly" in vue)
    check("导入页处理无设备原始记录状态", "NO_DEVICE_DATA" in vue and "没" in vue)


def group_import_owner_i5(admin, manager, viewer):
    """[AB] 导入批次归属（上传人可见性）+ 页脚版权配置 + I5 姓名候选与归属纠正。

    三处都有"越权/误伤"风险：
      - 批次列表与撤销/归属纠正只看登录态的上传人，非超管看不到也动不了别人的批次；
      - 版权信息可自定义但仅超管可改，留空回默认且系统名称变更时默认文案跟随；
      - I5 只给候选不自动改归属，点选后仅移动本批该占位考勤号的记录，目标已有同时间打卡按重复合并。
    """
    import datetime
    import tempfile
    print("\n[AB] 导入归属 / 版权页脚 / I5 归属候选")

    # ---------- 1) 批次归属：非超管只看/只撤自己的 ----------
    people = qall("SELECT id, att_number, name, department FROM att_person "
                  "WHERE deleted=0 AND status=1 ORDER BY id LIMIT 2")
    p1, p2 = people[0], people[1]
    att1, name1, dept1 = p1["att_number"], p1["name"], p1["department"] or ""
    att2, name2, dept2 = p2["att_number"], p2["name"], p2["department"] or ""
    tmp = tempfile.mkdtemp(prefix="owner")

    exec_sql("DELETE FROM att_record WHERE machine_no IN ('RG-OWN-A','RG-OWN-B')")
    pa = tmp + "/own-a.csv"
    csv(pa, HEADER + "\n" + f"{dept1},{name1},{att1},2025-11-05 09:01:00,上班签到,RG-OWN-A,1,1,0,面部,1001,0,36\n")
    rA = upload(pa, admin)
    dA = rA.get("data") or {}
    bA = dA.get("batchNo")
    pb = tmp + "/own-b.csv"
    csv(pb, HEADER + "\n" + f"{dept2},{name2},{att2},2025-11-05 09:02:00,上班签到,RG-OWN-B,1,1,0,面部,1001,0,36\n")
    rB = upload(pb, manager)
    dB = rB.get("data") or {}
    bB = dB.get("batchNo")
    check("管理员与考勤管理员各自导入成功", dA.get("importedRows") == 1 and dB.get("importedRows") == 1,
          f"A={dA.get('importedRows')} B={dB.get('importedRows')}")
    check("记录写入 import_user 上传人",
          q1("SELECT import_user FROM att_record WHERE import_batch=?", (bA,)) == "admin"
          and q1("SELECT import_user FROM att_record WHERE import_batch=?", (bB,)) == "manager")

    st, r = api("/api/record/importBatches?limit=100", token=admin)
    adminRows = r.get("data") or []
    adminNos = [x.get("batchNo") for x in adminRows]
    check("超管可见全部批次（含管理员与考勤管理员上传的）", bA in adminNos and bB in adminNos,
          f"A={bA in adminNos} B={bB in adminNos} n={len(adminNos)}")
    rowA = next((x for x in adminRows if x.get("batchNo") == bA), {})
    check("批次列表带导入人字段", rowA.get("importUser") == "admin", rowA.get("importUser"))

    st, r = api("/api/record/importBatches?limit=100", token=manager)
    mgrRows = r.get("data") or []
    mgrNos = [x.get("batchNo") for x in mgrRows]
    check("非超管只能看到自己上传的批次", bB in mgrNos and bA not in mgrNos, f"mine={bB in mgrNos} other={bA in mgrNos}")
    check("非超管批次列表不泄露他人导入人", all((x.get("importUser") or "") == "manager" for x in mgrRows),
          [x.get("importUser") for x in mgrRows][:3])

    st, r = api("/api/record/rollbackBatch", "POST", {"batchNo": bA, "remark": "越权测试"}, token=manager)
    check("非超管撤销他人批次被拒(业务码403)", r.get("code") == 403 and "自己" in (r.get("msg") or ""),
          f"st={st} code={r.get('code')} msg={r.get('msg')}")
    check("被拒后他人批次记录未被删除", q1("SELECT COUNT(*) FROM att_record WHERE import_batch=?", (bA,)) == 1)

    st, r = api("/api/record/rollbackBatch", "POST", {"batchNo": bB, "remark": "本人撤销"}, token=manager)
    check("非超管可撤销自己上传的批次", r.get("code") == 200 and (r.get("data") or {}).get("deletedRecords") == 1, r.get("msg"))
    st, r = api("/api/record/rollbackBatch", "POST", {"batchNo": bA, "remark": "超管撤销"}, token=admin)
    check("超管可撤销任意批次", r.get("code") == 200 and (r.get("data") or {}).get("deletedRecords") == 1, r.get("msg"))

    # ---------- 2) 页脚版权配置 ----------
    year = datetime.date.today().year
    st, r = api("/api/config/public")
    d = r.get("data") or {}
    check("公开配置含系统名称/默认版权/自定义标记",
          d.get("systemName") == "考勤系统" and d.get("copyright") == f"© {year} 考勤系统 版权所有"
          and d.get("copyrightCustom") is False, d)
    st, r = api("/api/config/system", "PUT", {"systemName": "越权", "copyright": "越权版权"}, token=manager)
    check("非超管不能改版权信息", st == 403 or r.get("code") == 403, f"st={st} code={r.get('code')}")

    st, r = api("/api/config/system", "PUT",
                {"systemName": "版权回归系统", "copyright": "版权所有 © 回归单位 2026"}, token=admin)
    check("超管保存自定义版权", r.get("code") == 200 and (r.get("data") or {}).get("copyright") == "版权所有 © 回归单位 2026"
          and (r.get("data") or {}).get("copyrightCustom") is True, r.get("data"))
    pub = api("/api/config/public")[1].get("data") or {}
    check("公开接口返回自定义版权", pub.get("copyright") == "版权所有 © 回归单位 2026" and pub.get("copyrightCustom") is True, pub)

    st, r = api("/api/config/system", "PUT", {"systemName": "版权回归系统", "copyright": "长" * 101}, token=admin)
    check("版权超长被拒(400)", r.get("code") == 400 and "最长" in (r.get("msg") or ""), r.get("msg"))

    # 老客户端只传 systemName：不覆盖已有自定义版权
    st, r = api("/api/config/system", "PUT", {"systemName": "版权回归系统2"}, token=admin)
    dd = r.get("data") or {}
    check("只改系统名称不影响已自定义版权",
          r.get("code") == 200 and dd.get("copyright") == "版权所有 © 回归单位 2026" and dd.get("copyrightCustom") is True, dd)

    st, r = api("/api/config/system", "PUT", {"systemName": "版权回归系统", "copyright": ""}, token=admin)
    dd = r.get("data") or {}
    check("留空恢复默认版权并跟随系统名称",
          r.get("code") == 200 and dd.get("copyright") == f"© {year} 版权回归系统 版权所有"
          and dd.get("copyrightCustom") is False, dd)

    api("/api/config/system", "PUT", {"systemName": "考勤系统", "copyright": ""}, token=admin)  # 还原
    pub = api("/api/config/public")[1].get("data") or {}
    check("还原后默认版权回到考勤系统", pub.get("copyright") == f"© {year} 考勤系统 版权所有"
          and pub.get("systemName") == "考勤系统", pub)

    # ---------- 2.1) 自定义 LOGO 配置 ----------
    import base64
    PNG_1PX = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
    pub = api("/api/config/public")[1].get("data") or {}
    check("默认公开配置无自定义 LOGO", pub.get("logo") == "", str(pub.get("logo"))[:60])
    st, r = api("/api/config/system", "PUT",
                {"systemName": "考勤系统", "logo": "data:image/svg+xml;base64,PHN2Zz48L3N2Zz4="}, token=admin)
    check("SVG LOGO 被拒(400)", r.get("code") == 400 and "PNG" in (r.get("msg") or ""), r.get("msg"))
    st, r = api("/api/config/system", "PUT",
                {"systemName": "考勤系统", "logo": "data:image/png;base64," + base64.b64encode(b"not an image").decode()},
                token=admin)
    check("魔数不符的 LOGO 被拒(400)", r.get("code") == 400 and "格式不符" in (r.get("msg") or ""), r.get("msg"))
    st, r = api("/api/config/system", "PUT", {"systemName": "考勤系统", "logo": PNG_1PX}, token=manager)
    check("非超管不能改 LOGO", st == 403 or r.get("code") == 403, f"st={st} code={r.get('code')}")
    st, r = api("/api/config/system", "PUT", {"systemName": "考勤系统", "logo": PNG_1PX}, token=admin)
    check("超管保存合法 PNG LOGO", r.get("code") == 200 and (r.get("data") or {}).get("logo") == PNG_1PX, r.get("msg"))
    pub = api("/api/config/public")[1].get("data") or {}
    check("公开接口下发自定义 LOGO", pub.get("logo") == PNG_1PX, str(pub.get("logo"))[:60])
    st, r = api("/api/config/system", "PUT", {"systemName": "考勤系统"}, token=admin)
    check("只改系统名称不影响已存 LOGO",
          r.get("code") == 200 and (r.get("data") or {}).get("logo") == PNG_1PX, r.get("msg"))
    st, r = api("/api/config/system", "PUT", {"systemName": "考勤系统", "logo": ""}, token=admin)
    check("清空 LOGO 后仅返回空串",
          r.get("code") == 200 and (r.get("data") or {}).get("logo") == "", r.get("msg"))
    pub = api("/api/config/public")[1].get("data") or {}
    check("还原后公开接口 LOGO 为空", pub.get("logo") == "", str(pub.get("logo"))[:60])
    audit = q1("SELECT detail FROM att_op_log WHERE action='SYSTEM_CONFIG' AND detail LIKE '%LOGO:已清除%' ORDER BY id DESC LIMIT 1")
    check("LOGO 审计只记状态不含 base64", bool(audit) and "base64" not in audit, audit)

    # ---------- 3) I5 姓名模糊匹配候选与归属纠正 ----------
    exec_sql("DELETE FROM att_record WHERE att_number IN ('RG-9001','RG-9002') OR import_batch='RG-SEED-B'")
    exec_sql("DELETE FROM att_person WHERE att_number IN ('RG-9001','RG-9002')")

    spaced = name1[0] + " " + name1[1:]
    p1c = tmp + "/i5a.csv"
    csv(p1c, HEADER + "\n" + f"{dept1},{spaced},RG-9001,2025-11-12 09:03:00,上班签到,RG-I5A,1,1,0,面部,1001,0,36\n")
    r = upload(p1c, admin)
    d = r.get("data") or {}
    b1 = d.get("batchNo")
    groups = d.get("unmatchedGroups") or []
    check("未建档考勤号形成归属待确认分组（数据已入库不丢）",
          d.get("importedRows") == 1 and len(groups) == 1 and groups[0].get("attNumber") == "RG-9001"
          and groups[0].get("rowCount") == 1 and groups[0].get("importedRows") == 1, groups)
    cands = (groups[0].get("candidates") or []) if groups else []
    hit = next((c for c in cands if c.get("attNumber") == att1), None)
    check("候选命中归一化同名的档案人员", hit is not None and hit.get("reason") == "同名"
          and hit.get("score") == 1.0 and hit.get("personName") == name1, cands)
    check("候选最多 3 个且带原因/分值", len(cands) <= 3 and all(c.get("reason") and c.get("score") for c in cands), cands)
    check("候选不含占位考勤号自身（同名占位不得挤掉真实候选）",
          all(c.get("attNumber") != "RG-9001" for c in cands), cands)
    check("占位人员已建立、记录挂在占位考勤号下",
          q1("SELECT deleted FROM att_person WHERE att_number='RG-9001'") == 0
          and q1("SELECT COUNT(*) FROM att_record WHERE att_number='RG-9001' AND import_batch=?", (b1,)) == 1)

    st, r = api("/api/record/reassignImport", "POST",
                {"batchNo": b1, "fromAttNumber": "RG-9001", "toAttNumber": att1}, token=manager)
    check("非超管不能纠正他人批次的归属(业务码403)", r.get("code") == 403, f"st={st} code={r.get('code')}")
    check("被拒后记录仍在占位考勤号",
          q1("SELECT COUNT(*) FROM att_record WHERE att_number='RG-9001' AND import_batch=?", (b1,)) == 1)

    st, r = api("/api/record/reassignImport", "POST",
                {"batchNo": b1, "fromAttNumber": "RG-9001", "toAttNumber": att1}, token=admin)
    rr = r.get("data") or {}
    check("归属纠正成功：移动 1 条、无重复、占位人员清理",
          r.get("code") == 200 and rr.get("movedRecords") == 1 and rr.get("mergedDuplicates") == 0
          and rr.get("personDeleted") is True and rr.get("toAttNumber") == att1
          and rr.get("toPersonName") == name1, rr)
    moved = qall("SELECT att_number, person_name, department, import_batch FROM att_record WHERE import_batch=?", (b1,))
    check("记录已改挂目标人员且批次号保留",
          len(moved) == 1 and moved[0]["att_number"] == att1 and moved[0]["person_name"] == name1
          and moved[0]["department"] == dept1, moved)
    check("占位人员已软删除", q1("SELECT deleted FROM att_person WHERE att_number='RG-9001'") == 1)
    st, r = api("/api/record/reassignImport", "POST",
                {"batchNo": b1, "fromAttNumber": "RG-9001", "toAttNumber": att1}, token=admin)
    check("重复归属被拒(400)", r.get("code") == 400 and "没有考勤号" in (r.get("msg") or ""), r.get("msg"))

    # 场景 B：目标已有同一时刻打卡 → 按重复合并（删占位记录，不重复入库）
    spaced2 = name2[0] + " " + name2[1:]
    exec_sql("INSERT INTO att_record(person_id,person_name,att_number,department,punch_time,source,import_batch) "
             "VALUES(?,?,?,?,?,'MANUAL','RG-SEED-B')",
             (p2["id"], name2, att2, dept2, "2025-11-13 09:04:00"))
    p2c = tmp + "/i5b.csv"
    csv(p2c, HEADER + "\n" + f"{dept2},{spaced2},RG-9002,2025-11-13 09:04:00,上班签到,RG-I5B,1,1,0,面部,1001,0,36\n")
    r = upload(p2c, admin)
    d2 = r.get("data") or {}
    b2 = d2.get("batchNo")
    g2 = d2.get("unmatchedGroups") or []
    check("第二组同样给出候选", len(g2) == 1 and g2[0].get("attNumber") == "RG-9002"
          and any(c.get("attNumber") == att2 for c in (g2[0].get("candidates") or [])), g2)
    st, r = api("/api/record/reassignImport", "POST",
                {"batchNo": b2, "fromAttNumber": "RG-9002", "toAttNumber": att2}, token=admin)
    rr = r.get("data") or {}
    check("目标已有同时间打卡时合并重复（移动0、合并1、清理占位）",
          r.get("code") == 200 and rr.get("movedRecords") == 0 and rr.get("mergedDuplicates") == 1
          and rr.get("personDeleted") is True, rr)
    check("本批占位记录已删除、目标原有记录仍只有一条",
          q1("SELECT COUNT(*) FROM att_record WHERE import_batch=?", (b2,)) == 0
          and q1("SELECT COUNT(*) FROM att_record WHERE att_number=? AND punch_time=?",
                 (att2, "2025-11-13 09:04:00")) == 1)

    # 清理测试数据
    exec_sql("DELETE FROM att_record WHERE import_batch IN (?,?, 'RG-SEED-B')", (b1, b2))
    exec_sql("DELETE FROM att_person WHERE att_number IN ('RG-9001','RG-9002')")
    exec_sql("DELETE FROM att_record WHERE machine_no IN ('RG-OWN-A','RG-OWN-B','RG-I5A','RG-I5B')")

    # ---------- 前端静态检查 ----------
    def readf(rel):
        try:
            with open(os.path.join(os.path.dirname(WORK), "att-frontend", rel), "r", encoding="utf-8") as f:
                return f.read()
        except OSError:
            return ""
    layout = readf("src/components/Layout.vue")
    login = readf("src/views/Login.vue")
    syscfg = readf("src/views/SystemConfig.vue")
    imp = readf("src/views/Import.vue")
    api_js = readf("src/api/index.js")
    check("布局含页脚与版权刷新", "app-footer" in layout and "footerText" in layout and "att-config-updated" in layout)
    check("登录页含版权页脚", "login-copyright" in login and "footerText" in login)
    check("系统设置含版权字段与默认语义", "版权信息" in syscfg and "copyrightCustom" in syscfg and "att-config-updated" in syscfg)
    check("导入页含归属候选与纠正调用", "姓名相近候选" in imp and "applyReassign" in imp and "reassignImport" in api_js)
    check("导入页批次列表展示导入人并说明可见范围", "导入人" in imp and "仅列出本账号上传" in imp)


class ZkMockServer:
    """本地模拟智慧云考勤接口（仅 GetApiVersion / Login / DepartGetUserAttendPageList）。"""

    def __init__(self, rows):
        import base64
        import http.server
        import threading
        self.rows = rows
        self.login_calls = 0
        outer = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def _send(self, obj, status=200):
                b = json.dumps(obj, ensure_ascii=False).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json;charset=utf-8")
                self.send_header("Content-Length", str(len(b)))
                self.end_headers()
                self.wfile.write(b)

            def do_GET(self):
                if self.path.startswith("/v1/SystemModule/GetApiVersion"):
                    self._send({"Code": 200, "timestamp": "1700000000000"})
                else:
                    self._send({"Code": 404, "Description": "not found"}, 404)

            def do_POST(self):
                n = int(self.headers.get("Content-Length") or 0)
                if n:
                    self.rfile.read(n)
                if self.path.startswith("/v1/SystemModule/Login"):
                    outer.login_calls += 1
                    exp = int(time.time()) + 36000
                    h = base64.urlsafe_b64encode(b'{"alg":"none"}').decode().rstrip("=")
                    p = base64.urlsafe_b64encode(
                        json.dumps({"exp": exp}).encode("utf-8")).decode().rstrip("=")
                    self._send({"code": 200, "data": {"token": h + "." + p + ".sig"}})
                elif self.path.startswith("/v1/LeaveApplication/DepartGetUserAttendPageList"):
                    self._send({"code": 200, "data": {
                        "dataSource": outer.rows, "totalItemCount": len(outer.rows),
                        "pageCount": 1, "pageIndex": 1}})
                else:
                    self._send({"Code": 404}, 404)

        self.httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.httpd.server_address[1]
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.daemon = True

    def start(self):
        self.thread.start()
        return self

    def stop(self):
        try:
            self.httpd.shutdown()
            self.httpd.server_close()
        except Exception:
            pass


def group_zk_sync(admin, viewer, manager):
    """[ZK] 外部考勤接口同步（方案 B：镜像 + 投影 + 系统设置 UI/接口）"""
    print("\n[ZK] 外部考勤接口同步（镜像表 + 投影 + 配置接口）")
    from datetime import datetime, timedelta
    ts = int(time.time() * 1000) % 100000000
    code = f"ZKRG{ts}"

    try:
        # ---- 1) 权限边界 ----
        st, r = api("/api/config/zkSync", token=viewer)
        check("viewer 读取外部同步配置被拒(403)", st == 403 or r.get("code") == 403,
              f"status={st} code={r.get('code')}")
        st, r = api("/api/config/zkSync", token=manager)
        check("manager 读取外部同步配置被拒(403)", st == 403 or r.get("code") == 403,
              f"status={st} code={r.get('code')}")
        st, r = api("/api/config/zkSync", token=admin)
        data = r.get("data") or {}
        check("admin 读取外部同步配置", st == 200 and r.get("code") == 200
              and "enabled" in data and "passwordSet" in data, r)
        check("配置视图不返回密码字段", "password" not in data, list(data.keys()))
        check("配置视图含镜像保留天数默认180", data.get("retentionDays") == 180, data.get("retentionDays"))
        check("外部同步默认关闭", data.get("enabled") is False, data.get("enabled"))

        # ---- 2) 非法配置校验（失败不落库） ----
        st, r = api("/api/config/zkSync", "PUT", {"baseUrl": "ftp://127.0.0.1:1"}, token=admin)
        check("非法 baseUrl 协议被拒(400)", r.get("code") == 400, r)
        st, r = api("/api/config/zkSync", "PUT",
                    {"enabled": True, "baseUrl": "http://127.0.0.1:1", "username": ""}, token=admin)
        check("启用时缺少账号被拒(400)", r.get("code") == 400, r)
        st, r = api("/api/config/zkSync", "PUT",
                    {"enabled": True, "baseUrl": "http://127.0.0.1:1", "username": "u"}, token=admin)
        check("启用时缺少密码被拒(400)", r.get("code") == 400 and "密码" in (r.get("msg") or ""), r)
        check("校验失败后未误启用", q1("SELECT v FROM att_config WHERE k='zk.sync.enabled'") == "0",
              q1("SELECT v FROM att_config WHERE k='zk.sync.enabled'"))
        st, r = api("/api/config/zkSync", token=admin)
        check("默认地址读取正常", st == 200 and (r.get("data") or {}).get("baseUrl", "").startswith("http"),
              r.get("data"))

        # ---- 3) 启动模拟外部接口，保存配置（密码加密落库、不回显） ----
        t1 = (datetime.now() - timedelta(hours=1)).replace(microsecond=0)
        t2 = (datetime.now() - timedelta(hours=2)).replace(microsecond=0)
        t3 = (datetime.now() - timedelta(hours=3)).replace(microsecond=0)
        tc = (datetime.now() - timedelta(hours=4)).replace(microsecond=0)
        fmt = "%Y-%m-%d %H:%M:%S"
        aid = f"{code}-1"
        mock = ZkMockServer([{
            "attendanceId": aid, "userCode": code, "userName": "外部回归员",
            "departmentName": "回归部门", "attendanceYearMonth": t1.strftime("%Y-%m"),
            "attendanceDate": t1.strftime("%Y-%m-%d"), "workAttendanceDate": t1.strftime(fmt),
            "attendanceStatus": "Normal", "attendanceStatusName": "正常",
            "checkType": "1", "checkTypeName": "上班打卡", "remark": "回归模拟"
        }]).start()
        zk_pwd = "Zk@Test@2026"
        base = f"http://127.0.0.1:{mock.port}"
        try:
            st, r = api("/api/config/zkSync", "PUT", {
                "enabled": False, "baseUrl": base, "username": "JG0012_admin",
                "password": zk_pwd, "lookbackDays": 2, "intervalMin": 10}, token=admin)
            data = r.get("data") or {}
            check("保存外部同步配置成功", st == 200 and r.get("code") == 200, r)
            check("返回 passwordSet=true 且不回显密码",
                  data.get("passwordSet") is True and "password" not in data
                  and zk_pwd not in json.dumps(r, ensure_ascii=False), data)
            enc = q1("SELECT v FROM att_config WHERE k='zk.sync.password'")
            check("密码以 enc:v1 密文落库而非明文",
                  enc and enc.startswith("enc:v1:") and zk_pwd not in (enc or ""), (enc or "")[:24])
            check("审计日志不记录密码",
                  q1("SELECT COUNT(*) FROM att_op_log WHERE detail LIKE ?", ("%" + zk_pwd + "%",)) == 0)
            check("配置字段归一化落库",
                  q1("SELECT v FROM att_config WHERE k='zk.sync.base_url'") == base
                  and q1("SELECT v FROM att_config WHERE k='zk.sync.lookback_days'") == "2"
                  and q1("SELECT v FROM att_config WHERE k='zk.sync.interval_min'") == "10")

            # 留空密码再次保存：不覆盖原密文
            st, r = api("/api/config/zkSync", "PUT", {
                "enabled": False, "baseUrl": base, "username": "JG0012_admin",
                "lookbackDays": 2, "intervalMin": 10}, token=admin)
            data = r.get("data") or {}
            check("密码留空保存不修改密码", r.get("code") == 200 and data.get("passwordSet") is True
                  and q1("SELECT v FROM att_config WHERE k='zk.sync.password'") == enc, r)

            # ---- 3.5) P2-1 安全约束：改地址/账号未重填密码被拒；新目标测试连接不回退旧密码；敏感目标拒绝 ----
            before_login = mock.login_calls
            new_base = f"http://127.0.0.1:{mock.port + 1}"
            st, r = api("/api/config/zkSync", "PUT", {
                "enabled": False, "baseUrl": new_base, "username": "JG0012_admin"}, token=admin)
            check("改地址未重填密码保存被拒(400)",
                  r.get("code") == 400 and "重新填写" in (r.get("msg") or "")
                  and q1("SELECT v FROM att_config WHERE k='zk.sync.base_url'") == base, r)
            st, r = api("/api/config/zkSync", "PUT", {
                "enabled": False, "baseUrl": base, "username": "other_admin"}, token=admin)
            check("改账号未重填密码保存被拒(400)",
                  r.get("code") == 400 and "重新填写" in (r.get("msg") or "")
                  and q1("SELECT v FROM att_config WHERE k='zk.sync.username'") == "JG0012_admin", r)
            st, r = api("/api/config/zkSync/test", "POST", {"baseUrl": new_base}, token=admin)
            check("新地址测试连接不填密码被拒(400)且未发起外连",
                  r.get("code") == 400 and "重新填写" in (r.get("msg") or "")
                  and mock.login_calls == before_login, r)
            st, r = api("/api/config/zkSync/test", "POST", {"baseUrl": "http://169.254.169.254"}, token=admin)
            check("链路本地地址测试连接被拒(400)",
                  r.get("code") == 400 and mock.login_calls == before_login, r)
            st, r = api("/api/config/zkSync", "PUT", {
                "enabled": False, "baseUrl": "http://169.254.169.254",
                "username": "JG0012_admin", "password": zk_pwd}, token=admin)
            check("链路本地地址保存被拒(400)",
                  r.get("code") == 400 and q1("SELECT v FROM att_config WHERE k='zk.sync.base_url'") == base, r)

            # ---- 4) 测试连接（使用已保存密文解密回退）----
            st, r = api("/api/config/zkSync/test", "POST", {}, token=admin)
            data = r.get("data") or {}
            check("测试连接成功（留空回退已保存账号密码）",
                  r.get("code") == 200 and data.get("ok") is True and "连接成功" in (data.get("message") or ""),
                  data)
            check("测试连接触发外部登录", mock.login_calls >= 1, mock.login_calls)

            # ---- 4.5) 静态令牌模式：现场 token 测试连接跳过登录；保存后 authMode=token、令牌密文不回显 ----
            before_token_login = mock.login_calls
            st, r = api("/api/config/zkSync/test", "POST", {"token": "Bearer faux.token.value"}, token=admin)
            data = r.get("data") or {}
            check("静态令牌测试连接成功且跳过登录",
                  r.get("code") == 200 and data.get("ok") is True
                  and "令牌" in (data.get("message") or "")
                  and mock.login_calls == before_token_login, r)
            st, r = api("/api/config/zkSync", "PUT", {
                "enabled": False, "baseUrl": base, "username": "JG0012_admin",
                "token": "faux.token.value", "lookbackDays": 2, "intervalMin": 10}, token=admin)
            data = r.get("data") or {}
            check("保存静态令牌 authMode=token 且不回显",
                  r.get("code") == 200 and data.get("tokenSet") is True
                  and data.get("authMode") == "token"
                  and "faux.token.value" not in json.dumps(r, ensure_ascii=False), r)
            tok_enc = q1("SELECT v FROM att_config WHERE k='zk.sync.token'")
            check("令牌以 enc:v1 密文落库", tok_enc and tok_enc.startswith("enc:v1:")
                  and "faux.token.value" not in (tok_enc or ""), (tok_enc or "")[:24])
            # 清除令牌回到密码模式
            st, r = api("/api/config/zkSync", "PUT", {"token": "__CLEAR__"}, token=admin)
            data = r.get("data") or {}
            check("清除令牌回到 password 模式",
                  r.get("code") == 200 and data.get("tokenSet") is False
                  and data.get("authMode") == "password", r)

            # ---- 5) 启用并立即同步：镜像入库 + 投影 ----
            st, r = api("/api/config/zkSync", "PUT", {
                "enabled": True, "baseUrl": base, "username": "JG0012_admin",
                "lookbackDays": 2, "intervalMin": 10}, token=admin)
            check("启用外部同步", r.get("code") == 200 and (r.get("data") or {}).get("enabled") is True, r)

            def zk_run():
                """立即同步（避开定时调度首轮并发占用：遇 409 稍等重试）"""
                last = None
                for _ in range(20):
                    s, rr = api("/api/config/zkSync/run", "POST", {}, token=admin)
                    last = (s, rr)
                    if not (rr.get("code") == 409 and "尚未结束" in (rr.get("msg") or "")):
                        return last
                    time.sleep(0.5)
                return last

            st, r = zk_run()
            d = r.get("data") or {}
            # 首轮开启时定时调度也可能抢先执行，故按「本轮处理过（新增或原地更新）」判定
            check("立即同步成功", r.get("code") == 200 and d.get("ok") is True, r)
            check("同步统计：拉取≥1、投影已新增或更新",
                  (d.get("fetched") or 0) >= 1
                  and ((d.get("projectedNew") or 0) + (d.get("projectedUpdated") or 0)) >= 1, d)

            mirror = qall("SELECT * FROM att_zk_attendance WHERE attendance_id=?", (aid,))
            check("镜像表落库（含原始 JSON 与状态）",
                  len(mirror) == 1 and mirror[0]["project_state"] == "PROJECTED"
                  and mirror[0]["projected_record_id"]
                  and aid in (mirror[0]["raw_json"] or "")
                  and mirror[0]["remark"] == "回归模拟"
                  and mirror[0]["attendance_status_name"] == "正常", mirror[0] if mirror else None)
            rid = mirror[0]["projected_record_id"] if mirror else None
            rec = qall("SELECT * FROM att_record WHERE id=?", (rid,))
            check("投影到 att_record（source=ZK_API、external_id=attendanceId）",
                  len(rec) == 1 and rec[0]["source"] == "ZK_API"
                  and rec[0]["external_id"] == aid and rec[0]["att_number"] == code
                  and rec[0]["punch_time"] == t1.strftime(fmt), rec[0] if rec else None)
            # 规则窗外的打卡 punch_type 可为空（与导入/设备同口径），关键是不能照抄外部状态
            check("外部状态仅入 raw_status，不一致则按本系统规则重算",
                  bool(rec) and "正常" in (rec[0]["raw_status"] or "")
                  and "上班打卡" in (rec[0]["raw_status"] or "")
                  and (rec[0]["punch_type"] is None or rec[0]["punch_type"] not in ("正常", "Normal")),
                  rec[0] if rec else None)
            person = qall("SELECT * FROM att_person WHERE att_number=?", (code,))
            check("未匹配工号按不覆盖口径自动建占位人员",
                  len(person) == 1 and person[0]["name"] == "外部回归员"
                  and person[0]["department"] == "回归部门"
                  and person[0].get("source") == "ZK_SYNC", person[0] if person else None)

            # ---- 6) 重复同步幂等 ----
            st, r = zk_run()
            d = r.get("data") or {}
            check("再次同步幂等：不新增记录、原地更新",
                  d.get("ok") is True and (d.get("projectedNew") or 0) >= 0
                  and (d.get("mirrorUpdated") or 0) >= 1 and (d.get("projectedUpdated") or 0) >= 1
                  and (d.get("removed") or 0) == 0, d)
            cnt = q1("SELECT COUNT(*) FROM att_record WHERE att_number=?", (code,))
            check("幂等后同人记录数仍为 1", cnt == 1, cnt)
            check("幂等后镜像仍仅 1 行",
                  q1("SELECT COUNT(*) FROM att_zk_attendance WHERE attendance_id=?", (aid,)) == 1)

            # ---- 7) 外部改时间：同 attendanceId 原地更新 ----
            mock.rows[0]["workAttendanceDate"] = t2.strftime(fmt)
            st, r = zk_run()
            nowrow = qall("SELECT * FROM att_record WHERE external_id=?", (aid,))
            check("外部改时间后原地更新同一条投影记录",
                  len(nowrow) == 1 and nowrow[0]["id"] == rid
                  and nowrow[0]["punch_time"] == t2.strftime(fmt), nowrow[0] if nowrow else None)

            # ---- 8) 外部改为未打卡：按 external_id 删除旧投影 ----
            mock.rows[0]["workAttendanceDate"] = "0001-01-01T00:00:00"
            st, r = zk_run()
            check("外部改为未打卡后移除旧投影",
                  q1("SELECT COUNT(*) FROM att_record WHERE external_id=?", (aid,)) == 0,
                  (r.get("data") or {}).get("removed"))
            check("未打卡镜像标记 NO_PUNCH",
                  q1("SELECT project_state FROM att_zk_attendance WHERE attendance_id=?", (aid,)) == "NO_PUNCH")

            # ---- 9) 冲突：目标时间已有其他来源记录时不覆盖 ----
            aid2 = f"{code}-2"
            mock.rows[0]["workAttendanceDate"] = t3.strftime(fmt)
            mock.rows.append({
                "attendanceId": aid2, "userCode": code, "userName": "外部回归员",
                "departmentName": "回归部门", "attendanceDate": tc.strftime("%Y-%m-%d"),
                "workAttendanceDate": tc.strftime(fmt), "attendanceStatusName": "正常"
            })
            exec_sql("INSERT INTO att_record(person_id, person_name, att_number, department, punch_time, "
                     "punch_type, source) VALUES(?,?,?,?,?,?,?)",
                     (person[0]["id"], "外部回归员", code, "回归部门", tc.strftime(fmt), "上班打卡", "MANUAL"))
            st, r = zk_run()
            clash = qall("SELECT * FROM att_record WHERE att_number=? AND punch_time=?", (code, tc.strftime(fmt)))
            check("目标时间冲突时保留其他来源记录且不新增投影",
                  len(clash) == 1 and clash[0]["source"] == "MANUAL"
                  and q1("SELECT COUNT(*) FROM att_record WHERE external_id=?", (aid2,)) == 0,
                  (r.get("data") or {}).get("duplicate"))
            check("冲突镜像标记 DUPLICATE 并留痕",
                  q1("SELECT project_state FROM att_zk_attendance WHERE attendance_id=?", (aid2,)) == "DUPLICATE"
                  and bool(q1("SELECT project_note FROM att_zk_attendance WHERE attendance_id=?", (aid2,))),
                  q1("SELECT project_note FROM att_zk_attendance WHERE attendance_id=?", (aid2,)))
            check("外部补回打卡后原投影恢复",
                  q1("SELECT COUNT(*) FROM att_record WHERE external_id=?", (aid,)) == 1)

            # ---- 9.5) 人工改时间/删除投影联动：外部未变化时同步不覆盖/不复活；过期镜像清理 ----
            cur_rid = q1("SELECT id FROM att_record WHERE external_id=?", (aid,))
            check("恢复后的外部投影记录存在", cur_rid is not None, cur_rid)
            manual_time = (t3 + timedelta(minutes=1)).strftime(fmt)
            st, r = api(f"/api/record/{cur_rid}/time", "PUT", {
                "punchTime": manual_time, "reason": "回归人工改时间"}, token=admin)
            check("人工修改外部投影时间成功",
                  r.get("code") == 200 and (r.get("data") or {}).get("changed") is True, r)
            check("镜像标记 MANUAL_EDITED 并保留投影ID",
                  q1("SELECT project_state FROM att_zk_attendance WHERE attendance_id=?", (aid,)) == "MANUAL_EDITED"
                  and q1("SELECT projected_record_id FROM att_zk_attendance WHERE attendance_id=?", (aid,)) == cur_rid,
                  q1("SELECT project_state, projected_record_id FROM att_zk_attendance WHERE attendance_id=?", (aid,)))
            st, r = zk_run()
            d = r.get("data") or {}
            check("外部时间未变时同步不覆盖人工改时间",
                  (d.get("manualKept") or 0) >= 1
                  and q1("SELECT punch_time FROM att_record WHERE id=?", (cur_rid,)) == manual_time
                  and q1("SELECT project_state FROM att_zk_attendance WHERE attendance_id=?", (aid,)) == "MANUAL_EDITED",
                  d)
            manual_time2 = (t3 + timedelta(minutes=2)).strftime(fmt)
            mock.rows[0]["workAttendanceDate"] = manual_time2
            st, r = zk_run()
            check("外部时间变更后同步恢复更新并转 PROJECTED",
                  q1("SELECT punch_time FROM att_record WHERE id=?", (cur_rid,)) == manual_time2
                  and q1("SELECT project_state FROM att_zk_attendance WHERE attendance_id=?", (aid,)) == "PROJECTED",
                  (r.get("data") or {}).get("projectedUpdated"))
            st, r = api(f"/api/record/{cur_rid}", "DELETE", token=admin)
            check("删除外部投影记录成功", r.get("code") == 200, r)
            check("镜像联动标记 MANUAL_DELETED 并清空投影ID",
                  q1("SELECT project_state FROM att_zk_attendance WHERE attendance_id=?", (aid,)) == "MANUAL_DELETED"
                  and q1("SELECT projected_record_id FROM att_zk_attendance WHERE attendance_id=?", (aid,)) is None,
                  q1("SELECT project_state, projected_record_id FROM att_zk_attendance WHERE attendance_id=?", (aid,)))
            st, r = zk_run()
            d = r.get("data") or {}
            check("外部数据未变时人工删除的投影不被复活",
                  (d.get("manualKept") or 0) >= 1
                  and q1("SELECT COUNT(*) FROM att_record WHERE external_id=?", (aid,)) == 0
                  and q1("SELECT project_state FROM att_zk_attendance WHERE attendance_id=?", (aid,)) == "MANUAL_DELETED",
                  d)
            old_aid = f"{code}-old"
            exec_sql("INSERT INTO att_zk_attendance(attendance_id, raw_json, synced_at, project_state) "
                     "VALUES(?,?,?,?)", (old_aid, "{}", "2000-01-01 00:00:00", "PROJECTED"))
            st, r = zk_run()
            check("过期镜像按保留天数清理（只删镜像表）",
                  q1("SELECT COUNT(*) FROM att_zk_attendance WHERE attendance_id=?", (old_aid,)) == 0
                  and (r.get("data") or {}).get("mirrorPurged", 0) >= 1,
                  (r.get("data") or {}).get("mirrorPurged"))

            # ---- 10) 关闭同步后立即同步被拒(409) ----
            st, r = api("/api/config/zkSync", "PUT", {
                "enabled": False, "baseUrl": base, "username": "JG0012_admin",
                "lookbackDays": 2, "intervalMin": 10}, token=admin)
            check("关闭外部同步", r.get("code") == 200 and (r.get("data") or {}).get("enabled") is False, r)
            st, r = api("/api/config/zkSync/run", "POST", {}, token=admin)
            check("关闭后立即同步被拒(409)", r.get("code") == 409, r)
            st, r = api("/api/config/zkSync", token=admin)
            check("最近同步结果可读取",
                  bool((r.get("data") or {}).get("lastRun"))
                  and isinstance((r.get("data") or {}).get("lastResult"), dict), r.get("data"))
        finally:
            mock.stop()
            try:
                api("/api/config/zkSync", "PUT", {"enabled": False}, token=admin)
            except Exception:
                pass
            time.sleep(1)  # 等可能仍在收尾的定时同步结束，避免清理后回写
            # 清理回归数据（仅限本组唯一前缀）
            exec_sql("DELETE FROM att_record WHERE att_number=? OR external_id LIKE ?", (code, code + "-%"))
            exec_sql("DELETE FROM att_zk_attendance WHERE attendance_id LIKE ?", (code + "-%",))
            exec_sql("DELETE FROM att_person WHERE att_number=?", (code,))
            exec_sql("DELETE FROM att_op_log WHERE target LIKE ? AND detail LIKE ?", ("%考勤%", "%" + code + "%"))
    finally:
        # 保证结束时同步处于关闭状态，并还原默认地址（不残留指向临时模拟端口）
        try:
            api("/api/config/zkSync", "PUT", {
                "enabled": False, "baseUrl": "http://192.0.2.10:5016",
                "username": "JG0012_admin", "password": zk_pwd,
                "lookbackDays": 2, "intervalMin": 10, "retentionDays": 180}, token=admin)
        except Exception:
            pass


def group_task_health_retention(admin, viewer):
    """后台任务健康 + 备份校验台账 + 记录时间索引 + 审计日志保留配置（2026-12-17）。"""
    print("\n[N] 后台任务健康与数据保留")
    tables = [r["name"] for r in qall("SELECT name FROM sqlite_master WHERE type='table'")]
    check("att_task_run 任务台账表存在", "att_task_run" in tables, tables)
    idx_task = [r["name"] for r in qall(
        "SELECT name FROM sqlite_master WHERE type='index' AND tbl_name='att_task_run'")]
    check("idx_task_run_name_time 索引存在", "idx_task_run_name_time" in idx_task, idx_task)
    idx_rec = [r["name"] for r in qall(
        "SELECT name FROM sqlite_master WHERE type='index' AND tbl_name='att_record'")]
    check("idx_record_punch_time 记录时间索引存在", "idx_record_punch_time" in idx_rec, idx_rec)
    plan = qall("EXPLAIN QUERY PLAN SELECT id FROM att_record "
                "WHERE punch_time >= '2026-01-01 00:00:00' AND punch_time <= '2026-01-02 23:59:59'")
    plan_text = " ".join(str(r.get("detail") or "") for r in plan)
    check("日期区间查询命中 idx_record_punch_time", "idx_record_punch_time" in plan_text, plan_text)
    check("审计日志保留天数默认 730 天",
          q1("SELECT v FROM att_config WHERE k='log.oplog.retention_days'") == "730",
          q1("SELECT v FROM att_config WHERE k='log.oplog.retention_days'"))
    n = q1("SELECT COUNT(*) FROM att_task_run WHERE task_name='DB_BACKUP' AND status='SUCCESS'")
    check("启动备份已写入 DB_BACKUP 成功台账", (n or 0) >= 1, f"count={n}")
    check("备份成功消息含完整性校验标记",
          (q1("SELECT COUNT(*) FROM att_task_run WHERE task_name='DB_BACKUP' "
              "AND message LIKE '%完整性 ok%'") or 0) >= 1)

    st, r = api("/api/config/tasks", token=admin)
    check("ADMIN 读取任务健康 200", st == 200 and r.get("code") == 200, r)
    tasks = (r.get("data") or {}).get("tasks") or []
    codes = [t.get("code") for t in tasks]
    check("任务健康包含全部 7 类定时任务",
          set(codes) == {"DB_BACKUP", "DAILY_SUMMARY", "HOLIDAY_ROLLOVER", "OPLOG_PURGE",
                         "DEVICE_OFFLINE", "WHITELIST_PUNCH", "DEVICE_PULL"}, codes)
    backup = next((t for t in tasks if t.get("code") == "DB_BACKUP"), {})
    check("任务健康中 DB_BACKUP 最近状态为 SUCCESS", backup.get("lastStatus") == "SUCCESS", backup)
    check("任务健康字段完整", all(k in backup for k in (
        "lastTime", "failStreak", "stale", "lastSuccessTime", "lastMessage")), backup)
    st, r = api("/api/config/tasks", token=viewer)
    check("VIEWER 读取任务健康被拒(403)", st == 403 or r.get("code") == 403, f"status={st} code={r.get('code')}")

    st, r = api("/api/config/retention", token=admin)
    check("读取保留策略：默认 730 天",
          st == 200 and (r.get("data") or {}).get("oplogRetentionDays") == 730, r)
    for bad in (-1, 99999, "abc"):
        st, r = api("/api/config/retention", "PUT", {"oplogRetentionDays": bad}, token=admin)
        check("保留天数非法值 %r 被拒(400)" % (bad,), st == 400 or r.get("code") == 400,
              f"status={st} code={r.get('code')}")
    check("非法值未改动库中保留天数",
          q1("SELECT v FROM att_config WHERE k='log.oplog.retention_days'") == "730")
    st, r = api("/api/config/retention", "PUT", {"oplogRetentionDays": 365}, token=admin)
    check("保存保留天数 365 成功", st == 200 and (r.get("data") or {}).get("oplogRetentionDays") == 365, r)
    check("保留天数 365 已落库", q1("SELECT v FROM att_config WHERE k='log.oplog.retention_days'") == "365")
    check("保留策略修改写入审计 OPLOG_RETENTION_CONFIG",
          (q1("SELECT COUNT(*) FROM att_op_log WHERE action='OPLOG_RETENTION_CONFIG'") or 0) >= 1)
    st, r = api("/api/config/retention", "PUT", {"oplogRetentionDays": 730}, token=admin)
    check("还原保留天数为 730",
          st == 200 and q1("SELECT v FROM att_config WHERE k='log.oplog.retention_days'") == "730", r)


def main():
    global BASE
    phase = sys.argv[1] if len(sys.argv) > 1 else "phase1"
    if len(sys.argv) > 2:
        BASE = sys.argv[2]

    admin = login(*ADMIN)
    viewer = login(*VIEWER)

    if phase == "phase1":
        group_auth(admin, viewer)
        group_db_baseline()
        group_import(admin)
        group_query(admin, viewer)
        group_daily(admin)
        group_self_service(admin)
        group_fix(admin, viewer)
        group_fix_smart(admin, viewer)
        group_fix_outing_stats(admin, viewer)
        group_device(admin, viewer)
        group_pull_switch(admin)
        group_department(admin, viewer)
        group_export(admin, viewer)
        group_audit(admin)
        group_user_tier(admin)
        group_perm(admin)
        group_person_leave(admin)
        group_whitelist_punch(admin)
        group_sysconfig_devices(admin, login("manager", MANAGER_PWD))
        group_record_time(admin, viewer, login("manager", MANAGER_PWD))
        group_punch_time_switch(admin, login("manager", MANAGER_PWD), viewer)
        group_rule_smart(admin, login("manager", MANAGER_PWD))
        group_person_admin(admin, viewer, login("manager", MANAGER_PWD))
        group_orphan_archive(admin)
        group_consistency(admin, login("manager", MANAGER_PWD))
        group_health_login_audit(admin)
        group_task_health_retention(admin, viewer)
        group_super_ops_single_source(admin, login("manager", MANAGER_PWD))
        group_user_perm_guard()
        group_unhandle(admin, viewer)
        group_import_rollback(admin, viewer)
        group_import_reconcile(admin, viewer)
        group_import_owner_i5(admin, login("manager", MANAGER_PWD), viewer)
        group_rule_sandbox(admin, viewer)
        group_rule_grace_persist(admin)
        group_pattern_analysis(admin, viewer)
        group_zk_sync(admin, viewer, login("manager", MANAGER_PWD))
        group_security_p0_p2(admin, viewer)
        group_device_security_d1d4(admin, viewer)
        group_device_security_d5d9(admin, viewer)
        group_device_security_d10d16(admin, viewer)
        group_explain_static()
        group_mobile_static()
    else:
        # 阶段二：重启后幂等性
        print("\n[J] 重启幂等性")
        n = q1("SELECT COUNT(*) FROM att_record")
        print(f"  记录总数 = {n}")
        lens = qall("SELECT LENGTH(punch_time) L, COUNT(*) n FROM att_record GROUP BY L")
        check("重跑迁移后时间格式仍统一", all(r["L"] == 19 for r in lens), lens)
        dup = q1("SELECT COUNT(*) FROM (SELECT att_number,punch_time FROM att_record "
                 "GROUP BY att_number,punch_time HAVING COUNT(*)>1)")
        check("重启后无重复记录", dup == 0, f"重复组 {dup}")
        idx = [r["name"] for r in qall("SELECT name FROM sqlite_master WHERE type='index' AND tbl_name='att_record'")]
        check("重启后唯一索引仍在", "uq_record_person_time" in idx, idx)
        check("迁移后 AUTO 仍为 0", q1("SELECT COUNT(*) FROM att_record WHERE source='AUTO'") == 0)
        # D-15：重启后存量设备凭据仍为密文（启动迁移幂等）
        plain_cred = q1("SELECT COUNT(*) FROM att_device WHERE "
                        "(comm_key IS NOT NULL AND TRIM(comm_key) != '' AND comm_key NOT LIKE 'enc:v1:%') "
                        "OR (http_pass IS NOT NULL AND TRIM(http_pass) != '' AND http_pass NOT LIKE 'enc:v1:%')")
        check("重启后设备凭据均为密文", plain_cred == 0, f"明文凭据数={plain_cred}")
        # 外部考勤同步（方案 B）：镜像表、投影唯一索引、配置密码密文（重启幂等）
        tables = [r["name"] for r in qall("SELECT name FROM sqlite_master WHERE type='table'")]
        check("att_zk_attendance 镜像表存在", "att_zk_attendance" in tables, tables)
        rec_cols = [r["name"] for r in qall("PRAGMA table_info(att_record)")]
        check("att_record 有 external_id 列", "external_id" in rec_cols, rec_cols)
        rec_idx = [r["name"] for r in qall(
            "SELECT name FROM sqlite_master WHERE type='index' AND tbl_name='att_record'")]
        check("uq_record_external_id 唯一索引存在", "uq_record_external_id" in rec_idx, rec_idx)
        zk_plain = q1("SELECT COUNT(*) FROM att_config WHERE k='zk.sync.password' "
                      "AND v IS NOT NULL AND TRIM(v) != '' AND v NOT LIKE 'enc:v1:%'")
        check("重启后外部同步密码仍为密文", zk_plain == 0, f"明文配置数={zk_plain}")
        check("重启后 zk.sync.token 种子存在",
              q1("SELECT COUNT(*) FROM att_config WHERE k='zk.sync.token'") == 1)
        tok_plain = q1("SELECT COUNT(*) FROM att_config WHERE k='zk.sync.token' "
                       "AND v IS NOT NULL AND TRIM(v) != '' AND v NOT LIKE 'enc:v1:%'")
        check("重启后外部同步令牌仍为密文", tok_plain == 0, f"明文令牌数={tok_plain}")
        check("重启后外部同步默认关闭（回归结束已关闭）",
              (q1("SELECT v FROM att_config WHERE k='zk.sync.enabled'") or "0") in ("0", ""),
              q1("SELECT v FROM att_config WHERE k='zk.sync.enabled'"))
        # 重启后台账与备份：启动备份再次成功留痕，清单含完整性标记
        check("重启后启动备份再次写入 DB_BACKUP 成功台账",
              (q1("SELECT COUNT(*) FROM att_task_run WHERE task_name='DB_BACKUP' AND status='SUCCESS'") or 0) >= 1)
        check("重启后审计日志保留天数仍为 730",
              q1("SELECT v FROM att_config WHERE k='log.oplog.retention_days'") == "730",
              q1("SELECT v FROM att_config WHERE k='log.oplog.retention_days'"))
        bdir = os.environ.get("ATT_BACKUP_DIR")
        if bdir:
            mf = os.path.join(bdir, "backup-manifest.txt")
            check("备份清单文件存在", os.path.isfile(mf), mf)
            if os.path.isfile(mf):
                with open(mf, "r", encoding="utf-8") as f:
                    manifest = f.read()
                check("备份清单含完整性标记与 SHA-256",
                      "integrity=ok" in manifest and "sha256=" in manifest,
                      manifest[-200:])
            import glob
            dbs = glob.glob(os.path.join(bdir, "att-*.db"))
            check("备份目录存在 att-*.db 备份文件", len(dbs) >= 1, dbs[:3])

    passed = sum(1 for _, ok, _ in results if ok)
    failed = [(n, d) for n, ok, d in results if not ok]
    print(f"\n===== {phase}: {passed}/{len(results)} 通过 =====")
    if failed:
        print("失败项：")
        for n, d in failed:
            print(f"  - {n}  {d}")
        sys.exit(1)


if __name__ == "__main__":
    main()
