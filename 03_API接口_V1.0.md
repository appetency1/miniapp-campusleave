# 校园请假管理系统——API 接口设计 V1.0

> 上游依据：《业务流程与状态机设计 V1.2（冻结版）》＋《数据库设计 V1.1（技术修订版）》＋ `sql/V1.0__schema.sql`
> 技术前提：Spring Boot 3.x + MySQL 8 + JWT；前后端分离；小程序端与学生/教师/管理员共用一套 API
> 版本：V1.0（接口契约冻结稿）｜日期：2026-10-17

---

## 0. 修订记录

| 日期 | 版本 | 改了什么 | 为什么 |
|---|---|---|---|
| 2026-11-18 | V1.0.1 | §1.5 分页默认值与上限改为 20/100；§4 上传响应去掉 `fileId`、说明 bizType 仅回显；§5.2 校验第 6 条改为 destination 必填；§5.4 详情主键改为 `applicationId`；§5.12 消息列表去掉分页参数；§6.1 工作台补充实际返回字段；§6.3 说明教师端字段名与学生端不同；§7 补 `/admin/overview`、`/admin/applications` | 契约与实现对齐。原稿的这些条目是设计阶段的假设，实现时按工程实际做了取舍（详见 `reviews/doc-vs-code-audit-2026-11-18.md`），此处回写，避免"文档说有、系统没有" |

> 本次只回写**已实现且更合理**的部分。仍存在差异、需要改代码的条目（40002 错误码使用、40102 过期区分、幂等键、消息分页等）在 `reviews/doc-vs-code-audit-2026-11-18.md` 的 B 类里逐条列出。

---

## 1. 总体约定

### 1.1 基础信息

```text
Base URL : /api/v1
协议      : HTTPS（本地调试可用 HTTP）
编码      : UTF-8
请求体    : application/json（文件上传为 multipart/form-data）
时间格式  : yyyy-MM-dd HH:mm:ss（Asia/Shanghai，UTC+08:00）
```

### 1.2 认证

```text
POST /api/v1/auth/login  → 返回 JWT
后续请求头：Authorization: Bearer <token>
Token 有效期：7 天（毕设简化，不做 refresh token）
```

- 密码使用 BCrypt 存储，接口不返回 `password_hash`。
- 账号被 `DISABLED` 时登录返回 `40103`，已签发的 token 在下一次请求校验时拒绝。

### 1.3 统一响应

```json
{
  "code": 0,
  "message": "ok",
  "data": {},
  "traceId": "b7c1e2f0"
}
```

- `code = 0` 表示成功；非 0 为业务错误。
- HTTP 状态码与业务码同时使用：参数错误 400、未登录 401、无权限 403、不存在 404、状态冲突 409、规则不满足 422、服务异常 500。
- 业务错误示例：

```json
{
  "code": 40901,
  "message": "该申请当前状态为「已销假」，不能再次审批",
  "data": { "currentStatus": "COMPLETED" }
}
```

### 1.4 错误码

| code | HTTP | 含义 |
|---|---:|---|
| 0 | 200 | 成功 |
| 40001 | 400 | 参数缺失或格式错误 |
| 40002 | 400 | 时间格式错误 / 结束时间不晚于开始时间 |
| 40101 | 401 | 未登录或 token 无效 |
| 40102 | 401 | token 已过期 |
| 40103 | 401 | 账号已禁用 |
| 40104 | 401 | 用户名或密码错误 |
| 40301 | 403 | 越权访问（非本人 / 非负责班级） |
| 40401 | 404 | 资源不存在 |
| 40901 | 409 | 状态冲突（条件更新失败，需刷新） |
| 40902 | 409 | 已存在待审批续假 |
| 40903 | 409 | 时间与已有有效申请重叠 |
| 40904 | 409 | 重复提交（幂等键冲突） |
| — | — | 同键不同请求体：复用 40901（换 Idempotency-Key 重试） |
| 42201 | 422 | 当前 effective_status 不允许该动作 |
| 42202 | 422 | 定位校验未通过（距离超范围） |
| 42203 | 422 | 核验记录不可处理（已关闭 / 已销假取代） |
| 42204 | 422 | 班级未配置辅导员 |
| 40905 | 409 | 微信绑定票据失效（过期 / 已用 / 篡改） |
| 40906 | 409 | 当前微信已绑定其他账号 |
| 40907 | 409 | 该学号已绑定其他微信（需申诉） |
| 40908 | 409 | 该学号已有待审核的解绑申诉 |
| 50201 | 502 | 微信接口调用失败（code 无效 / 已被使用 / 服务繁忙） |
| 50301 | 503 | 微信登录未配置（缺 WECHAT_APPID / WECHAT_SECRET） |
| 50000 | 500 | 服务器内部错误 |

### 1.5 分页与排序

```text
请求：page（默认 1）、size（默认 20，最大 200）
响应：{ "list": [], "total": 0, "page": 1, "size": 20 }
```

> **与服务端入口的关系**：Controller 上统一走 `PageQuery.clampPage/clampSize` 夹取 —— `page < 1` 按 1 处理，`size` 超界按 200 处理，**越界不报错**，避免前端因参数问题突然 400。
> **未实现 `sort`**：排序在各接口内部固定（待审批按提交时间升序、记录按提交时间降序），不开放前端传排序字段。原稿的 `sort=created_at,desc` 属于预留，实现时未做。
> **上限取 100 的理由**：最大的列表是全校申请记录，演示与造数量级在百条；100 条够翻页展示，又不至于被当成导出接口。

### 1.6 幂等与并发

| 场景 | 机制 |
|---|---|
| 创建申请 / 续假 | 请求头 `Idempotency-Key: <uuid>`（可选，推荐带）。V1.5 起服务端 10 分钟内同键回放首次成功响应（`idempotency_record` 表，键 = user_id + scope + key）；V1.8 起记录请求体 SHA-256 `request_hash`：**同键不同内容 → 40901**（不再静默回放）；不带 / 过期 / 换键仍按 `(student_id, leave_scene, start_time, end_time)` 查重（时间重叠 40903） |
| 审批 / 销假 / 核验 | 条件更新 `WHERE status='...'`，`affected_rows=0` → 40901 |
| 提交申请时间冲突 | 事务内 `SELECT ... FOR UPDATE` 锁学生行后复查，冲突 → 40903 |
| 续假并发 | `pending_app_id` 唯一键拦截第二条 PENDING → 40902 |

### 1.8 资源 URL 约定

```text
文件接口返回相对路径（如 /files/2026/10/uuid.jpg）
客户端展示时拼 BASE_URL（小程序端、Web 后台均同）
服务端静态映射：GET /files/** → 本地上传目录 uploads/
```

### 1.9 权限矩阵

| 资源 | STUDENT | TEACHER | ADMIN |
|---|---|---|---|
| 自己的申请 | CRUD（受状态约束） | — | — |
| 负责班级的申请 | — | 查看 / 审批 / 处理异常 | 查看（全校） |
| 续假 | 提交 / 撤回（自己的） | 审批（负责班级） | — |
| 销假 / 核验 | 发起（自己的） | 处理核验（负责班级） | — |
| 消息 | 自己的 | 自己的 | 自己的 |
| 账号 / 班级 / 辅导员关系 / 配置 | — | — | 管理 |
| 请假类型（V1.4） | — | — | 管理（新增 / 改名 / 启停 / 删除未使用） |
| 统计 | 个人 4 指标 | 负责班级 4 指标 | 全校 4 指标 |

> 所有接口在后端二次校验角色、数据范围与当前状态；前端隐藏按钮不构成权限控制。

---

## 2. 接口总览

