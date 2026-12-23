#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""请假类型统一管理探针（V1.4）。

验证：管理端增 / 改名 / 启停 / 删除；字典与三端标签跟随字典；
权限（学生不能访问管理端接口）；被申请引用过的类型不能删。

副作用：结尾会调用 scripts/reseed_demo.py 清掉本轮演示学生提交的申请，
再删除测试用类型，使 leave_type 恢复为内置三条。
"""
import json
import os
import subprocess
import sys
import urllib.request
import urllib.error
from datetime import datetime, timedelta

BASE = "http://127.0.0.1:8080/api/v1"
OK, FAIL = "PASS", "FAIL"
results = []


def call(method, path, body=None, token=None):
    url = BASE + path
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            return r.status, json.loads(r.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode("utf-8"))
        except Exception:
            return e.code, {}


def check(name, cond, detail=""):
    results.append((OK if cond else FAIL, name, detail))
    print(("[%s] %s %s" % (OK if cond else FAIL, name, detail)))


def login(u, p="123456"):
    st, b = call("POST", "/auth/login", {"username": u, "password": p})
    return b.get("data", {}).get("token"), b


def dict_types(token):
    st, b = call("GET", "/common/dictionaries", None, token)
    return (b.get("data") or {}).get("leaveTypes") or []


# ---------- 0. 登录 ----------
admin_token, b = login("admin")
check("管理员登录", bool(admin_token), "code=%s" % b.get("code"))
stu_token, b = login("2023001001")
check("学生登录", bool(stu_token), "code=%s" % b.get("code"))
tea_token, b = login("T2023001")
check("教师登录", bool(tea_token), "code=%s" % b.get("code"))

# ---------- 1. 权限 ----------
st, b = call("GET", "/admin/leave-types")
check("未登录访问管理端类型列表被拒", st == 401, "HTTP=%s code=%s" % (st, b.get("code")))
st, b = call("GET", "/admin/leave-types", None, stu_token)
check("学生访问管理端类型列表被拒", st == 403 and b.get("code") == 40301,
      "HTTP=%s code=%s" % (st, b.get("code")))
st, b = call("POST", "/admin/leave-types", {"name": "越权测试"}, stu_token)
check("学生不能新增请假类型", st == 403, "HTTP=%s" % st)

# ---------- 2. 内置三条 ----------
st, b = call("GET", "/admin/leave-types", None, admin_token)
rows = b.get("data") or []
codes = {r.get("code"): r for r in rows}
check("管理端列表含内置三条", all(c in codes for c in ("SICK", "PERSONAL", "OTHER")),
      "codes=%s" % sorted(codes))
check("列表带 usageCount", all(isinstance(r.get("usageCount"), int) for r in rows),
      "SICK usage=%s" % (codes.get("SICK") or {}).get("usageCount"))

# ---------- 3. 新增 ----------
st, b = call("POST", "/admin/leave-types", {"name": "丧假"}, admin_token)
new_id = (b.get("data") or {}).get("id")
new_code = (b.get("data") or {}).get("code")
check("新增类型「丧假」", b.get("code") == 0 and new_id and new_code, "id=%s code=%s" % (new_id, new_code))

st, b = call("POST", "/admin/leave-types", {"name": "丧假"}, admin_token)
check("重名被拒", b.get("code") == 40904, "code=%s msg=%s" % (b.get("code"), b.get("message")))

st, b = call("POST", "/admin/leave-types", {"name": "   "}, admin_token)
check("空名称被拒", b.get("code") == 40001, "code=%s msg=%s" % (b.get("code"), b.get("message")))

types = dict_types(stu_token)
check("字典出现新类型", any(t.get("value") == new_code and t.get("label") == "丧假" for t in types),
      "leaveTypes=%s" % [t.get("label") for t in types])

# ---------- 4. 新类型可提交，教师端显示中文名 ----------
d2 = (datetime.now() + timedelta(days=2))
start = d2.replace(hour=9, minute=0, second=0, microsecond=0)
end = start.replace(hour=12)
payload = {
    "leaveScene": "ON_CAMPUS",
    "leaveType": new_code,
    "startTime": start.strftime("%Y-%m-%d %H:%M:%S"),
    "endTime": end.strftime("%Y-%m-%d %H:%M:%S"),
    "reason": "请假类型探针：丧假申请",
    "contactPhone": "13900000001",
}
st, b = call("POST", "/student/applications", payload, stu_token)
app_id = (b.get("data") or {}).get("id")
check("学生可用新类型提交申请", b.get("code") == 0 and bool(app_id), "code=%s msg=%s" % (b.get("code"), b.get("message")))

st, b = call("GET", "/teacher/applications?status=PENDING&page=1&size=50", None, tea_token)
records = (b.get("data") or {}).get("list") or (b.get("data") or {}).get("records") or []
hit = [r for r in records if r.get("applicationId") == app_id or r.get("id") == app_id]
check("教师待审批列表能看到该申请", len(hit) > 0, "列表%d条" % len(records))
if hit:
    check("教师端类型显示为「丧假」", hit[0].get("type") == "丧假", "type=%s" % hit[0].get("type"))
st, b = call("GET", "/student/applications/%s" % app_id, None, stu_token)
d = b.get("data") or {}
check("学生详情类型显示为「丧假」", d.get("leaveTypeLabel") == "丧假",
      "leaveTypeLabel=%s" % d.get("leaveTypeLabel"))

# ---------- 5. 停用后不可选、不可提交 ----------
st, b = call("PUT", "/admin/leave-types/%s/status" % new_id, {"status": "DISABLED"}, admin_token)
check("停用类型", b.get("code") == 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))
types = dict_types(stu_token)
check("停用后字典不再出现", not any(t.get("value") == new_code for t in types),
      "leaveTypes=%s" % [t.get("label") for t in types])

payload2 = dict(payload)
payload2["startTime"] = (start + timedelta(hours=4)).strftime("%Y-%m-%d %H:%M:%S")
payload2["endTime"] = (start + timedelta(hours=6)).strftime("%Y-%m-%d %H:%M:%S")
st, b = call("POST", "/student/applications", payload2, stu_token)
check("停用类型提交被拒", b.get("code") == 40001 and "停用" in (b.get("message") or ""),
      "code=%s msg=%s" % (b.get("code"), b.get("message")))

st, b = call("PUT", "/admin/leave-types/%s/status" % new_id, {"status": "ACTIVE"}, admin_token)
check("重新启用", b.get("code") == 0, "code=%s" % b.get("code"))
types = dict_types(stu_token)
check("启用后字典恢复出现", any(t.get("value") == new_code for t in types))

# ---------- 6. 改名（SICK → 病假X，字典与首页标签同步） ----------
sick_id = codes.get("SICK", {}).get("id")
st, b = call("PUT", "/admin/leave-types/%s" % sick_id, {"name": "病假X"}, admin_token)
check("改名 SICK", b.get("code") == 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))
types = dict_types(stu_token)
check("字典标签随改名变化", any(t.get("value") == "SICK" and t.get("label") == "病假X" for t in types))
st, b = call("PUT", "/admin/leave-types/%s" % sick_id, {"name": "病假"}, admin_token)
check("改名恢复", b.get("code") == 0, "code=%s" % b.get("code"))

# ---------- 7. 删除规则 ----------
st, b = call("DELETE", "/admin/leave-types/%s" % new_id, None, admin_token)
check("被申请引用的类型不能删", b.get("code") == 40901 and "停用" in (b.get("message") or ""),
      "code=%s msg=%s" % (b.get("code"), b.get("message")))

st, b = call("POST", "/admin/leave-types", {"name": "公假"}, admin_token)
tmp_id = (b.get("data") or {}).get("id")
check("再建一个未使用类型", bool(tmp_id), "id=%s code=%s" % (tmp_id, b.get("code")))
st, b = call("DELETE", "/admin/leave-types/%s" % tmp_id, None, admin_token)
check("未被引用的类型可删除", b.get("code") == 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))

st, b = call("GET", "/admin/leave-types", None, admin_token)
names = [r.get("name") for r in (b.get("data") or [])]
check("删除后列表不再含「公假」", "公假" not in names, "names=%s" % names)

# ---------- 8. 清理：reseed 演示学生申请 → 再删测试类型 ----------
script = os.path.join(os.path.dirname(os.path.abspath(__file__)), "reseed_demo.py")
r = subprocess.run([sys.executable, script], capture_output=True, text=True, encoding="utf-8")
check("reseed 清理演示学生申请", r.returncode == 0, (r.stdout or r.stderr or "").strip().splitlines()[:1])
st, b = call("DELETE", "/admin/leave-types/%s" % new_id, None, admin_token)
check("清理后测试类型可删除", b.get("code") == 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))

st, b = call("GET", "/admin/leave-types", None, admin_token)
rows = b.get("data") or []
check("最终只剩内置三条", sorted(r.get("code") for r in rows) == ["OTHER", "PERSONAL", "SICK"],
      "codes=%s" % sorted(r.get("code") for r in rows))

# ---------- 汇总 ----------
passed = sum(1 for r in results if r[0] == OK)
failed = len(results) - passed
print("\n==== 汇总：%d 通过 / %d 失败 ====" % (passed, failed))
sys.exit(0 if failed == 0 else 1)
