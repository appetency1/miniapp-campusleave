#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""幂等键探针（V1.5，03_API §1.6）。

验证：提交申请带 Idempotency-Key 时，10 分钟内同键重复提交返回首次结果（同一 id），
不会因“时间重叠”报 40903；不带键 / 换键的重复提交仍被时间重叠守卫挡住；
不同学生可以复用同一个键。

副作用：结尾调用 scripts/reseed_demo.py 清理演示学生本轮申请与幂等记录。
"""
import json
import os
import subprocess
import sys
import urllib.request
import urllib.error
import uuid
from datetime import datetime, timedelta

BASE = "http://127.0.0.1:8080/api/v1"
OK, FAIL = "PASS", "FAIL"
results = []


def call(method, path, body=None, token=None, headers=None):
    url = BASE + path
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    for k, v in (headers or {}).items():
        req.add_header(k, v)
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


# ---------- 0. 登录 ----------
stu_token, b = login("2023001001")
check("学生1登录", bool(stu_token), "code=%s" % b.get("code"))
# 用 2023002001（周同学，演示数据 0 条申请）；2023001002 名下有逾期未销假记录，
# 按 01 §18.3 新规不能再提交新申请（会 42201），不适合做"另一学生"用例
stu2_token, b = login("2023002001")
check("学生2登录", bool(stu2_token), "code=%s" % b.get("code"))

start = (datetime.now() + timedelta(days=2)).replace(hour=9, minute=0, second=0, microsecond=0)
end = start.replace(hour=12)


def payload(t0, t1, reason="幂等探针：申请"):
    return {
        "leaveScene": "ON_CAMPUS",
        "leaveType": "PERSONAL",
        "startTime": t0.strftime("%Y-%m-%d %H:%M:%S"),
        "endTime": t1.strftime("%Y-%m-%d %H:%M:%S"),
        "reason": reason,
        "contactPhone": "13900000001",
    }


key = str(uuid.uuid4())

# ---------- 1. 首次提交 ----------
st, b = call("POST", "/student/applications", payload(start, end), stu_token,
             headers={"Idempotency-Key": key})
first = b.get("data") or {}
app_id = first.get("id")
app_no = first.get("applicationNo")
check("带幂等键首次提交成功", b.get("code") == 0 and bool(app_id), "id=%s no=%s" % (app_id, app_no))

# ---------- 2. 同键重复提交 → 回放首次结果 ----------
st, b = call("POST", "/student/applications", payload(start, end), stu_token,
             headers={"Idempotency-Key": key})
again = b.get("data") or {}
check("同键重复提交返回首次结果（不报 40903）",
      b.get("code") == 0 and again.get("id") == app_id,
      "code=%s id=%s msg=%s" % (b.get("code"), again.get("id"), b.get("message")))
check("回放的申请编号一致", again.get("applicationNo") == app_no,
      "no=%s" % again.get("applicationNo"))

# ---------- 3. 同键但内容不同 → 40901（请求体指纹不一致） ----------
other_start = start + timedelta(days=1)
st, b = call("POST", "/student/applications", payload(other_start, other_start + timedelta(hours=2)), stu_token,
             headers={"Idempotency-Key": key})
check("同键不同内容被拒 40901（V1.8 请求指纹）", b.get("code") == 40901,
      "code=%s msg=%s" % (b.get("code"), b.get("message")))

# ---------- 4. 不带键重复提交 → 仍被时间重叠挡住 ----------
st, b = call("POST", "/student/applications", payload(start, end), stu_token)
check("不带键重复提交被时间重叠拦住", b.get("code") == 40903,
      "code=%s msg=%s" % (b.get("code"), b.get("message")))

# ---------- 5. 换新键重复提交 → 仍被时间重叠挡住 ----------
st, b = call("POST", "/student/applications", payload(start, end), stu_token,
             headers={"Idempotency-Key": str(uuid.uuid4())})
check("换键重复提交被时间重叠拦住", b.get("code") == 40903,
      "code=%s msg=%s" % (b.get("code"), b.get("message")))

# ---------- 6. 幂等键按用户隔离 ----------
st, b = call("POST", "/student/applications", payload(start, end, "幂等探针：学生2"), stu2_token,
             headers={"Idempotency-Key": key})
stu2_app = (b.get("data") or {}).get("id")
check("另一学生复用同键不受影响（各自成功）",
      b.get("code") == 0 and stu2_app is not None and stu2_app != app_id,
      "code=%s id=%s" % (b.get("code"), stu2_app))

# ---------- 7. 超长键被忽略（不报错，走正常校验） ----------
st, b = call("POST", "/student/applications", payload(start, end), stu_token,
             headers={"Idempotency-Key": "x" * 200})
check("超长键当未带处理（被时间重叠拦）", b.get("code") == 40903,
      "code=%s msg=%s" % (b.get("code"), b.get("message")))

# ---------- 8. 清理 ----------
# 周同学（2023002001）不在 reseed_demo 的清理范围内（它只清李/陈，保留周同学"零记录"态），
# 这里自己把学生2 建的那条申请物理删掉，别让"首页零记录态"被探针污染。
if stu2_app:
    db_exec = os.path.join(os.path.dirname(os.path.abspath(__file__)), "db_exec.py")
    subprocess.run([sys.executable, db_exec,
                    "DELETE FROM leave_approval_log WHERE application_id=%s; "
                    "DELETE FROM leave_material WHERE application_id=%s; "
                    "DELETE FROM notification WHERE business_type='APPLICATION' AND business_id=%s; "
                    "DELETE FROM leave_application WHERE id=%s;"
                    % (stu2_app, stu2_app, stu2_app, stu2_app)],
                   capture_output=True, text=True, encoding="utf-8")
script = os.path.join(os.path.dirname(os.path.abspath(__file__)), "reseed_demo.py")
r = subprocess.run([sys.executable, script], capture_output=True, text=True, encoding="utf-8")
check("reseed 清理演示数据与幂等记录", r.returncode == 0, (r.stdout or r.stderr or "").strip()[:60])

passed = sum(1 for r in results if r[0] == OK)
failed = len(results) - passed
print("\n==== 汇总：%d 通过 / %d 失败 ====" % (passed, failed))
sys.exit(0 if failed == 0 else 1)