| # | 方法 | 路径 | 角色 | 说明 |
|---|---|---|---|---|
| 1 | POST | /auth/login | 公开 | 登录 |
| 2 | POST | /auth/logout | 全部 | 退出 |
| 3 | GET | /auth/me | 全部 | 当前用户 |
| 4 | PUT | /auth/password | 全部 | 修改密码 |
| 5 | GET | /common/dictionaries | 全部 | 枚举字典 |
| 6 | POST | /files | 全部 | 上传材料/头像 |
| 7 | GET | /student/home | 学生 | 首页总览 |
| 8 | POST | /student/applications | 学生 | 提交申请 |
| 9 | GET | /student/applications | 学生 | 我的申请列表 |
| 10 | GET | /student/applications/{id} | 学生 | 申请详情 |
| 11 | POST | /student/applications/{id}/withdraw | 学生 | 撤回 |
| 12 | POST | /student/applications/{id}/cancel | 学生 | 取消 |
| 13 | POST | /student/applications/{id}/checkin/on-campus | 学生 | 校内确认结束 |
| 14 | POST | /student/applications/{id}/checkin/gps | 学生 | 离校 GPS 销假 |
| 15 | POST | /student/applications/{id}/checkin/manual-review | 学生 | 申请人工核验 |
| 16 | POST | /student/applications/{id}/extensions | 学生 | 申请续假 |
| 17 | POST | /student/extensions/{id}/withdraw | 学生 | 撤回续假 |
| 18 | GET | /student/extensions/{id} | 学生 | 续假详情 |
| 19 | GET | /student/messages | 学生 | 消息列表 |
| 20 | GET | /student/messages/unread-count | 学生 | 未读数 |
| 21 | POST | /student/messages/{id}/read | 学生 | 标记已读 |
| 22 | POST | /student/messages/read-all | 学生 | 全部已读 |
| 23 | GET | /student/stats | 学生 | 个人统计 |
| 24 | GET | /teacher/workbench | 教师 | 工作台 |
| 25 | GET | /teacher/applications | 教师 | 待审批/记录列表 |
| 26 | GET | /teacher/applications/{id} | 教师 | 申请详情 |
| 27 | POST | /teacher/applications/{id}/approve | 教师 | 批准 |
| 28 | POST | /teacher/applications/{id}/reject | 教师 | 驳回 |
| 29 | GET | /teacher/extensions | 教师 | 续假待审批列表 |
| 30 | GET | /teacher/extensions/{id} | 教师 | 续假详情 |
| 31 | POST | /teacher/extensions/{id}/approve | 教师 | 续假批准 |
| 32 | POST | /teacher/extensions/{id}/reject | 教师 | 续假驳回 |
| 33 | GET | /teacher/checkin-logs | 教师 | 异常/核验列表 |
| 34 | GET | /teacher/checkin-logs/{id} | 教师 | 核验详情 |
| 35 | POST | /teacher/checkin-logs/{id}/review | 教师 | 核验通过/驳回 |
| 36 | GET | /teacher/applications/overdue | 教师 | 逾期列表 |
| 37 | GET | /teacher/students | 教师 | 学生列表 |
| 38 | GET | /teacher/students/{id} | 教师 | 学生详情 |
| 39 | GET | /teacher/stats | 教师 | 班级统计 |
| 40 | GET/POST | /admin/users | 管理员 | 账号列表 / 新建 |
| 41 | PUT | /admin/users/{id}/status | 管理员 | 启用 / 禁用 |
| 42 | PUT | /admin/users/{id}/password | 管理员 | 重置密码 |
| 43 | GET/POST/PUT/DELETE | /admin/classes | 管理员 | 班级管理 |
| 44 | GET/POST/DELETE | /admin/teacher-classes | 管理员 | 辅导员-班级绑定 |
| 45 | GET/PUT | /admin/configs | 管理员 | 系统配置 |
| 46 | GET | /admin/stats | 管理员 | 全校统计 |
| 47 | PUT | /student/profile | 学生 | 维护紧急联系人 |
| 48 | GET | /teacher/badges | 教师 | 角标计数（轮询用） |
| 49 | GET | /teacher/notifications | 教师 | 站内通知列表 |
| 50 | GET | /teacher/notifications/unread-count | 教师 | 未读通知数 |
| 51 | POST | /teacher/notifications/{id}/read | 教师 | 标记通知已读 |
| 52 | GET | /admin/overview | 管理员 | 管理端概览 |
| 53 | GET | /admin/applications | 管理员 | 全校申请列表 |
| 54 | POST | /auth/wx-login | 公开 | 微信登录（code 换 openid） |
| 55 | POST | /auth/wx-bind | 公开 | 首次绑定学号 |
| 56 | POST | /auth/wx-unbind | 学生 | 主动解绑微信 |
| 57 | POST | /auth/wx-appeal | 公开 | 换微信申诉 |
| 58 | GET | /admin/wx-appeals | 管理员 | 解绑申诉列表 |
| 59 | POST | /admin/wx-appeals/{id}/approve | 管理员 | 通过并改绑 |
| 60 | POST | /admin/wx-appeals/{id}/reject | 管理员 | 驳回申诉 |
| 61 | DELETE | /admin/users/{id}/wx-binding | 管理员 | 强制解绑某账号微信 |
| 62 | GET | /admin/leave-types | 管理员 | 请假类型列表（含使用次数） |
| 63 | POST | /admin/leave-types | 管理员 | 新增请假类型 |
| 64 | PUT | /admin/leave-types/{id} | 管理员 | 请假类型改名 |
| 65 | PUT | /admin/leave-types/{id}/status | 管理员 | 启用 / 停用请假类型 |
| 66 | DELETE | /admin/leave-types/{id} | 管理员 | 删除未被引用的请假类型 |
| 67 | DELETE | /student/messages/{id} | 学生 | 删除消息（软删除，V1.5） |
| 68 | POST | /student/messages/{id}/unread | 学生 | 标为未读（V1.5） |
| 69 | POST | /admin/classes/{classId}/counselor | 管理员 | 原子改派辅导员（V1.6） |
| 70 | POST | /teacher/applications/{id}/revoke | 教师 | 撤销批准（V1.9，未开始或开始 2h 内） |
| 71 | POST | /admin/applications/{id}/approve | 管理员 | 代批（V1.9，待办池/纠错） |
| 72 | POST | /admin/applications/{id}/reject | 管理员 | 代驳回（V1.9） |
| 73 | POST | /admin/applications/{id}/reopen | 管理员 | 重开已驳回/撤回/取消的申请（V1.9） |
| 74 | POST | /admin/applications/{id}/close | 管理员 | 强制关闭（V1.9） |
| 75 | POST | /admin/applications/{id}/assign | 管理员 | 待审批申请指派教师（V1.9） |

---

## 3. 认证与公共

### 3.1 登录

```text
POST /api/v1/auth/login
权限：公开
```

请求：

```json
{ "username": "2023001001", "password": "******" }
```

响应：

```json
{
  "code": 0,
  "data": {
    "token": "eyJhbGciOi...",
    "expiresIn": 604800,
    "user": { "id": 3, "username": "2023001001", "role": "STUDENT", "realName": "李同学" }
  }
}
```

错误：40104（用户名或密码错误）、40103（账号禁用）、40105（失败过多已锁定）。

- 同源失败限流：5 分钟内失败 10 次 → 40105 锁 5 分钟。来源 IP 取 `remoteAddr`；仅当配置 `campus-leave.security.trust-proxy=true`（部署在可信反代后）才取 `X-Forwarded-For` 首段，直连时忽略该头，防止伪造头绕过限流。
- token 内带 `tv` claim（= 签发时的 `user.token_version`）；`JwtAuthFilter` 每次请求查库比对，不一致返回 401（旧 token 立即失效）。

### 3.1.1 退出登录

```text
POST /api/v1/auth/logout
权限：公开（有登录态则生效）
响应：{ "code": 0 }
```

- 携带有效 token 时，把该账号 `user.token_version` +1：此前签发的全部 token 立即失效（401），不再等 7 天自然过期。
- 未带 / 带失效 token 同样返回 `code=0`（客户端本来就会清本地 token）。

### 3.2 当前用户

```text
GET /api/v1/auth/me
权限：已登录
```

响应 `data`：

```json
{
  "id": 3, "username": "2023001001", "role": "STUDENT", "realName": "李同学",
  "phone": "13900000001", "avatar": null,
  "studentProfile": { "studentNo": "2023001001", "classId": 1, "className": "计算机2301", "counselorName": "张老师" }
}
```

### 3.3 修改密码

```text
PUT /api/v1/auth/password
权限：已登录（学生 / 教师 / 管理员均可改自己的）
请求：{ "oldPassword": "...", "newPassword": "..." }
响应：code=0
错误：40104 原密码不正确；40001 新密码不合法（< 6 位 / 与原密码相同）
```

