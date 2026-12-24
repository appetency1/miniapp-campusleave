#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""Bug 修复回归探针（2026-12-24）。

覆盖 2026-12-24 bug 清单第一批里静态审查发现的问题：
  1. 续假自动撤回不能被事务回滚（WITHDRAWN 必须落库）
  2. 核验作废 VOID 不能被事务回滚（记录必须置 VOID + closed_at）
  3. 人工核验状态门禁（PENDING 申请不能挂核验）+ evidenceUrl 落库并带签名返回
  4. /admin/teacher-classes 的 teacherId 统一为 user.id
  5. 原子改派 POST /admin/classes/{id}/counselor（换人 / 同人无操作 / 可还原）
  6. 微信申诉通过时不把已绑本人新微信的账号解绑成无绑定

用法：先启动后端，`python scripts/bugfix_probe.py`；跑完请执行 scripts/reseed_demo.py。
需要直连 MySQL 构造「竞态才会出现」的状态（1、2、6），连接参数读 application-dev.yml。
"""
import io
import json
import os
import re
import subprocess
import time
import urllib.error
import urllib.request
from datetime import datetime, timedelta

BASE = "http://127.0.0.1:8080/api/v1"
results = []

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
YML = io.open(os.path.join(ROOT, "backend/src/main/resources/application-dev.yml"), encoding="utf-8").read()
DB_USER = re.search(r"username:\s*(\S+)", YML).group(1)
DB_PWD = re.search(r"password:\s*(\S+)", YML).group(1).strip("\"'")
MYSQL = r"C:\Program Files\MySQL\MySQL Server 9.2\bin\mysql.exe"


def sql(q):
    r = subprocess.run([MYSQL, "-u" + DB_USER, "-p" + DB_PWD, "-D", "campus_leave", "-N", "-B", "-e", q],
                       capture_output=True, text=True, encoding="utf-8", errors="replace")
    if r.returncode != 0:
        raise RuntimeError(r.stderr.strip())
    return [line.split("\t") for line in (r.stdout or "").splitlines() if line.strip()]


def call(method, path, body=None, token=None, headers=None):
    req = urllib.request.Request(BASE + path,
                                 data=json.dumps(body).encode() if body is not None else None,
                                 method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            return r.status, json.loads(r.read().decode())
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode())
        except Exception:
            return e.code, {}


def check(name, cond, detail=""):
    results.append((cond, name, detail))
    print("[%s] %s %s" % ("PASS" if cond else "FAIL", name, detail))


def login(u):
    st, b = call("POST", "/auth/login", {"username": u, "password": "123456"})
    return b.get("data", {}).get("token")


stu = login("2023001001")
tea = login("T2023001")
adm = login("admin")


def cleanup_student():
    st, b = call("GET", "/student/applications?filter=all", None, stu)
    for a in (b.get("data") or []):
        aid = a.get("applicationId")
        es = a.get("effectiveStatus")
        if es == "PENDING":
            call("POST", "/student/applications/%s/withdraw" % aid, {"reason": "探针清理"}, stu)
        elif es == "WAITING_START":
            call("POST", "/student/applications/%s/cancel" % aid, {"reason": "探针清理"}, stu)
        elif es in ("IN_PROGRESS", "OVERDUE"):
            call("POST", "/student/applications/%s/checkin/gps" % aid,
                 {"latitude": 30.0, "longitude": 120.0, "accuracy": 20}, stu)


cleanup_student()

# ---------------------------------------------------------------
# 1. 续假自动撤回：WITHDRAWN 必须落库（以前被 40901 回滚，永远 PENDING）
# ---------------------------------------------------------------
print("\n--- 1. 续假自动撤回不被回滚 ---")
row = sql("SELECT la.id FROM leave_application la JOIN student_profile sp ON sp.id=la.student_id "
          "JOIN `user` u ON u.id=sp.user_id WHERE u.username='2023001001' "
          "AND la.status='COMPLETED' ORDER BY la.id DESC LIMIT 1")
if row:
    app_id = row[0][0]
    end_t = (datetime.now() + timedelta(days=2)).strftime("%Y-%m-%d %H:%M:%S")
    sql("INSERT INTO leave_extension (application_id, requested_end_time, reason, status) "
        "VALUES (%s, '%s', '探针-自动撤回', 'PENDING')" % (app_id, end_t))
    ext_id = sql("SELECT MAX(id) FROM leave_extension")[0][0]
    try:
        st, b = call("POST", "/teacher/extensions/%s/approve" % ext_id, {"comment": "探针"}, tea)
        check("已完成的申请批续假被拒", b.get("code") != 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))
        got = sql("SELECT status, IFNULL(withdraw_reason,'') FROM leave_extension WHERE id=%s" % ext_id)[0]
        check("续假已落库为 WITHDRAWN（未回滚）", got[0] == "WITHDRAWN", "status=%s reason=%s" % (got[0], got[1]))
        st, b = call("GET", "/teacher/extensions?status=PENDING&page=1&size=50", None, tea)
        rows = (b.get("data") or {}).get("list") or []
        check("待办续假列表不再包含它", all(str(r.get("id")) != str(ext_id) for r in rows), "共%d条" % len(rows))
    finally:
        sql("DELETE FROM leave_extension WHERE id=%s" % ext_id)
else:
    check("找到已完成的演示申请", False, "无 COMPLETED 申请，跳过")

# ---------------------------------------------------------------
# 2. 核验作废 VOID 必须落库 + closed_at 非空（CHECK 约束）
# ---------------------------------------------------------------
print("\n--- 2. 核验作废不被回滚 ---")
row = sql("SELECT la.id FROM leave_application la JOIN student_profile sp ON sp.id=la.student_id "
          "JOIN `user` u ON u.id=sp.user_id WHERE u.username='2023001001' "
          "AND la.status='COMPLETED' ORDER BY la.id DESC LIMIT 1")
if row:
    app_id = row[0][0]
    uid = sql("SELECT u.id FROM `user` u JOIN student_profile sp ON sp.user_id=u.id "
              "WHERE u.username='2023001001'")[0][0]
    sql("INSERT INTO leave_checkin_log (application_id, check_type, check_result, review_status, "
        "operator_id, check_time, created_at) VALUES (%s,'MANUAL_REVIEW','FAILED','PENDING_REVIEW',%s,NOW(),NOW())"
        % (app_id, uid))
    lid = sql("SELECT MAX(id) FROM leave_checkin_log")[0][0]
    try:
        st, b = call("POST", "/teacher/checkin-logs/%s/review" % lid, {"action": "APPROVE", "comment": "探针"}, tea)
        check("已完成申请的核验被拒", b.get("code") != 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))
        got = sql("SELECT review_status, IFNULL(close_reason,''), IFNULL(closed_at,'') "
                  "FROM leave_checkin_log WHERE id=%s" % lid)[0]
        check("记录已落库为 VOID", got[0] == "VOID", "status=%s reason=%s" % (got[0], got[1]))
        check("close_reason=SUPERSEDED_BY_SELF_CHECKIN", got[1] == "SUPERSEDED_BY_SELF_CHECKIN", got[1])
        check("closed_at 非空", got[2] != "" and got[2] != "NULL", got[2])
        st, b = call("GET", "/teacher/checkin-logs/%s" % lid, None, tea)
        check("教师端看到的是 VOID（不再卡在待核验）",
              (b.get("data") or {}).get("review") == "VOID", "review=%s" % (b.get("data") or {}).get("review"))
    finally:
        sql("DELETE FROM leave_checkin_log WHERE id=%s" % lid)
else:
    check("找到已完成的演示申请", False, "无 COMPLETED 申请，跳过")

# ---------------------------------------------------------------
# 3. 人工核验：状态门禁 + evidenceUrl 落库 + 签名返回
# ---------------------------------------------------------------
print("\n--- 3. 人工核验门禁与证据 ---")
now = datetime.now()
start = now + timedelta(seconds=5)
p = {
    "leaveScene": "OFF_CAMPUS", "leaveType": "PERSONAL",
    "startTime": start.strftime("%Y-%m-%d %H:%M:%S"),
    "endTime": (start + timedelta(hours=2)).strftime("%Y-%m-%d %H:%M:%S"),
    "reason": "探针-核验门禁", "destination": "湖北省武汉市", "contactPhone": "13900000001",
}
st, b = call("POST", "/student/applications", p, stu)
pid = (b.get("data") or {}).get("id")
if pid:
    # 待审批（PENDING）状态：不能申请人工核验
    st, b = call("POST", "/student/applications/%s/checkin/manual-review" % pid,
                 {"reason": "还没批就想核验"}, stu)
    check("PENDING 申请不能申请人工核验", b.get("code") != 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))

    call("POST", "/teacher/applications/%s/approve" % pid, {"comment": "同意"}, tea)
    for _ in range(15):
        st, b = call("GET", "/student/applications/%s" % pid, None, stu)
        if (b.get("data") or {}).get("effectiveStatus") == "IN_PROGRESS":
            break
        time.sleep(1)

    st, b = call("POST", "/student/applications/%s/checkin/gps" % pid,
                 {"latitude": 30.02, "longitude": 120.02, "accuracy": 200}, stu)
    check("定位精度不足被拒（40001）", b.get("code") == 40001, "code=%s msg=%s" % (b.get("code"), b.get("message")))

    st, b = call("POST", "/student/applications/%s/checkin/gps" % pid,
                 {"latitude": 30.02, "longitude": 120.02, "accuracy": 20}, stu)
    check("校外定位被拒", b.get("code") == 42202, "code=%s" % b.get("code"))

    st, b = call("POST", "/student/applications/%s/checkin/manual-review" % pid,
                 {"reason": "外链测试", "evidenceUrl": "http://evil.example/x.jpg"}, stu)
    check("拒绝外链 evidenceUrl", b.get("code") != 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))

    ev = "/files/2026/12/probe-evidence.jpg"
    # 模拟本人已通过上传接口登记过该文件（V1.8 归属校验）
    sql("INSERT IGNORE INTO uploaded_file (user_id, file_url, created_at) "
        "SELECT sp.user_id, '%s', NOW() FROM student_profile sp JOIN `user` u ON u.id=sp.user_id "
        "WHERE u.username='2023001001'" % ev)
    st, b = call("POST", "/student/applications/%s/checkin/manual-review" % pid,
                 {"reason": "用未登记的文件", "evidenceUrl": "/files/2026/12/abcdef0123456789abcdef0123456789.jpg"}, stu)
    check("未登记归属的佐证被拒（40001）", b.get("code") == 40001, "code=%s msg=%s" % (b.get("code"), b.get("message")))

    t_req = datetime.now()
    st, b = call("POST", "/student/applications/%s/checkin/manual-review" % pid,
                 {"reason": "已到校门口递了材料", "evidenceUrl": ev}, stu)
    check("带佐证提交人工核验", b.get("code") == 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))
    lid = (b.get("data") or {}).get("checkinLogId")
    if lid:
        st, b = call("GET", "/teacher/checkin-logs/%s" % lid, None, tea)
        d = b.get("data") or {}
        eu = d.get("evidenceUrl") or ""
        check("教师核验详情返回 evidenceUrl 且带签名", "sig=" in eu, eu[:70])
        db_ev = sql("SELECT IFNULL(evidence_url,'') FROM leave_checkin_log WHERE id=%s" % lid)[0][0]
        check("evidence_url 已落库", db_ev == ev, db_ev)
        # 故意拖 2 秒再通过：完成时间应取学生提交核验的时刻，而不是教师点通过的时刻
        time.sleep(2)
        t_approve = datetime.now()
        call("POST", "/teacher/checkin-logs/%s/review" % lid, {"action": "APPROVE", "comment": "探针收尾"}, tea)
        st, b = call("GET", "/student/applications/%s" % pid, None, stu)
        ae = (b.get("data") or {}).get("actualEndTime") or ""
        try:
            ae_dt = datetime.strptime(ae, "%Y-%m-%d %H:%M:%S")
        except Exception:
            ae_dt = None
        if ae_dt:
            delta_req = abs((ae_dt - t_req).total_seconds())
            lead = (t_approve - ae_dt).total_seconds()
            check("核验完成时间取学生提交核验时刻（不是教师通过时刻）",
                  delta_req <= 3 and lead >= 1.5,
                  "actual=%s 提交=%s 通过=%s" % (ae, t_req.strftime("%H:%M:%S"), t_approve.strftime("%H:%M:%S")))
        else:
            check("详情返回 actualEndTime", False, ae)
else:
    check("测试申请创建成功", False, "id=%s" % pid)

# ---------------------------------------------------------------
# 4/5. 绑定语义统一 user.id + 原子改派
# ---------------------------------------------------------------
print("\n--- 4/5. 绑定语义与原子改派 ---")
st, us = call("GET", "/admin/users?size=100", None, adm)
users = (us.get("data") or {}).get("list") or []
teachers = [u for u in users if u.get("role") == "TEACHER"]
t_zhang = next((u for u in teachers if u.get("username") == "T2023001"), None)
t_other = next((u for u in teachers if u.get("username") != "T2023001"), None)
st, b = call("GET", "/admin/teacher-classes", None, adm)
binds = b.get("data") or []
mine = next((x for x in binds if x.get("teacherNo") == "T2023001"), None)
if t_zhang and mine:
    check("GET /admin/teacher-classes 的 teacherId 是 user.id",
          str(mine.get("teacherId")) == str(t_zhang.get("id")),
          "teacherId=%s user.id=%s" % (mine.get("teacherId"), t_zhang.get("id")))

    cls_id = mine.get("classId")
    st, b = call("POST", "/admin/teacher-classes", {"teacherId": t_zhang.get("id"), "classId": cls_id}, adm)
    check("基础绑定接口仍返回 40901（已有辅导员）", b.get("code") != 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))

    if t_other:
        st, b = call("POST", "/admin/classes/%s/counselor" % cls_id, {"teacherId": t_other.get("id")}, adm)
        check("原子改派成功", b.get("code") == 0 and (b.get("data") or {}).get("changed") is True,
              "code=%s data=%s" % (b.get("code"), b.get("data")))
        st, b = call("GET", "/admin/teacher-classes?classId=%s" % cls_id, None, adm)
        cur = (b.get("data") or [{}])[0]
        check("改派后辅导员已换人", str(cur.get("teacherId")) == str(t_other.get("id")),
              "teacherId=%s" % cur.get("teacherId"))

        st, b = call("POST", "/admin/classes/%s/counselor" % cls_id, {"teacherId": t_other.get("id")}, adm)
        check("选同一辅导员时无操作返回 changed=false",
              b.get("code") == 0 and (b.get("data") or {}).get("changed") is False,
              "code=%s data=%s" % (b.get("code"), b.get("data")))

        st, b = call("POST", "/admin/classes/%s/counselor" % cls_id, {"teacherId": t_zhang.get("id")}, adm)
        check("改派可还原给原辅导员", b.get("code") == 0 and (b.get("data") or {}).get("changed") is True,
              "code=%s" % b.get("code"))
else:
    check("找到张老师与其绑定关系", False, "teachers=%d binds=%d" % (len(teachers), len(binds)))

# ---------------------------------------------------------------
# 6. 微信申诉通过：新微信已绑本人时不能把绑定删没
# ---------------------------------------------------------------
print("\n--- 6. 申诉通过不丢绑定 ---")
row = sql("SELECT u.id FROM `user` u JOIN student_profile sp ON sp.user_id=u.id "
          "WHERE u.role='STUDENT' AND NOT EXISTS (SELECT 1 FROM wx_binding b WHERE b.user_id=u.id) "
          "AND NOT EXISTS (SELECT 1 FROM wx_unbind_request r WHERE r.user_id=u.id) LIMIT 1")
if row:
    uid = row[0][0]
    openid = "probe_openid_%d" % int(time.time())
    sql("INSERT INTO wx_binding (user_id, openid) VALUES (%s, '%s')" % (uid, openid))
    sql("INSERT INTO wx_unbind_request (user_id, new_openid, reason, status) "
        "VALUES (%s, '%s', '探针-新微信已绑本人', 'PENDING')" % (uid, openid))
    aid = sql("SELECT MAX(id) FROM wx_unbind_request")[0][0]
    try:
        st, b = call("POST", "/admin/wx-appeals/%s/approve" % aid, {}, adm)
        check("申诉通过成功", b.get("code") == 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))
        got = sql("SELECT status FROM wx_unbind_request WHERE id=%s" % aid)[0][0]
        check("申诉状态 APPROVED", got == "APPROVED", got)
        bind = sql("SELECT openid FROM wx_binding WHERE user_id=%s" % uid)
        check("绑定仍在（没被删成无绑定）", len(bind) == 1 and bind[0][0] == openid,
              "binding=%s" % (bind[0][0] if bind else "NONE"))
        st, b = call("POST", "/admin/wx-appeals/%s/approve" % aid, {}, adm)
        check("重复通过被拒", b.get("code") != 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))
    finally:
        sql("DELETE FROM wx_unbind_request WHERE id=%s" % aid)
        sql("DELETE FROM wx_binding WHERE user_id=%s AND openid='%s'" % (uid, openid))
else:
    check("找到无微信绑定的学生账号", False, "跳过")

# ---------------------------------------------------------------
# 7. 校内请假单次上限 24 小时
# ---------------------------------------------------------------
print("\n--- 7. 校内请假单次上限 ---")
s = datetime.now() + timedelta(days=1)
p_on = {
    "leaveScene": "ON_CAMPUS", "leaveType": "PERSONAL",
    "startTime": s.strftime("%Y-%m-%d %H:%M:%S"),
    "endTime": (s + timedelta(hours=25)).strftime("%Y-%m-%d %H:%M:%S"),
    "reason": "探针-校内超 24 小时", "contactPhone": "13900000001",
}
st, b = call("POST", "/student/applications", p_on, stu)
check("校内请假 25 小时被拒（40001）", b.get("code") == 40001,
      "code=%s msg=%s" % (b.get("code"), b.get("message")))

p_on_ok = dict(p_on)
p_on_ok["endTime"] = (s + timedelta(hours=23)).strftime("%Y-%m-%d %H:%M:%S")
st, b = call("POST", "/student/applications", p_on_ok, stu)
ok_id = (b.get("data") or {}).get("id")
check("校内请假 23 小时允许提交", b.get("code") == 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))
if ok_id:
    call("POST", "/student/applications/%s/withdraw" % ok_id, {"reason": "探针清理"}, stu)

# ---------------------------------------------------------------
# 8. 逾期未销假禁止提交新申请
# ---------------------------------------------------------------
print("\n--- 8. 逾期未销假禁止新假 ---")
stu_id = sql("SELECT sp.id FROM student_profile sp JOIN `user` u ON u.id=sp.user_id "
             "WHERE u.username='2023001001'")[0][0]
no = "PROBE-OD-%d" % int(time.time())
sql("INSERT INTO leave_application (application_no, student_id, leave_scene, leave_type, "
    "start_time, end_time, reason, status, created_at, updated_at) VALUES "
    "('%s', %s, 'OFF_CAMPUS', 'PERSONAL', DATE_SUB(NOW(), INTERVAL 2 DAY), "
    "DATE_SUB(NOW(), INTERVAL 1 DAY), '探针-制造逾期', 'APPROVED', NOW(), NOW())" % (no, stu_id))
od_id = sql("SELECT id FROM leave_application WHERE application_no='%s'" % no)[0][0]
try:
    s2 = datetime.now() + timedelta(days=2)
    p_new = {
        "leaveScene": "OFF_CAMPUS", "leaveType": "PERSONAL",
        "startTime": s2.strftime("%Y-%m-%d %H:%M:%S"),
        "endTime": (s2 + timedelta(hours=2)).strftime("%Y-%m-%d %H:%M:%S"),
        "reason": "探针-逾期期间提交新假", "destination": "湖北省武汉市",
        "contactPhone": "13900000001",
    }
    st, b = call("POST", "/student/applications", p_new, stu)
    msg = b.get("message") or ""
    check("存在逾期未销假申请时提交新假被拒（42201）",
          b.get("code") == 42201 and "逾期" in msg,
          "code=%s msg=%s" % (b.get("code"), msg))
finally:
    sql("DELETE FROM leave_application WHERE id=%s" % od_id)

# ---------------------------------------------------------------
# 9. 退出登录后旧 token 立即失效（token_version，V1.7）
# ---------------------------------------------------------------
print("\n--- 9. 退出后旧 token 立即失效 ---")
t_old = login("2023001001")
st, b = call("POST", "/auth/logout", {}, t_old)
check("退出接口返回成功", b.get("code") == 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))
st, b = call("GET", "/student/applications?filter=all", None, t_old)
check("退出后旧 token 立即被拒（401）", st == 401,
      "HTTP=%s code=%s msg=%s" % (st, b.get("code"), b.get("message")))
t_new = login("2023001001")
st, b = call("GET", "/student/applications?filter=all", None, t_new)
check("重新登录后新 token 可用", b.get("code") == 0 and st == 200,
      "HTTP=%s code=%s" % (st, b.get("code")))
stu = t_new   # 后续小节继续用李同学的新 token（旧 token 已按 V1.7 作废）

# ---------------------------------------------------------------
# 10. 事后补假（#10）：过去时段提交 → 标记 is_retroactive → 批准即 COMPLETED
# ---------------------------------------------------------------
print("\n--- 10. 事后补假 ---")
y = datetime.now() - timedelta(days=2)
p_ret = {
    "leaveScene": "ON_CAMPUS", "leaveType": "PERSONAL",
    "startTime": y.strftime("%Y-%m-%d %H:%M:%S"),
    "endTime": (y + timedelta(hours=3)).strftime("%Y-%m-%d %H:%M:%S"),
    "reason": "探针-事后补假", "contactPhone": "13900000001",
}
st, b = call("POST", "/student/applications", p_ret, stu)
rid = (b.get("data") or {}).get("id")
check("事后补假提交成功", b.get("code") == 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))
if rid:
    row = sql("SELECT is_retroactive, IFNULL(student_class_id,''), IFNULL(approver_teacher_id,''), "
              "IFNULL(leave_type_name,'') FROM leave_application WHERE id=%s" % rid)[0]
    check("补假标记与快照字段落库",
          row[0] == "1" and row[1] != "" and row[2] != "" and row[3] != "",
          "retro=%s class=%s approver=%s type=%s" % tuple(row))
    t_uid = sql("SELECT id FROM `user` WHERE username='T2023001'")[0][0]
    ncnt = sql("SELECT COUNT(*) FROM notification WHERE receiver_id=%s AND business_id=%s" % (t_uid, rid))[0][0]
    check("提交后生成教师通知", int(ncnt) >= 1, "count=%s" % ncnt)
    st, b = call("POST", "/teacher/applications/%s/approve" % rid, {"comment": "同意"}, tea)
    check("补假批准成功", b.get("code") == 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))
    st, b = call("GET", "/student/applications/%s" % rid, None, stu)
    d = b.get("data") or {}
    check("补假批准即 COMPLETED", d.get("effectiveStatus") == "COMPLETED", "实际=%s" % d.get("effectiveStatus"))
    check("补假 actualEndTime = endTime（不按审批时刻）",
          d.get("actualEndTime") == d.get("endTime"),
          "actual=%s end=%s" % (d.get("actualEndTime"), d.get("endTime")))

# ------ 11. 病假>2天材料 & >7天长假拦截 ------
print("\n--- 11. 病假材料与长假分级 ---")
s1 = datetime.now() + timedelta(days=1)
p_sick = {
    "leaveScene": "OFF_CAMPUS", "leaveType": "SICK",
    "startTime": s1.strftime("%Y-%m-%d %H:%M:%S"),
    "endTime": (s1 + timedelta(days=3)).strftime("%Y-%m-%d %H:%M:%S"),
    "reason": "探针-病假无材料", "destination": "湖北省武汉市", "contactPhone": "13900000001",
}
st, b = call("POST", "/student/applications", p_sick, stu)
check("病假超过 2 天未传材料被拒（40001）", b.get("code") == 40001 and "材料" in (b.get("message") or ""),
      "code=%s msg=%s" % (b.get("code"), b.get("message")))

p_long = {
    "leaveScene": "OFF_CAMPUS", "leaveType": "PERSONAL",
    "startTime": s1.strftime("%Y-%m-%d %H:%M:%S"),
    "endTime": (s1 + timedelta(days=10)).strftime("%Y-%m-%d %H:%M:%S"),
    "reason": "探针-超长假", "destination": "湖北省武汉市", "contactPhone": "13900000001",
}
st, b = call("POST", "/student/applications", p_long, stu)
check("超过 7 天被拦并提示线下审批（42201）",
      b.get("code") == 42201 and "线下" in (b.get("message") or ""),
      "code=%s msg=%s" % (b.get("code"), b.get("message")))

# ------ 12. PENDING 超时自动关闭（#9） ------
print("\n--- 12. PENDING 超时自动关闭（约 15s） ---")
stu_id = sql("SELECT sp.id FROM student_profile sp JOIN `user` u ON u.id=sp.user_id "
             "WHERE u.username='2023001001'")[0][0]
no = "PROBE-EXP-%d" % int(time.time())
sql("INSERT INTO leave_application (application_no, student_id, leave_scene, leave_type, start_time, end_time, "
    "reason, status, created_at, updated_at) VALUES ('%s', %s, 'ON_CAMPUS', 'PERSONAL', "
    "DATE_SUB(NOW(), INTERVAL 2 DAY), DATE_SUB(NOW(), INTERVAL 1 DAY), '探针-超时', 'PENDING', NOW(), NOW())"
    % (no, stu_id))
eid = sql("SELECT id FROM leave_application WHERE application_no='%s'" % no)[0][0]
closed = False
for _ in range(30):
    time.sleep(1)
    stt = sql("SELECT status FROM leave_application WHERE id=%s" % eid)[0][0]
    if stt == "WITHDRAWN":
        closed = True
        break
check("过期 PENDING 被定时任务自动关闭为 WITHDRAWN", closed,
      "status=%s" % sql("SELECT status FROM leave_application WHERE id=%s" % eid)[0][0])
lc = sql("SELECT COUNT(*) FROM leave_approval_log WHERE application_id=%s AND action='AUTO_EXPIRE'" % eid)[0][0]
check("写入 AUTO_EXPIRE 审批日志", int(lc) == 1, "count=%s" % lc)

# ------ 13. 撤销批准 / 管理员重开 / 强制关闭（#17） ------
print("\n--- 13. 撤销批准与管理员纠错 ---")
s3 = datetime.now() + timedelta(days=1)
p_flow = {
    "leaveScene": "ON_CAMPUS", "leaveType": "PERSONAL",
    "startTime": s3.strftime("%Y-%m-%d %H:%M:%S"),
    "endTime": (s3 + timedelta(hours=2)).strftime("%Y-%m-%d %H:%M:%S"),
    "reason": "探针-撤销驳回", "contactPhone": "13900000001",
}
st, b = call("POST", "/student/applications", p_flow, stu)
fid = (b.get("data") or {}).get("id")
check("纠错流程申请创建", bool(fid), "code=%s" % b.get("code"))
if fid:
    call("POST", "/teacher/applications/%s/approve" % fid, {"comment": "同意"}, tea)
    st, b = call("POST", "/teacher/applications/%s/revoke" % fid, {"reason": "误批，学生时间填错"}, tea)
    check("教师撤销批准成功", b.get("code") == 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))
    stt = sql("SELECT status FROM leave_application WHERE id=%s" % fid)[0][0]
    check("撤销后退回 PENDING", stt == "PENDING", stt)
    call("POST", "/teacher/applications/%s/reject" % fid, {"reason": "时间不符"}, tea)
    st, b = call("POST", "/admin/applications/%s/reopen" % fid, {"reason": "学生补充说明"}, adm)
    check("管理员重开成功", b.get("code") == 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))
    stt = sql("SELECT status FROM leave_application WHERE id=%s" % fid)[0][0]
    check("重开后回到 PENDING", stt == "PENDING", stt)
    st, b = call("POST", "/admin/applications/%s/close" % fid, {"reason": "管理员核对后关闭"}, adm)
    check("管理员强制关闭成功", b.get("code") == 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))
    stt = sql("SELECT status FROM leave_application WHERE id=%s" % fid)[0][0]
    check("关闭后为 CANCELLED", stt == "CANCELLED", stt)

# ------ 14. 无辅导员待办池 + 管理员代批（#12） ------
print("\n--- 14. 无辅导员待办池与管理员代批 ---")
zhou = sql("SELECT sp.id, sp.class_id FROM student_profile sp JOIN `user` u ON u.id=sp.user_id "
           "WHERE u.username='2023002001'")[0]
zhou_sid, zhou_cls = zhou[0], zhou[1]
bind_rows = sql("SELECT id, teacher_id, class_id, created_at FROM teacher_class "
                "WHERE class_id=%s LIMIT 1" % zhou_cls)
bind_row = bind_rows[0] if bind_rows else None
t2 = login("2023002001")
try:
    sql("DELETE FROM teacher_class WHERE class_id=%s" % zhou_cls)
    s4 = datetime.now() + timedelta(days=2)
    p_pool = {
        "leaveScene": "ON_CAMPUS", "leaveType": "PERSONAL",
        "startTime": s4.strftime("%Y-%m-%d %H:%M:%S"),
        "endTime": (s4 + timedelta(hours=2)).strftime("%Y-%m-%d %H:%M:%S"),
        "reason": "探针-无辅导员提交", "contactPhone": "13900000002",
    }
    st, b = call("POST", "/student/applications", p_pool, t2)
    pid2 = (b.get("data") or {}).get("id")
    check("无辅导员时仍可提交（进入待办池）", b.get("code") == 0 and bool(pid2),
          "code=%s msg=%s" % (b.get("code"), b.get("message")))
    if pid2:
        ap = sql("SELECT COALESCE(approver_teacher_id, 0) FROM leave_application WHERE id=%s" % pid2)[0][0]
        check("待办池申请 approver_teacher_id 为空", ap == "0", ap)
        st, b = call("POST", "/admin/applications/%s/approve" % pid2, {"comment": "管理员代批"}, adm)
        check("管理员代批成功（42201 之外的 0）", b.get("code") == 0, "code=%s msg=%s" % (b.get("code"), b.get("message")))
        stt = sql("SELECT status FROM leave_application WHERE id=%s" % pid2)[0][0]
        check("代批后状态 APPROVED", stt == "APPROVED", stt)
        sql("DELETE FROM leave_approval_log WHERE application_id=%s; "
            "DELETE FROM notification WHERE business_id=%s AND business_type='APPLICATION'; "
            "DELETE FROM leave_application WHERE id=%s;" % (pid2, pid2, pid2))
finally:
    if bind_row:
        sql("INSERT IGNORE INTO teacher_class (id, teacher_id, class_id, created_at) VALUES (%s,%s,%s,'%s')"
            % (bind_row[0], bind_row[1], bind_row[2], bind_row[3]))

# ---------------------------------------------------------------
passed = sum(1 for ok, _, _ in results if ok)
failed = len(results) - passed
print("\n==== 汇总：%d 通过 / %d 失败 ====" % (passed, failed))
if failed:
    for ok, name, detail in results:
        if not ok:
            print("  FAIL: %s %s" % (name, detail))
    raise SystemExit(1)
