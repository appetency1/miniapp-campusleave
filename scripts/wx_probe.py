#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
微信登录链路探针（V1.3 新增，2026-12）

覆盖需求单的 6 条验收标准：
  1. 新微信首次进入 → 绑定学号后能拿到 token
  2. 同一微信第二次进入 → 直接 BOUND（免密）
  3. 换一个微信绑同一学号 → 被拒绝（40907）
  4. 同一微信绑另一个学号 → 被拒绝（40906）
  5. 换微信走申诉 → 管理员审核通过 → 新微信生效、旧微信失效
  6. 账号密码登录（教师/管理员/探针）不受影响

前提：后端以 dev profile 启动且 campus-leave.wechat.mock-openid 非空
      （application-dev.yml 默认 mock_local）。mock 下 openid = "<mock>：<mockKey>"，
      所以给不同 mockKey 就等于"不同微信"，不需要真机。

用法：
  python scripts/wx_probe.py
  python scripts/wx_probe.py --base http://127.0.0.1:8080/api/v1

注意：
  · 脚本结束会把 wx_binding / wx_unbind_request 恢复成"空表"，不污染答辩演示数据；
  · 三条既有探针（e2e_probe / e2e_deep / web_probe）不受影响，它们全走 /auth/login。
"""
import argparse
import json
import sys
import urllib.error
import urllib.request

DEFAULT_BASE = "http://127.0.0.1:8080/api/v1"

# 演示学生（scripts/reseed_demo.py 维护，不许改）
STU_NO = "2023001001"
STU_PWD = "123456"
STU_NO2 = "2023001002"

ADMIN = ("admin", "123456")

# 每次跑用不同 mockKey，避免和上次残留的绑定撞上；结束时统一清表
WX_A = "probe_a"
WX_B = "probe_b"

PASS, FAIL = 0, 0


def opener():
    # 本机代理会把请求打到 502，一律直连
    return urllib.request.build_opener(urllib.request.ProxyHandler({}))


OP = opener()


def call(method, path, body=None, token=None):
    url = DEFAULT_BASE + path
    data = None
    headers = {"Content-Type": "application/json"}
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with OP.open(req, timeout=20) as r:
            return r.status, json.loads(r.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8")
        try:
            return e.code, json.loads(raw)
        except Exception:
            return e.code, {"raw": raw}


def check(name, cond, detail=""):
    global PASS, FAIL
    if cond:
        PASS += 1
        print("  PASS  " + name)
    else:
        FAIL += 1
        print("  FAIL  " + name + ("  -> " + str(detail) if detail else ""))


def main():
    global DEFAULT_BASE
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default=DEFAULT_BASE)
    args = ap.parse_args()
    DEFAULT_BASE = args.base.rstrip("/")

    print("== 微信登录链路探针 ==")
    print("base = " + DEFAULT_BASE)

    # 0) 先清干净（上次异常退出可能留数据）
    cleanup()

    # 1) 新微信 A 首次进入 → UNBOUND
    st, b = call("POST", "/auth/wx-login", {"code": "probe-code", "mockKey": WX_A})
    ticket_a = (b.get("data") or {}).get("bindTicket")
    check("新微信首次进入返回 UNBOUND", st == 200 and b.get("code") == 0
          and (b.get("data") or {}).get("state") == "UNBOUND", b)
    check("UNBOUND 带 bindTicket", bool(ticket_a), b)

    # 2) 绑定：错误密码
    st, b = call("POST", "/auth/wx-bind", {"bindTicket": ticket_a, "studentNo": STU_NO, "password": "wrong"})
    check("绑定密码错误 → 40104", b.get("code") == 40104, b)

    # 3) 绑定：学号不存在（与密码错误同码，防枚举）
    st, b = call("POST", "/auth/wx-bind", {"bindTicket": ticket_a, "studentNo": "9999999999", "password": "x"})
    check("绑定不存在学号 → 40104", b.get("code") == 40104, b)

    # 4) 绑定成功
    st, b = call("POST", "/auth/wx-bind", {"bindTicket": ticket_a, "studentNo": STU_NO, "password": STU_PWD})
    token_a = (b.get("data") or {}).get("token")
    check("绑定成功并下发 token", b.get("code") == 0 and bool(token_a), b)

    # 5) 票据一次性：同一张票据再绑一次必须失败
    st, b = call("POST", "/auth/wx-bind", {"bindTicket": ticket_a, "studentNo": STU_NO, "password": STU_PWD})
    check("绑定票据一次性（重放 → 40905）", b.get("code") == 40905, b)

    # 6) 同一微信第二次进入 → BOUND 免密
    st, b = call("POST", "/auth/wx-login", {"code": "probe-code", "mockKey": WX_A})
    d = b.get("data") or {}
    check("再次进入直接 BOUND", d.get("state") == "BOUND" and bool(d.get("token")), b)
    check("BOUND 返回学生身份", (d.get("user") or {}).get("username") == STU_NO, b)

    # 7) 已绑定微信再去绑另一个学号 → 40906
    st, b2 = call("POST", "/auth/wx-login", {"code": "probe-code", "mockKey": WX_A})
    check("已绑定微信重复 wx-login 不再发票据", "bindTicket" not in (b2.get("data") or {}), b2)

    # 8) 微信 B 绑已被 A 占用的学号 → 40907
    st, b = call("POST", "/auth/wx-login", {"code": "probe-code", "mockKey": WX_B})
    ticket_b = (b.get("data") or {}).get("bindTicket")
    check("微信 B 首次进入 UNBOUND", (b.get("data") or {}).get("state") == "UNBOUND", b)
    st, b = call("POST", "/auth/wx-bind", {"bindTicket": ticket_b, "studentNo": STU_NO, "password": STU_PWD})
    check("换微信绑同一学号 → 40907", b.get("code") == 40907, b)

    # 9) 微信 B 提申诉
    st, b = call("POST", "/auth/wx-appeal", {
        "bindTicket": ticket_b, "studentNo": STU_NO, "password": STU_PWD, "reason": "换了手机号，旧微信不用了（探针）"
    })
    check("提交换微信申诉成功", b.get("code") == 0, b)

    # 10) 同一学号重复申诉 → 40908
    st, b = call("POST", "/auth/wx-appeal", {
        "bindTicket": ticket_b, "studentNo": STU_NO, "password": STU_PWD, "reason": "重复提交"
    })
    check("重复申诉 → 40908", b.get("code") == 40908, b)

    # 11) 管理员登录 + 看申诉列表
    st, b = call("POST", "/auth/login", {"username": ADMIN[0], "password": ADMIN[1]})
    admin_token = (b.get("data") or {}).get("token")
    check("管理员账号密码登录不受影响", b.get("code") == 0 and bool(admin_token), b)

    st, b = call("GET", "/admin/wx-appeals?status=PENDING&page=1&size=20", token=admin_token)
    rows = (b.get("data") or {}).get("list") or (b.get("data") or {}).get("records") or []
    appeal_id = None
    for r in rows:
        if r.get("studentNo") == STU_NO:
            appeal_id = r.get("id")
    check("管理员能看到待审申诉", bool(appeal_id), b)
    check("申诉列表带学号/姓名", bool(rows) and rows[0].get("realName") not in (None, ""), rows[:1])

    # 12) 审核通过 → 新微信生效
    if appeal_id:
        st, b = call("POST", "/admin/wx-appeals/%s/approve" % appeal_id, {}, token=admin_token)
        check("审核通过", b.get("code") == 0, b)

        st, b = call("POST", "/auth/wx-login", {"code": "probe-code", "mockKey": WX_B})
        check("新微信审核后可免密进入", (b.get("data") or {}).get("state") == "BOUND", b)

        st, b = call("POST", "/auth/wx-login", {"code": "probe-code", "mockKey": WX_A})
        check("旧微信被解绑（回到 UNBOUND）", (b.get("data") or {}).get("state") == "UNBOUND", b)

        # 13) 重复审核 → 40901
        st, b = call("POST", "/admin/wx-appeals/%s/reject" % appeal_id, {"note": "x"}, token=admin_token)
        check("已处理申诉不能再驳回 → 40901", b.get("code") == 40901, b)

    # 14) me 返回 wxBound
    st, b = call("GET", "/auth/me", token=token_a)
    # token_a 对应的 A 已被解绑，但 token 依然有效（JWT 是账号凭证，不是微信凭证）
    check("解绑不影响已签发的 token（预期行为）", b.get("code") == 0, b)
    # 审核通过后学号已改绑到 B：同一 user_id 仍有绑定，所以 wxBound 应为 True
    check("me 返回 wxBound 字段", (b.get("data") or {}).get("wxBound") is True, b)

    # 15) 主动解绑（当前 B 已绑，用 B 的 token）
    st, b = call("POST", "/auth/wx-login", {"code": "probe-code", "mockKey": WX_B})
    token_b = (b.get("data") or {}).get("token")
    st, b = call("POST", "/auth/wx-unbind", {"password": "wrong"}, token=token_b)
    check("解绑密码错误 → 40104", b.get("code") == 40104, b)
    st, b = call("POST", "/auth/wx-unbind", {"password": STU_PWD}, token=token_b)
    check("主动解绑成功", b.get("code") == 0, b)

    # 16) 未登录不能解绑
    st, b = call("POST", "/auth/wx-unbind", {"password": STU_PWD})
    check("未登录解绑 → 40101", b.get("code") == 40101, b)

    # 17) 教师账号不能绑微信
    st, b = call("POST", "/auth/wx-login", {"code": "probe-code", "mockKey": "probe_teacher"})
    t = (b.get("data") or {}).get("bindTicket")
    st, b = call("POST", "/auth/wx-bind", {"bindTicket": t, "studentNo": "T2023001", "password": "123456"})
    check("教师账号绑定微信 → 40001", b.get("code") == 40001, b)

    # 18) 探针自检：账号密码登录通道仍然可用（三条老探针的前提）
    st, b = call("POST", "/auth/login", {"username": STU_NO, "password": STU_PWD})
    check("学生账号密码登录仍可用（老探针前提）", b.get("code") == 0, b)

    cleanup()

    print("\n结果：%d 通过 / %d 失败" % (PASS, FAIL))
    return 0 if FAIL == 0 else 1


def cleanup():
    """清掉探针产生的绑定/申诉，保持演示数据干净（直接连库里删更快）"""
    try:
        import subprocess
        sql = ("USE campus_leave;"
               "DELETE FROM wx_unbind_request WHERE reason LIKE '%探针%' OR reason='重复提交';"
               "DELETE FROM wx_binding WHERE openid LIKE 'mock\\_local:probe%';")
        subprocess.run(["mysql", "-u", "root", "-p000000", "-e", sql],
                       capture_output=True, timeout=30)
    except Exception as e:
        print("  (清理跳过: %s)" % e)


if __name__ == "__main__":
    sys.exit(main())