- 必须校验原密码 —— 只凭 token 就能改密，等于 token 泄露即可永久接管账号。
- **长度下限 6 位**，与演示基线 `123456`、管理员重置口径保持一致。生产环境应收紧到 8 位以上并配合登录限流（见 `AGENTS §11`）。
- 管理员重置他人密码走 `PUT /admin/users/{id}/password`，**不需要原密码**，`newPassword` 同样 ≥6 位。
- 改密成功后该账号此前签发的全部 token 立即失效（`token_version` +1，旧 token 返回 401），需用新密码重新登录。

### 3.4 字典

```text
GET /api/v1/common/dictionaries
权限：已登录
```

```json
{
  "leaveScenes": [
    { "value": "OFF_CAMPUS", "label": "离校请假" },
    { "value": "ON_CAMPUS", "label": "校内请假" }
  ],
  "leaveTypes": [
    { "value": "SICK", "label": "病假" },
    { "value": "PERSONAL", "label": "事假" },
    { "value": "OTHER", "label": "其他" }
  ],
  "applicationStatus": [
    { "value": "PENDING", "label": "待审批" },
    { "value": "APPROVED", "label": "已通过" },
    { "value": "REJECTED", "label": "已驳回" },
    { "value": "WITHDRAWN", "label": "已撤回" },
    { "value": "CANCELLED", "label": "已取消" },
    { "value": "COMPLETED", "label": "已完成" }
  ],
  "materialTypes": [
    { "value": "MEDICAL_PROOF", "label": "诊断证明" },
    { "value": "LEAVE_FORM", "label": "请假单" },
    { "value": "OTHER", "label": "其他" }
  ],
  "checkTypes": [
    { "value": "GPS", "label": "定位销假" },
    { "value": "ON_CAMPUS_CONFIRM", "label": "校内确认" },
    { "value": "MANUAL_REVIEW", "label": "人工核验" }
  ],
  "reviewStatus": [
    { "value": "NONE", "label": "无" },
    { "value": "PENDING_REVIEW", "label": "待核验" },
    { "value": "APPROVED", "label": "核验通过" },
    { "value": "REJECTED", "label": "核验驳回" },
    { "value": "VOID", "label": "已关闭" }
  ],
  "notificationTypes": [
    { "value": "LEAVE_APPROVED", "label": "请假通过" },
    { "value": "LEAVE_REJECTED", "label": "请假驳回" },
    { "value": "EXTENSION_APPROVED", "label": "续假通过" },
    { "value": "EXTENSION_REJECTED", "label": "续假驳回" },
    { "value": "EXTENSION_AUTO_WITHDRAWN", "label": "续假自动撤回" },
    { "value": "START_REMINDER", "label": "开始提醒" },
    { "value": "OVERDUE_REMINDER", "label": "逾期提醒" },
    { "value": "CHECKIN_RESULT", "label": "销假结果" },
    { "value": "SYSTEM", "label": "系统通知" }
  ],
  "mockLocation": false,
  "campusCenter": { "lat": 30.000000, "lng": 120.000000 }
}
```

> `leaveTypes` 自 V1.4 起**读 `leave_type` 表**（只返回 ACTIVE，按 sort_no 排序；管理员在「请假类型」页改完后立即生效，无需重启）；内置三条的值与旧契约一致，客户端兼容。字典接口不返回已停用的类型。
> `mockLocation` / `campusCenter` 仅用于演示模拟定位（见《开发方案 V1.0》D-07）；`mockLocation=false` 时前端不显示「模拟位置」下拉。
> 详情接口的 `actions` 枚举：`CHECKIN`（销假）/ `EXTENSION`（续假）/ `WITHDRAW`（撤回）/ `CANCEL`（取消）/ `MANUAL_REVIEW`（申请人工核验）。

---

### 3.5 微信登录

```text
POST /api/v1/auth/wx-login
权限：公开
请求：{ "code": "wx.login 返回的临时凭证" }
```

响应 `data`（**两种都是 code=0**）：

已绑定：

```json
{
  "state": "BOUND",
  "token": "eyJhbGciOi...",
  "expiresIn": 604800,
  "user": { "id": 3, "username": "2023001001", "role": "STUDENT", "realName": "李同学" }
}
```

未绑定（首次使用 / 换了微信）：

```json
{
  "state": "UNBOUND",
  "bindTicket": "eyJhbGciOi...",
  "devMock": false
}
```

- **未绑定不是错误**：它是首次使用的正常入口。返回 4xx 的话小程序请求层会把 401 当"登录失效"直接跳登录页，绑定表单出不来。
- `code` 只能由服务端拿去调 `auth.code2Session` 换 openid，**前端传 openid 一律忽略**。
- `bindTicket` 有效期 5 分钟、一次性，只承载 openid，不含账号信息。
- `devMock` 仅开发态（后端配置了 `campus-leave.wechat.mock-openid`）为 true，前端据此显示调试用的账号密码入口。
- 该微信已绑定的账号被停用 → 40103；绑定的不是学生账号 → 40001；后端未配 AppID/Secret → 50301；微信接口报错 → 50201。

### 3.6 首次绑定学号

```text
POST /api/v1/auth/wx-bind
权限：公开（凭 bindTicket）
请求：{ "bindTicket": "...", "studentNo": "2023001001", "password": "******" }
```

响应 `data`：与 3.5 的 BOUND 结构完全相同（建绑定 + 直接下发 token）。

错误：

| 码 | 场景 |
|---|---|
| 40905 | 票据过期 / 已用过 / 被篡改 |
| 40104 | 学号或密码错误（与账号密码登录同码，防枚举学号） |
| 40906 | 当前微信已绑定其他账号 |
| 40907 | 该学号已绑定其他微信（换微信 → 走 3.8 申诉） |
| 40001 | 非学生账号 / 参数缺失 |
| 40103 | 账号已禁用 |

- 学号即 `user.username`（与 3.1 同一口径），不查 `student_profile`。
- 失败计数按 **openid** 计（10 次 / 5 分钟 → 40105），不按 IP —— 宿舍共用 NAT 出口会互相牵连。
- 票据只在绑定**成功**时作废，输错密码可在同一张票据上重试。

### 3.7 主动解绑微信

```text
POST /api/v1/auth/wx-unbind
权限：已登录（学生本人）
请求：{ "password": "******" }
响应：code=0
```

- 必须再输一次密码：只凭 token 就能解绑，等于手机被同事拿到就能把微信踢下线。
- 解绑后该微信下次进入回到 `UNBOUND`；已签发的 token **不受影响**（JWT 是账号凭证，不是微信凭证）。
- 错误：40104 密码不正确；40001 当前账号未绑定微信。

### 3.8 换微信申诉

```text
POST /api/v1/auth/wx-appeal
权限：公开（凭 bindTicket）
请求：{ "bindTicket": "...", "studentNo": "2023001001", "password": "******", "reason": "换了手机号" }
响应：code=0（提交成功，等待管理员审核）
```

- 触发场景：新微信查到 `UNBOUND`，但学号已被旧微信占用（40907）。
- 学号密码只用于**证明申诉人知道密码**，不签发任何令牌。
- 同一学号同时只允许一条 `PENDING` 申诉（40908），由数据库生成列唯一索引兜底。
- 错误：40905 票据失效；40906 当前微信已绑定其他账号；40908 已有待审申诉；40001 该学号尚未绑定（直接绑即可）。

## 4. 文件上传

```text
POST /api/v1/files
权限：已登录
Content-Type: multipart/form-data
字段：file（必填）、bizType（MATERIAL / AVATAR，仅回显，服务端不做分支处理）
限制：单文件 ≤ 10MB；允许 jpg / jpeg / png / pdf
```

响应：

```json
{ "code": 0, "data": { "fileName": "诊断证明.jpg", "fileUrl": "/files/2026/10/xxx.jpg", "fileSize": 82311, "mimeType": "image/jpeg", "bizType": "MATERIAL" } }
```

> **不返回 `fileId`**：材料归属在「提交申请」时随 `materials[]` 一起写 `leave_material`，上传阶段还没有 `application_id`，给一个孤立 id 没有使用方。原稿的 `fileId` 是早期"先建档再挂材料"设计的残留。
> **`bizType` 仅回显**：头像上传（AVATAR）当前没有前端入口，服务端只需原样带回，不做分支。以后真要支持，在这里加头像裁剪/尺寸校验。
> **上传成功返回的是未签名的永久路径**；读取时由详情接口补 `?exp=&sig=` 签名（见 §1.8）。所以前端**不要**把上传返回的 URL 直接放进 `<img>`，要用详情接口给的那个。
> **10MB 生效前提**：`application.yml` 必须配置 `spring.servlet.multipart.max-file-size=10MB` 与 `max-request-size=10MB`，否则会先被 Spring 默认的 1MB 拦成 500。

---

## 5. 学生端接口

### 5.1 首页总览

```text
GET /api/v1/student/home
权限：STUDENT
```

响应：

```json
{
  "code": 0,
  "data": {
    "now": "2026-10-17 11:20:00",
    "student": {
      "realName": "李同学", "studentNo": "2023001001",
      "className": "计算机科学与技术1班", "major": "计算机科学与技术",
      "grade": "2023", "counselorName": "张老师"
    },
    "current": {
      "applicationId": 12, "applicationNo": "LA202610170001",
      "leaveScene": "OFF_CAMPUS", "leaveType": "SICK",
      "startTime": "2026-10-17 08:00:00", "endTime": "2026-10-17 18:00:00",
      "status": "APPROVED", "effectiveStatus": "IN_PROGRESS", "overdue": false,
      "reason": "发烧就医", "destination": "市第一医院", "contactPhone": "13900000001",
      "approvedAt": "2026-10-16 17:30:00", "approvedBy": "张老师",
      "rejectReason": null, "hasPendingExtension": false,
      "submittedAt": "2026-10-16 09:02:00", "completedAt": null,
      "totalMillis": 36000000, "elapsedMillis": 12000000,
      "remainingMillis": 24000000, "overdueMillis": 0,
      "waitingMillis": 0, "beforeStartMillis": 0
    },
    "recent": [ { "applicationId": 11, "summary": "校内 · 事假", "status": "COMPLETED", "effectiveStatus": "COMPLETED", "startTime": "2026-10-10 09:00:00" } ],
    "stats": { "totalApplications": 7, "approved": 5, "completed": 2, "currentOverdue": 1,
               "offCampusCount": 3, "onCampusCount": 4, "averageDays": 0.3 }
  }
}
```

> `effectiveStatus` 由后端按 V1.2 §4.1 计算（WAITING_START / IN_PROGRESS / OVERDUE / 其他状态原样返回）。
>
> **M2 补充字段说明**（前端渲染所需，均为只读计算结果）：
> - `student`：首页头部与「我的」页需要的姓名 / 学号 / 班级 / 辅导员，避免前端再发 3 个请求。
> - `current` 的 `*Millis`：区间总长、已过、剩余、逾期、已等待、距开始，单位毫秒。
>   前端直接用它们算刻度尺百分比与大数字，**不在前端做时区换算**（避免 iOS 日期解析差异）。
> - `current.rejectReason`：驳回时取最新一条 `REJECT` 日志的 `comment`（主表无该字段）。
> - `stats`：与 §5.13 同源，便于首页「本学期概览」直接渲染。

### 5.2 提交申请

```text
POST /api/v1/student/applications
权限：STUDENT（仅本人）
请求头：Idempotency-Key: <uuid>（可选；建议带，10 分钟内同键返回首次结果）
```

请求：

```json
{
  "leaveScene": "OFF_CAMPUS",
  "leaveType": "SICK",
  "startTime": "2026-10-18 08:00:00",
  "endTime": "2026-10-18 18:00:00",
  "reason": "发烧就医",
  "destination": "市第一医院",
  "contactPhone": "13900000001",
  "materials": [
    { "materialType": "MEDICAL_PROOF", "fileName": "诊断证明.jpg", "fileUrl": "/files/2026/10/x.jpg", "fileSize": 82311, "mimeType": "image/jpeg" }
  ]
}
```

校验顺序（任一失败即返回）：

```text
1. 账号、角色、学生资料完整
2. 审批辅导员解析（V1.9）：班级有辅导员 → 写入 approver_teacher_id；没有辅导员不再拒绝（旧版 42204），
   申请进入管理员待办池（approver_teacher_id = NULL）
3. 枚举合法：leaveScene ∈ {OFF_CAMPUS, ON_CAMPUS}，leaveType ∈ 可用 leave_type（否则 40001）
4. startTime < endTime（40002）
5. startTime 不早于当前时间（40002）；V1.9 例外：整段已结束（endTime ≤ now）自动判定为「事后补假」
   is_retroactive=1 并允许提交（部分过去、部分未来仍 40002）
5.1 ON_CAMPUS 时时长 ≤ `ON_CAMPUS_MAX_HOURS` 小时（system_config，默认 24，40001）
5.2 本人不存在逾期未销假申请（APPROVED 且 actual_end_time IS NULL 且 end_time ≤ 当前时间，42201）
5.3 单次时长 ≤ `MAX_LEAVE_DAYS` 天（system_config，默认 7，42201，提示走线下学院审批）
5.4 病假（leaveType=SICK）且时长 > 48 小时：必须至少上传 1 个材料（40001）
6. OFF_CAMPUS 时 destination 必填且至少 2 个字符（40001）；ON_CAMPUS 可空
7. contactPhone 必填且匹配 ^1[3-9]\d{9}$（40001，前后端同校验）
8. 与本人有效申请（PENDING / APPROVED）无重叠（40903）；也不得与本人待审续假可能延长的区间重叠（40903）
9. 材料规则校验（V1.8：fileUrl 必须形如 /files/yyyy/MM/uuid.ext 且登记为本人上传 uploaded_file，否则 40001）
```

> `destination` 与 `contactPhone` 都是**硬性必填**。原稿写"建议填写（非强制）"，实现时按"辅导员要知道人去哪、出事能联系上"改成强制；数据库层没有加对应 CHECK（MySQL CHECK 无法表达"仅离校时必填"），由 Service 统一把守。

响应：

```json
{ "code": 0, "data": { "id": 13, "applicationNo": "LA202610180001", "status": "PENDING" } }
```

### 5.3 我的申请列表

```text
GET /api/v1/student/applications?filter=all
权限：STUDENT（仅本人）
```

- `filter` 六档（对应记录页筛选，M2 实现）：`all` 全部 / `active` 进行中（请假中+逾期）/ `pending` 待审批 / `approved` 已通过（待开始）/ `completed` 已销假 / `rejected` 已驳回。
- 另有 `closed`（所有已终结）、`overdue`（仅逾期）两个保留值，供后续筛选扩展。
- 列表项字段：`applicationId`、`applicationNo`、`leaveScene`、`leaveType`、`summary`（"离校 · 病假"）、`startTime`、`endTime`、`status`、`effectiveStatus`、`statusLabel`（展示态中文）、`subText`（一句话说明，如"还剩 3 小时 · 返校后定位销假"）。
- 排序：按 `startTime` 倒序。
- **筛选在后端做**（而非前端全量拉取后过滤），数据量大时也不会退化。

### 5.4 申请详情

```text
GET /api/v1/student/applications/{id}
权限：本人
```

响应 `data`：

```json
{
  "applicationId": 12, "applicationNo": "LA202610170001",
  "leaveScene": "OFF_CAMPUS", "leaveType": "SICK",
  "startTime": "2026-10-17 08:00:00", "endTime": "2026-10-17 18:00:00",
  "actualEndTime": null, "reason": "发烧就医", "destination": "市第一医院", "contactPhone": "13900000001",
  "status": "APPROVED", "effectiveStatus": "IN_PROGRESS", "overdue": false,
  "approvedBy": "张老师", "approvedAt": "2026-10-16 17:30:00", "approvalComment": "同意",
  "materials": [ { "id": 5, "fileName": "诊断证明.jpg", "fileUrl": "/files/..." } ],
  "checkinLogs": [ { "id": 21, "checkType": "GPS", "checkResult": "FAILED", "reviewStatus": "NONE", "checkTime": "2026-10-17 17:40:00", "distanceM": 320.5 } ],
  "extension": { "id": 7, "status": "PENDING", "requestedEndTime": "2026-10-18 12:00:00" },
  "actions": ["CHECKIN", "EXTENSION"]
}
```

> **主键字段名统一为 `applicationId`**（原稿此处写 `id`，与 §5.3 列表不一致）。学生端所有申请对象的标识字段都用 `applicationId`；**教师端例外**，用 `id`（见 §6.3）。

> `actions` 为后端按 `status + effective_status + leave_scene + 续假状态` 计算的可用动作集合，前端据此显示按钮。
> `approvedBy` / `approvalComment` 来源：`approved_by_user_id → user.real_name`，`approvalComment` 取该申请最新一条 `action ∈ {APPROVE, REJECT}` 的 `leave_approval_log.comment`（主表无此字段）。

### 5.5 撤回申请

```text
POST /api/v1/student/applications/{id}/withdraw
权限：本人；前置：status = PENDING
请求：{ "reason": "不需要了" }（选填）
响应：status → WITHDRAWN
错误：40901（状态已变化）、42201（非 PENDING）
```

> `reason` 写入 `leave_approval_log.comment`（主表无 `withdraw_reason` 字段）；`WITHDRAWN` 不写 `cancel_reason`（那是取消专用）。

### 5.6 取消申请

```text
POST /api/v1/student/applications/{id}/cancel
权限：本人；前置：status = APPROVED 且 effective_status = WAITING_START
请求：{ "reason": "行程取消" }
响应：status → CANCELLED；写 cancel_reason / cancelled_at / cancelled_by_user_id
错误：42201（非 WAITING_START）
```

> 前置仅要求 `effective_status = WAITING_START`（01 §9 未设"有待审续假不得取消"约束）；取消时若存在 PENDING 续假，一并自动撤回。

### 5.7 校内确认结束

```text
POST /api/v1/student/applications/{id}/checkin/on-campus
权限：本人；前置：leave_scene = ON_CAMPUS 且 effective_status ∈ {IN_PROGRESS, OVERDUE}
请求：无（或 { "remark": null }）
```

响应：

```json
{ "code": 0, "data": { "status": "COMPLETED", "actualEndTime": "2026-10-18 10:12:00", "overdueAtCompletion": true, "delayMinutes": 72 } }
```

写库：单条 UPDATE 同时改 `status` + `actual_end_time`；插入 `leave_checkin_log`（ON_CAMPUS_CONFIRM / PASSED / NONE）；自动撤回 PENDING 续假；写日志与通知。

错误：42201（WAITING_START 或场景不符）、40901（已处理）。

> 完成销假（5.7 / 5.8 / 6.11 人工核验通过）时，统一执行以下副作用：
> ① 本申请历史 `GPS FAILED AND review_status=NONE` 记录关闭（`closed_at` + `SUPERSEDED_BY_LATER_PASSED`）；
> ② 本申请 `PENDING_REVIEW` 记录置 `VOID` + `SUPERSEDED_BY_SELF_CHECKIN`；
> ③ 自动撤回 PENDING 续假（`WITHDRAWN` + `AUTO_WITHDRAWN_BY_COMPLETION`）。

### 5.8 离校 GPS 销假

```text
POST /api/v1/student/applications/{id}/checkin/gps
权限：本人；前置：leave_scene = OFF_CAMPUS 且 effective_status ∈ {IN_PROGRESS, OVERDUE}
```

请求：

```json
{ "latitude": 30.123456, "longitude": 120.123456, "accuracy": 25.0 }
```

服务端：

```text
distance = Haversine(点, 校园中心)
读取 system_config.OFF_CAMPUS_CHECK_RADIUS_M
```

响应（通过）：

```json
{ "code": 0, "data": { "passed": true, "distanceM": 86.4, "status": "COMPLETED", "actualEndTime": "2026-10-18 10:15:00" } }
```

响应（未通过，HTTP 422）：

```json
{
  "code": 42202,
  "message": "定位距离超出允许范围",
  "data": { "passed": false, "distanceM": 320.5, "allowedRadiusM": 100, "options": ["RETRY", "MANUAL_REVIEW"] }
}
```

> 未通过时插入 `leave_checkin_log`（GPS / FAILED / NONE，记录 distance_m），不改变主状态。
> 精度容差（V1.8）：`accuracy` 若传入必须 ≤ `CHECKIN_MAX_ACCURACY_M`（默认 100 米），否则 40001 要求重新定位。

### 5.9 申请人工核验

```text
POST /api/v1/student/applications/{id}/checkin/manual-review
权限：本人；前置：effective_status ∈ {IN_PROGRESS, OVERDUE}（待开始 / 待审批 / 已完成 / 已撤回一律 42204），且本申请存在 GPS FAILED 记录，且当前无 PENDING_REVIEW 记录（申请行加 FOR UPDATE，并发只产生一条）
```

请求：

```json
{ "reason": "定位漂移，实际已返校", "evidenceUrl": "/files/..." }
```

响应：

```json
{ "code": 0, "data": { "checkinLogId": 22, "reviewStatus": "PENDING_REVIEW" } }
```

错误：42203（无 GPS 失败记录 / 已有待审核验）、40901。

> 实现：新建一条 `leave_checkin_log`（`check_type=MANUAL_REVIEW`、`check_result=FAILED`、`review_status=PENDING_REVIEW`、`distance_m` 复制最近一条 GPS FAILED 的距离、`evidence_url` 保存请求里的 `evidenceUrl`），**不改写原 GPS 记录**（配合《开发方案 V1.0》D-01，符合 02 §12.3 矩阵）。`evidenceUrl` 只收本站上传接口返回、且登记为本人上传的相对路径（V1.8 `uploaded_file`），否则 40001；教师核验详情里以签名 URL 返回 `evidenceUrl`。学生每次申请核验留一条独立记录，"驳回后再次申请"天然成立。

### 5.10 申请续假

```text
POST /api/v1/student/applications/{id}/extensions
权限：本人；前置：effective_status ∈ {IN_PROGRESS, OVERDUE}
请求头：Idempotency-Key（可选，语义同 5.2）
```

请求：

```json
{ "requestedEndTime": "2026-10-19 12:00:00", "reason": "病情未愈" }
```

校验：

```text
requestedEndTime > max(end_time, now)   （42201）
与本人其他有效申请无重叠               （40903，提交预检 + 审批复查）
同一申请无 PENDING 续假                （40902）
```

响应：`{ "id": 8, "status": "PENDING" }`。主申请 `end_time` 不变。

### 5.11 撤回续假

```text
POST /api/v1/student/extensions/{id}/withdraw
权限：本人；前置：status = PENDING
响应：status → WITHDRAWN；主申请不变
```

### 5.12 消息

```text
GET    /api/v1/student/messages?isRead=
GET    /api/v1/student/messages/unread-count
POST   /api/v1/student/messages/{id}/read
POST   /api/v1/student/messages/{id}/unread
POST   /api/v1/student/messages/read-all
DELETE /api/v1/student/messages/{id}
```

列表项：id、type、title、content、businessType、businessId、isRead、createdAt。
未读数响应：`{ "unread": 3 }`。

**删除消息（V1.5，软删除）**：只允许删自己的消息；不存在 / 别人的 / 已删除的一律 `40401`。
`notification.deleted` 置 1 而非物理删行 —— 逾期 / 开始提醒每次进首页会按 `dedup_key` 重发，
删行会被重新插入（"删了又回来"）；保留行占住去重键，重发只刷标题内容、不复活。
列表、未读数、全部已读、单条已读都会过滤 `deleted = 1` 的行。

**标为未读（V1.5）**：与标为已读同口径——只能改自己的消息，不存在 / 别人的 / 已删的 `40401`；`is_read` 置 0 后重新计入未读数。前端消息页左滑操作区提供「标为已读 / 标为未读」+「删除」。

> **不分页**：`isRead` 传 `false` 表示"只看未读"，不传或传 true 表示全部。消息量在本系统量级（一人几十条）下一次拉完更快，加 `page/size` 反而多一次点击。列表按「未读优先 + 时间倒序 + id 倒序」排序，同秒插入也稳定。
> 若日后单用户消息过百，再按 §1.5 补 `page/size`，响应改 `PageResult`，属于向后兼容的增量。

### 5.13 个人统计

```text
GET /api/v1/student/stats
```

```json
{
  "totalApplications": 12,
  "approved": 9,
  "completed": 7,
  "currentOverdue": 1
}
```

> 口径：续假不计入申请数；逾期数为当前 `effective_status = OVERDUE` 的数量。

### 5.14 学生档案（紧急联系人）

```text
PUT /api/v1/student/profile
权限：STUDENT
请求：{ "emergencyContact": "李建国", "emergencyPhone": "13700000001" }
响应：code=0
```

- 只能改自己的档案；字段传空串表示清空该项。
- `emergencyContact` ≤ 50 字；`emergencyPhone` 需匹配 `^1[3-9]\d{9}$`。
- **为什么由学生维护**：紧急联系人属于学生档案，教师的数据边界是"负责班级的请假数据"，不该能改档案；管理员只在开户时录初始值，家长换号必须学生自己能改。

---

## 6. 教师端接口

### 6.1 工作台

```text
GET /api/v1/teacher/workbench
权限：TEACHER
```

```json
{
  "pendingCount": 3,
  "inProgressCount": 8,
  "abnormalCount": 2,
  "overdueCount": 1,
  "pendingExtensionCount": 1,
  "todos": [ { "type": "APPLICATION", "id": 12, "studentName": "李同学", "summary": "离校 · 病假", "timeRange": "今天 10:00-20:00" } ],
  "recentProcessed": [ /* 最近 5 条已终结申请，字段同列表行 */ ],
  "todayStats": { "processed": 6, "approved": 5, "rejected": 1, "cancelled": 0 }
}
```

> `abnormalCount` = **待核验销假数**（`review_status=PENDING_REVIEW`），不含逾期；逾期单独给 `overdueCount`。
> `todos` 里 `type` 有两种：`APPLICATION`（待审批，带 `id`）、`CHECKIN`（待核验，带 `checkinId` 与 `distanceM`）。前端据此决定点进去开哪个抽屉。
> `recentProcessed` / `todayStats` 是 M5 后台工作台右侧栏需要的数据，原稿没有，实现时补上。

### 6.2 申请列表（待审批 / 记录）

```text
GET /api/v1/teacher/applications?tab=pending|records&status=&classId=&keyword=&startDate=&endDate=&page=&size=
权限：TEACHER（仅负责班级）
```

- `tab=pending`：`status = PENDING`，按申请时间升序。
- `tab=records`：全部状态，支持学生姓名/学号、班级、场景、类型、时间范围筛选。
- 数据范围：`teacher_class → class_id → student_profile`；无辅导员关系时返回空列表。

### 6.3 申请详情

```text
GET /api/v1/teacher/applications/{id}
权限：负责班级
```

**字段与学生详情"内容等价、命名不同"** —— 教师端为后台表格服务，字段名更短：

| 含义 | 学生端 | 教师端 |
|---|---|---|
| 申请主键 | `applicationId` | `id` |
| 展示态 | `effectiveStatus` | `effective` |
| 单号 | `applicationNo` | `no` |
| 场景 / 类型 | `leaveScene` / `leaveType`（枚举） | `scene` / `type`（**直接给中文**，如「离校 · 病假」） |
| 材料 | `materials[].fileName` / `fileUrl` | `materials[].name` / `url` |
| 销假记录 | `checkinLogs[]` | `checkins[]` |

另含：学生信息（姓名/学号/班级/电话/紧急联系人）、审批记录、材料、销假记录、续假记录。

> 原稿写「字段同学生详情」，实现时没有照做：后台表格是服务端直接给中文标签，省掉前端一层映射；小程序是客户端有字典、自己映射。两种都合理，**但不要试图统一** —— 统一意味着后台要多引一份字典。回写此表是为了让写客户端的人知道该取哪个键。

### 6.4 批准

```text
POST /api/v1/teacher/applications/{id}/approve
权限：负责班级；前置：status = PENDING
请求：{ "comment": "同意" }（选填）
```

服务端（事务）：

```text
1. SELECT ... FOR UPDATE 校验 status = PENDING 与数据范围
2. UPDATE leave_application SET status='APPROVED', approved_by_user_id=?, approved_at=NOW()
   WHERE id=? AND status='PENDING'
3. 写 leave_approval_log（APPROVE）
4. 创建通知（审批通过）
```

- **事后补假（V1.9）**：`is_retroactive=1` 时第 2 步直接写 `status=COMPLETED, actual_end_time=end_time`（日志 PENDING→COMPLETED），不产生逾期。
- **数据范围（V1.9）**：申请快照 `approver_teacher_id` 等于当前教师时放行（转班后旧待办仍归原辅导员），否则按当前负责班级校验。
- **撤销批准（V1.9）**：`POST /teacher/applications/{id}/revoke { "reason": "..." }`，仅 `WAITING_START` 或 `IN_PROGRESS` 且开始 ≤ 2 小时；状态退回 PENDING、撤回待审续假、写日志 REVOKE_APPROVE 并通知学生。

错误：40901（已被处理）、40301（非负责班级）、42201。

### 6.5 驳回

```text
POST /api/v1/teacher/applications/{id}/reject
权限：负责班级；前置：status = PENDING
请求：{ "reason": "理由不充分" }（必填）
```

响应：status → REJECTED；通知学生；日志 action=REJECT。

### 6.6 续假列表 / 详情

```text
GET /api/v1/teacher/extensions?status=PENDING&page=&size=
GET /api/v1/teacher/extensions/{id}
权限：负责班级
```

### 6.7 续假批准

```text
POST /api/v1/teacher/extensions/{id}/approve
权限：负责班级；前置：extension.status = PENDING 且主申请 status = APPROVED 且未 COMPLETED
请求：{ "comment": "同意延长" }
```

事务（统一锁序）：

```text
1. SELECT leave_application ... FOR UPDATE（校验 status=APPROVED 且 actual_end_time IS NULL）
2. SELECT leave_extension ... FOR UPDATE（校验 status=PENDING）
3. 复查 requested_end_time 与本人其他有效申请无重叠（40903）
4. UPDATE leave_extension SET status='APPROVED' ...
5. UPDATE leave_application SET end_time = requested_end_time ...
6. 写日志（EXTENSION_APPROVE）与通知
```

错误：40901、40902、40903、42201（主申请已 COMPLETED → 续假自动 WITHDRAWN 并返回 40901；**WITHDRAWN 在独立事务里先提交，不会随 40901 回滚**）。
补充（V1.9）：批准时加锁顺序 `leave_application → leave_extension`（FOR UPDATE）；`requested_end_time` 必须晚于当前 `end_time`；
提交续假时 `requested_end_time - baseline ≤ MAX_LEAVE_DAYS`（默认 7 天，超过 42201）。

### 6.8 续假驳回

```text
POST /api/v1/teacher/extensions/{id}/reject
权限：负责班级；前置：PENDING
请求：{ "reason": "..." }（必填）
响应：extension.status → REJECTED；主申请 end_time 不变
```

### 6.9 异常 / 核验列表

```text
GET /api/v1/teacher/checkin-logs?reviewStatus=PENDING_REVIEW&checkResult=FAILED&page=&size=
权限：负责班级
```

列表项：id、applicationId、studentName、checkType、checkResult、reviewStatus、distanceM、checkTime、reviewedAt。

### 6.10 核验详情

```text
GET /api/v1/teacher/checkin-logs/{id}
权限：负责班级
```

含：申请信息、定位距离、失败原因、学生核验理由、历史记录（同申请的其他 checkin 记录）。

### 6.11 核验通过 / 驳回

```text
POST /api/v1/teacher/checkin-logs/{id}/review
权限：负责班级；前置：review_status = PENDING_REVIEW
请求：{ "action": "APPROVE" | "REJECT", "comment": "..." }
```

- APPROVE：`review_status=APPROVED`、`closed_at=NOW()`；主申请单条 UPDATE → COMPLETED，`actual_end_time` = **学生提交核验的时刻**（`leave_checkin_log.check_time`，不是教师点通过的时间）；`overdue_at_completion` / `delay_minutes` 同样按 `check_time` 相对 `end_time` 计算；审核时间只记 `reviewed_at`；写日志（MANUAL_REVIEW）与通知。
- REJECT：`review_status=REJECTED`、`closed_at=NOW()`；主申请保持 APPROVED（effective_status 仍为 IN_PROGRESS/OVERDUE）；允许学生重新定位或再次申请核验。

错误：42203（已关闭 / 已被自助销假取代 VOID）、40901。

> 若主申请此时已 COMPLETED（学生自助销假成功），系统将该记录置 `VOID`（`close_reason=SUPERSEDED_BY_SELF_CHECKIN`、`closed_at=NOW()`）并返回 42203，不允许重复审批。**VOID 同样独立提交，不回滚**。
> 核验 APPROVE 时，与销假一致，需执行：① 自动撤回 PENDING 续假；② 写 `overdue_at_completion` / `delay_minutes` 快照（完成时已逾期则记 1 与分钟数）。

### 6.12 逾期列表

```text
GET /api/v1/teacher/applications/overdue?classId=&page=&size=
权限：负责班级
```

条件：`status='APPROVED' AND actual_end_time IS NULL AND end_time <= NOW()`；返回实时计算值（非持久状态）。

### 6.13 学生列表 / 详情

```text
GET /api/v1/teacher/students?keyword=&classId=&page=&size=
GET /api/v1/teacher/students/{id}
权限：负责班级
```

学生详情：基本信息、请假概况（申请数/批准数/完成数/当前状态）、最近申请。

### 6.14 班级统计

```text
GET /api/v1/teacher/stats?classId=
```

```json
{ "totalApplications": 42, "approved": 35, "completed": 30, "currentOverdue": 2 }
```

---

### 6.15 角标计数（轮询用）

```text
GET /api/v1/teacher/badges
权限：TEACHER
```

```json
{ "pending": 2, "review": 1, "cancelled7d": 3, "unread": 1 }
```

> 后台每 **5 秒**轮询一次。**不复用 `/workbench`**：那个要先拉全部申请再算待办，轮询会把性能问题放大；这里只跑几个 count。
> `cancelled7d` = 近 7 天学生主动取消的申请数（"老师批了假、学生又取消"的坏账来源）；`unread` = 教师未读通知数。

### 6.16 站内通知

```text
GET  /api/v1/teacher/notifications?unreadOnly=false
GET  /api/v1/teacher/notifications/unread-count
POST /api/v1/teacher/notifications/{id}/read
权限：TEACHER
```

列表项：`id / type / title / content / businessId / isRead / createdAt`，最多 30 条，不分页。

- 目前只有一类：`APPLICATION_CANCELLED`（学生取消了已批准的请假）。
- 写入时机：`StudentCommandService.cancel()`，接收人是该生所在班级的辅导员。
- 标记已读只能操作自己的，靠 `receiver_id` 条件兜住越权。
- **为什么教师不建消息中心**（04 D-04）：教师端已有角标与待办，再建一套消息体系会分裂；学生端才需要完整消息流。

---

## 7. 管理端接口

### 7.1 账号

```text
GET  /api/v1/admin/users?role=&keyword=&page=&size=
POST /api/v1/admin/users
     { "username": "2023001001", "realName": "李同学", "role": "STUDENT", "phone": "...", "initialPassword": "..." }
PUT  /api/v1/admin/users/{id}/status     { "status": "ACTIVE" | "DISABLED" }
PUT  /api/v1/admin/users/{id}/password   { "newPassword": "..." }
```

- 新建 STUDENT：必须同时提供 `studentNo`、`classId`（一个事务内建 user + student_profile）。
- 新建 TEACHER：提供 `teacherNo`、`department`。
- username 全局唯一（40904）。
- 启用/停用账号、重置密码都会把 `user.token_version` +1：该账号旧 token 立即失效（停用后 40103，其余 401），需重新登录。

### 7.2 班级

```text
GET    /api/v1/admin/classes?keyword=&page=&size=
POST   /api/v1/admin/classes      { "className": "...", "classCode": "...", "major": "...", "grade": "..." }
PUT    /api/v1/admin/classes/{id}
DELETE /api/v1/admin/classes/{id}   （软删：status=DISABLED；存在 ACTIVE 学生时 40901）
```

> 班级不物理删除，统一走 `status=DISABLED`（与 02 §26 一致）。

### 7.3 辅导员-班级绑定

```text
GET    /api/v1/admin/teacher-classes?teacherId=&classId=
POST   /api/v1/admin/teacher-classes   { "teacherId": 2, "classId": 3 }
DELETE /api/v1/admin/teacher-classes/{id}
POST   /api/v1/admin/classes/{classId}/counselor   { "teacherId": 2 }   // 原子改派（新增）
```

- `teacherId` **全链路统一是 `user.id`**（与 `/admin/users` 返回的 `id` 同一套主键）；GET 返回值、POST/PUT 入参、查询过滤都按 user.id。`teacher_class.teacher_id` 存 `teacher_profile.id`，只在服务端换算一次。
- `class_id` 唯一（一个班级只能有一个辅导员），重复绑定 40901。
- 解绑后该班级学生提交申请会进入管理员待办池（V1.9；旧版直接 42204 拒绝已取消）。
- **改派**走 `POST /admin/classes/{classId}/counselor`：同一事务内「查旧绑定（FOR UPDATE）→ 换人 / 无旧绑定则新建」，选的是原辅导员时无操作返回 `changed=false`。前端不再「先 DELETE 再 POST」，避免后一步失败留下无辅导员班级。

### 7.4 系统配置

```text
GET /api/v1/admin/configs
PUT /api/v1/admin/configs/{key}   { "configValue": "120" }
```

可配置项：`CAMPUS_CENTER_LAT`、`CAMPUS_CENTER_LNG`、`OFF_CAMPUS_CHECK_RADIUS_M`、`START_REMINDER_WINDOW_MINUTES`、`MOCK_LOCATION`（演示模拟定位开关，默认 false）。

### 7.5 全校统计

```text
GET /api/v1/admin/stats?startDate=&endDate=
```

```json
{ "totalApplications": 320, "approved": 280, "completed": 250, "currentOverdue": 6, "pending": 12 }
```

> 时间范围按 `created_at`（提交时间）过滤，左闭右开：`startDate 00:00` ≤ t < `endDate+1 00:00`。

### 7.6 管理端概览

```text
GET /api/v1/admin/overview
权限：ADMIN
```

```json
{
  "stats": { "studentTotal": 31, "todayApplications": 4, "inProgress": 6, "pending": 3 },
  "deltas": { "todayApplications": 1, "studentTotal": 2 },
  "trend":  [ { "date": "11-12", "total": 8, "approved": 6 } ],
  "types":  [ { "type": "SICK", "count": 12 } ],
  "typeTotal": 128,
  "recent": [ /* 最近动态，字段同列表行 */ ],
  "alerts": [ /* 需要管理员关注的事项 */ ]
}
```

> 概览页专用：4 个统计卡 + 7 日双线折线 + 类型环形 + 最近动态。`deltas` 是「今日 vs 昨日」的近似环比，不追求精确。

### 7.7 全校申请列表

```text
GET /api/v1/admin/applications?scope=pending|done|all&review=PENDING_REVIEW&keyword=&page=&size=
权限：ADMIN
```

- `scope=pending` 只给待审批；`scope=done` 给已处理；不传为全部。
- `review=PENDING_REVIEW` 只给"有人工核验待处理"的申请（管理端异常核验页用）。
- `keyword` 匹配学生姓名 / 学号 / 班级。
- 列表行比教师端多带 `needReview`、`approvedByName`、`cancelReason`。
- 分页在数据库完成（`selectPage`，2026-12-23 起；此前为全表加载 + 内存切片）；关键词先把姓名/学号/班级名解析成学生 id 再过滤，只加载本页关联数据。

> 7.6 / 7.7 支撑后台概览与全校列表。V1.9 起管理端增加**代批 / 纠错**动作（待办池、误操作重开/关闭），见 §7.8；核验动作仍归辅导员（§6）。
>
> §7.7 参数补充（V1.8/V1.9）：`status=REJECTED|APPROVED|COMPLETED|PENDING` 后端按主状态过滤；`pool=true` 只返回 `PENDING 且 approver_teacher_id IS NULL` 的管理员待办池。

### 7.8 管理员代批与纠错（V1.9）

```text
POST /api/v1/admin/applications/{id}/approve  { "comment": "..." }   PENDING → APPROVED（补假直接 COMPLETED）
POST /api/v1/admin/applications/{id}/reject   { "reason": "..." }    PENDING → REJECTED
POST /api/v1/admin/applications/{id}/reopen   { "reason": "..." }    REJECTED/WITHDRAWN/CANCELLED → PENDING
POST /api/v1/admin/applications/{id}/close    { "reason": "..." }    PENDING/APPROVED（未完成）→ CANCELLED
POST /api/v1/admin/applications/{id}/assign   { "teacherId": 2 }     待审批申请指派给某位教师（user.id）
```

- 日志 action 分别为 `ADMIN_APPROVE` / `ADMIN_REJECT` / `ADMIN_REOPEN` / `ADMIN_CLOSE`，并通知学生；指派通知教师 `APPLICATION_ASSIGNED`。
- 停用教师（`PUT /admin/users/{id}/status`）时，其名下待审批申请 `approver_teacher_id` 清空并回到管理员待办池（通知管理员 `APPLICATION_POOL`）。

---

### 7.5 微信绑定与申诉

```text
GET    /api/v1/admin/wx-appeals?status=PENDING&page=1&size=20   权限：管理员
POST   /api/v1/admin/wx-appeals/{id}/approve                    权限：管理员
POST   /api/v1/admin/wx-appeals/{id}/reject   { "note": "..." }  权限：管理员
DELETE /api/v1/admin/users/{id}/wx-binding                      权限：管理员
```

`wx-appeals` 列表项：

```json
{
  "id": 5, "userId": 4, "studentNo": "2023001001", "realName": "李同学",
  "className": "计算机科学与技术1班", "reason": "换了新手机，旧微信不再使用",
  "status": "PENDING", "reviewNote": "", "createdAt": "2026-12-02 22:56"
}
```

- **approve**：同一事务内「删旧绑 → 建新绑 → 改状态」，学生下次进小程序直接到首页；旧微信立即失效。若申诉人的新微信在此期间已绑到别的学号 → 40906。
- **reject**：只改状态，绑定不动。已处理的申诉再次审核 → 40901。
- **DELETE /admin/users/{id}/wx-binding**：学生线下找来的运维入口，语义与申诉通过相同（只解绑，不代绑）。
- 账号列表（7.1）每行新增 `wxBound` 字段（教师/管理员恒为 false）。

### 7.8 请假类型管理（V1.4）

```text
GET    /api/v1/admin/leave-types              权限：管理员   类型列表（含使用次数）
POST   /api/v1/admin/leave-types              { "name": "丧假" }   权限：管理员
PUT    /api/v1/admin/leave-types/{id}         { "name": "病假X" }  权限：管理员   改名
PUT    /api/v1/admin/leave-types/{id}/status  { "status": "DISABLED" } 权限：管理员   启停
DELETE /api/v1/admin/leave-types/{id}         权限：管理员   删除（仅未被引用的）
```

`GET /admin/leave-types` 列表项：

```json
{
  "id": 1, "code": "SICK", "name": "病假", "sortNo": 10,
  "status": "ACTIVE", "usageCount": 48
}
```

- 新建只填 `name`（必填、≤20 字、全表唯一），`code` 由服务端生成（`LT01`、`LT02`…）。
- 规则：**被任何申请引用过的类型不能删** → `40901`（提示改用停用）；停用 / 删除最后一个 ACTIVE 类型 → `40901`；重名 → `40904`；名称空 / 超长 → `40001`；不存在 → `40401`。
- 停用后：字典接口不再返回该类型（学生端不可选），提交该类型 → `40001 请假类型不存在或已停用`；历史申请照常显示名称。
- 三端展示随之变化：教师端 / 管理端列表的 `type`、`summary` 中文名，学生端首页 `leaveTypeLabel` 与详情 `leaveTypeLabel`，管理概览「请假类型分布」图例，全部走 `LeaveTypeService.label(code)`（缓存），改名后立即生效。
- 权限：仅 ADMIN（未登录 401，学生 / 教师 403 `40301`）。

## 8. 状态守卫与业务规则映射

| 接口 | 前置条件（服务端强制） | 失败码 |
|---|---|---|
| 撤回申请 | `status = PENDING` 且本人 | 42201 / 40301 |
| 取消申请 | `status = APPROVED` 且 `effective_status = WAITING_START` | 42201 |
| 校内确认结束 | `leave_scene = ON_CAMPUS` 且 `effective_status ∈ {IN_PROGRESS, OVERDUE}` | 42201 |
| GPS 销假 | `leave_scene = OFF_CAMPUS` 且 `effective_status ∈ {IN_PROGRESS, OVERDUE}` | 42201 / 42202 |
| 申请核验 | 最近 GPS 记录 FAILED 且无待审核验 | 42203 |
| 申请续假 | `effective_status ∈ {IN_PROGRESS, OVERDUE}` 且 `requested_end_time > max(end_time, now)` | 42201 / 40902 / 40903 |
| 审批请假 | `status = PENDING` 且负责班级 | 40901 / 40301 |
| 审批续假 | 续假 PENDING、主申请 APPROVED 且未完成、无时间冲突 | 40901 / 40903 |
| 核验处理 | `review_status = PENDING_REVIEW` 且主申请未 COMPLETED | 42203 |
| 提交申请 | 班级有辅导员、时间合法、无重叠、无重复提交 | 42204 / 40002 / 40903 / 40904 |

> `effective_status` 一律由后端 `f(status, start_time, end_time, actual_end_time, now)` 计算，接口不可直接写入 `IN_PROGRESS / OVERDUE`。

---

## 9. 关键时序

### 9.1 提交 → 审批 → 消息

```text
学生 POST /student/applications
  → 校验（班级辅导员、时间、冲突、幂等）
  → INSERT leave_application(PENDING) + leave_material
  → 日志 SUBMIT
教师 GET /teacher/applications?tab=pending
教师 POST /teacher/applications/{id}/approve
  → 条件更新 PENDING→APPROVED
  → 日志 APPROVE + notification
学生 GET /student/applications/{id} → effective_status 计算展示
```

### 9.2 离校销假（失败 → 核验）

```text
学生 POST .../checkin/gps
  → 距离 > 半径：INSERT checkin_log(FAILED) → 42202
学生 POST .../checkin/manual-review
  → 该记录 review_status = PENDING_REVIEW
教师 GET /teacher/checkin-logs?reviewStatus=PENDING_REVIEW
教师 POST /teacher/checkin-logs/{id}/review {APPROVE}
  → 记录 APPROVED + closed_at；主申请 COMPLETED；日志 + 通知
```

### 9.3 续假并发

```text
学生提交续假 → 生成列 pending_app_id = application_id，唯一键拦截第二条 → 40902
教师批准 → 锁 application → 锁 extension → 复查冲突 → 更新 end_time
学生此时销假 → 事务内自动撤回 PENDING 续假（WITHDRAWN + 原因）
```

---

## 10. 非功能约定

- **日志**：每个请求记录 traceId；关键操作写 `leave_approval_log`。
- **审计**：审批、销假、核验、撤回、取消不可物理删除。
- **限流**：登录接口 5 次/分钟/IP；其余 60 次/分钟/用户（毕设可用内存限流）。
- **文件**：上传后返回相对 URL，服务端校验扩展名与大小；不保存 GPS 原始轨迹。
- **时区**：服务端 JVM 与 MySQL 统一 `Asia/Shanghai`。

---

## 11. 待确认 / Non-goals

**已关闭（M0 决策）**
1. ~~消息接口是否提供给教师~~ → **不提供**。通知接收方仅学生；教师靠工作台实时角标 + 逾期列表，不建消息中心（《开发方案 V1.0》D-04）。
2. ~~撤销已批准申请是否需管理员审批~~ → 不需要，学生取消（WAITING_START）即可。

**待确认**
1. 材料是否按请假类型强制（当前全部选填，接口预留校验点）。
2. 教师端是否需要"导出"（Excel）——当前 Non-goal。

**Non-goals（V1.0）**
- 多级审批、审批流引擎
- 微信订阅消息推送（仅站内消息）
- 定位轨迹、后台持续定位
- 材料在线预览 / OCR
- 管理员操作审计（仅业务日志）
- 批量操作、导入导出
