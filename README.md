# CampusLeave · 校园请假管理系统

微信小程序 + Spring Boot + MySQL 的毕业设计项目。单人开发，AI 协作。

---

## 现在到哪一步了

| 阶段 | 状态 |
|---|---|
| 业务规则 / 数据库 / 接口契约 | **已冻结**（01 / 02 / 03） |
| 学生端 UI 定稿 | **已完成**（`formal-v2/`，7 屏 + 首页五态，可点击） |
| 学生端小程序 | **M2 + M3 完成**（`miniprogram/`，申请 → 审批 → 销假闭环） |
| 后端 | **M1–M6 完成**（学生 19 + 教师 22 + 管理 31 + 认证/公共/文件 10，共 82 个端点） |
| 教师端（Web 后台） | **M4 完成**（`backend/web/`） |
| 管理端（Web 后台） | **M5 完成**（菜单 12 项：概览 / 请假申请 / 请假记录 / 异常核验 / 学生 / 教师 / 班级 / 微信申诉 / 账号 / 请假类型 / 请假规则 / 系统设置，`backend/web/js/pages/admin.js`） |

详细的里程碑与实测记录见 `04_开发方案_V1.0.md` §4。

---

## 怎么跑起来

### 1. 后端（必须先起）

**首次启动要做两件事**：① 复制配置模板并填数据库密码；② 设置 JWT 密钥环境变量。
**漏掉密钥会直接启动失败**（`JwtUtil` 对空/占位/过短三种情况一律抛异常中止），报错信息里会写清楚原因。

```bat
copy backend\src\main\resources\application-dev.yml.example backend\src\main\resources\application-dev.yml
:: 用记事本打开，把 password 改成你的 MySQL 密码

set CAMPUS_JWT_SECRET=至少32字节的随机字符串_请自己换成别的_xxxxxxxx
```

> 密钥不要写进任何入库文件，也不要复用示例值。换机器/重启新终端后要重新 `set`
> （或者用「系统属性 → 环境变量」永久设置）。长度不足 32 字节、或仍是仓库里的旧占位串，都会启动失败。

**然后双击项目根目录的 `start-backend.cmd`。** 控制台出现 `Started CampusLeaveApplication`
就是好了，然后打开 <http://localhost:8080/admin/>。

那个黑窗口就是服务本体——**关掉窗口 = 停止服务**，别以为它可以最小化后随手关。

其他启动方式：

| 方式 | 命令 | 适用 |
|---|---|---|
| 双击脚本（推荐） | `start-backend.cmd` | 日常开发，一个窗口对应一个服务 |
| IDEA | 运行 `CampusLeaveApplication` | 要断点调试 |
| 打包运行 | `cd backend && mvn -DskipTests package && java -jar target/campus-leave-backend-1.0.0.jar` | 演示 / 部署，不依赖 Maven |

> **8080 同时只能有一个进程。** 启动报 `Port 8080 was already in use`，
> 说明已经有一个在跑（可能就是你上次开的那个窗口），先去关掉它，不要开第二个。
> 用 `netstat -ano | findstr :8080` 能看到占用的 PID。

### 2. 管理后台（Web）

后端起来后直接访问 <http://localhost:8080/admin/>，不用单独起前端服务。
演示账号：教师 `T2023001` / `123456`，管理员 `admin` / `123456`。

> 改了 `backend/web/` 下的前端文件后要重新跑一次 `mvn compile`
> （或 `cp -r backend/web/. backend/target/classes/static/admin/`——注意结尾的 `/.`，
> 少了它会复制成 `static/admin/web/...`，页面直接 404），
> 否则浏览器拿到的还是上一次的副本。

### 3. 小程序

微信开发者工具打开项目根目录；把 `miniprogram/utils/config.js` 里的 IP
改成电脑当前局域网地址，用「真机调试」模式。
也可以不改代码：登录页长按底部「演示账号」那一行，直接输入 `IP:端口`，立即生效。

### 4. 数据库

MySQL 8.0.16+，按这个顺序执行（反了会报外键错）：

```text
sql/V1.0__schema.sql              建表（12 张）
sql/V1.0__seed.sql                系统配置（8 项，含 MOCK_LOCATION 默认 false、校内上限 24h、定位精度 100m、长假 7 天）
sql/V1.1__seed_demo.sql           演示账号（1 管理员 / 2 教师 / 3 学生）+ 班级 + 绑定
sql/V1.3__wx_binding.sql          微信绑定 / 解绑申诉表
sql/V1.4__leave_type.sql          请假类型字典表
sql/V1.5__idempotency.sql         幂等请求记录表（reseed 依赖，必须在 V1.2 之前）
sql/V1.5__notification_deleted.sql 消息软删除列（一次性 ALTER，只跑一次）
sql/V1.6__checkin_evidence.sql    人工核验佐证列 evidence_url（一次性 ALTER）
sql/V1.7__token_version.sql       user.token_version 令牌版本列（一次性 ALTER）
sql/V1.8__hardening.sql           上传归属表 / 按日编号序列 / 幂等请求指纹 + 历史回填
sql/V1.9__logic_closure.sql       补假 / 快照 / 管理员纠错列 + 日志动作约束扩充
sql/V1.2__reseed_demo.sql         把演示学生的申请重置为固定状态（**必须最后跑**）
```

前 11 个建表/配置脚本是空库初始化；`V1.2__reseed_demo.sql` 是演示重置，
脚本开头会检查 `idempotency_record` 是否存在，缺表直接中止，不会先删数据。

想造"看起来有数据量"的背景数据，再跑 `python scripts/seed_bulk.py`
（25 个学生 / 4 个班 / 120 条申请，只碰学号 `2024` 段；**答辩演示前建议不跑**，会拉偏统计）。

`backend/src/main/resources/application-dev.yml` 里的连接信息改成你本机的
（该文件含密码，已在 `.gitignore` 里，不进库）。

---

## 目录

> 两个 Web 端（教师端 + 管理端）的前端源码都在 **`backend/web/`**，
> 它们是同一套壳，登录后按角色渲染不同菜单。说明见 `backend/web/README.md`。

```
CampusLeave/
├─ README.md                      本文件
│
├─ 01_业务规则_V1.2.md             业务规则冻结稿（2266 行，唯一权威）
├─ 02_数据库设计_V1.1.md           表结构、索引、约束
├─ 03_API接口_V1.0.md             前后端接口契约
├─ 04_开发方案_V1.0.md             ★ 开发方案 + 里程碑进度（唯一实时视图）
│
├─ backend/                       ★ Spring Boot 后端
│  ├─ web/                        ★★ Web 端前端源码（教师端 + 管理端，原生三剑客）
│  │  ├─ README.md                结构、路由、调试方式
│  │  ├─ index.html               唯一入口
│  │  ├─ css/                     tokens / layout / components
│  │  └─ js/                      api / router / ui / app + pages/*
│  ├─ src/main/java/com/campusleave/
│  │  ├─ auth/                    登录 + JWT
│  │  ├─ student/                 学生端（19 个端点：查询 + 写操作 + 有效状态计算）
│  │  ├─ teacher/                 教师端（22 个端点，含 /profile、/badges、/notifications、撤销批准）
│  │  ├─ admin/                   管理端（31 个端点，含 /overview、/applications、代批纠错、请假类型、微信申诉）
│  │  ├─ domain/                  实体 / Mapper / 枚举
│  │  ├─ security/                UserContext / JWT 过滤器
│  │  ├─ storage/                 本地上传
│  │  └─ common/                  统一响应、异常、分页
│  ├─ src/main/resources/         application*.yml（含密码的不进库）、mapper/
│  ├─ uploads/                    上传文件落盘目录（不进库）
│  └─ pom.xml                     注意：web/ 通过 resources 映射到 classpath:static/admin
│
├─ miniprogram/                   微信小程序（DevTools 的 miniprogramRoot）
│  ├─ app.js / app.json / app.wxss  入口 + 全局纸感 token
│  ├─ custom-tab-bar/             自定义 tabBar（内联 SVG 图标）
│  ├─ components/ruler/           刻度尺组件（请假区间可视化）
│  ├─ pages/                      登录 / 首页 / 记录 / 消息 / 我的 / 申请 / 详情 / 销假
│  └─ utils/                      request / auth / format / config / server
│
├─ sql/
│  ├─ V1.0__schema.sql            建表脚本（12 张）
│  ├─ V1.0__seed.sql              系统配置种子
│  ├─ V1.1__seed_demo.sql         演示账号 + 申请（密码 123456）
│  ├─ V1.3__wx_binding.sql        微信绑定 / 申诉
│  ├─ V1.4__leave_type.sql        请假类型字典
│  ├─ V1.5__idempotency.sql       幂等请求记录（reseed 前置）
│  ├─ V1.5__notification_deleted.sql 消息软删除
│  ├─ V1.6__checkin_evidence.sql  核验佐证列
│  ├─ V1.7__token_version.sql     令牌版本列
│  ├─ V1.8__hardening.sql         上传归属/编号序列/幂等指纹
│  ├─ V1.9__logic_closure.sql     补假/快照/纠错列
│  └─ V1.2__reseed_demo.sql       答辩前重置演示数据（最后跑）
│
├─ scripts/                       开发期工具（非运行时依赖）
│  ├─ gen-tabbar-icons.js         生成 tabBar 内联 SVG 图标
│  ├─ upgrade-font-scale.js       字号批量校准
│  ├─ test-teacher-*.js / .py     教师端接口实测
│  ├─ test_admin_api.py           管理端接口实测
│  └─ prep_checkin_case.py        造「核验」测试数据
│
├─ formal-v2/                     UI 定稿（历史参照，已被小程序实现取代）
├─ reviews/                       三轮评审报告
├─ docs/                          devtools-cli.md 等环境笔记
├─ outputs/                       自动化截图产物（不进库）
└─ archive/                       历史文档（不再维护）
```

---

## 技术栈

| 层 | 选型 | 出处 |
|---|---|---|
| 客户端 | **微信小程序原生**（WXML / WXSS / JS），不引 uni-app、Taro | 项目总纲 |
| 组件框架 | `glass-easel` + `style: v2`，基础库 3.17.4 | `project.private.config.json` |
| 后端 | **Java + Spring Boot 3.x** | 03_API 技术前提 |
| 鉴权 | **JWT**，`POST /api/v1/auth/login` 换 token | 03_API |
| 接口风格 | REST，统一前缀 `/api/v1`，前后端分离，小程序与学生/教师/管理员共用一套 API | 03_API |
| 数据库 | **MySQL 8.0.16+**（用到 CHECK 与生成列，低于此版本约束不生效） | 02 数据库设计 |
| 时区 / 字符集 | JVM 与 MySQL 统一 `Asia/Shanghai`；`utf8mb4` | 03_API、02 |
| ORM | **MyBatis-Plus 3.5.7**（`mybatis-plus-spring-boot3-starter`），Mapper 接口 + 少量 XML；**不做全局逻辑删除**（学生不能删历史，`deleted` 字段一期去掉） | 2026-10-20 决定 |
| 运行环境 | **JDK 17**（Spring Boot 3 最低要求，LTS） | 2026-10-20 决定 |
| 构建 | **Maven** | 2026-10-20 决定 |
| 文件存储 | 本地 `uploads/` 目录 + 静态资源映射；DB 只存相对 URL（`leave_material.file_url`）；单文件 ≤ 10MB（需 `spring.servlet.multipart.max-file-size` 生效），限 jpg/jpeg/png/pdf；读取走签名 URL；**不引 OSS** | 03_API §4 |
| 明确不引入 | Redis、消息队列、工作流引擎、微服务 | 总纲 |

---

## 定稿的 7 屏

首页 · 请假记录 · 消息 · 我的 · 申请请假 · 请假详情 · 返校销假

首页有五态：请假中 / 逾期 / 待审批 / 未请假（有记录）/ 未请假（零记录）。切态靠 `formal-v2/index.html` 右侧的演示面板 A–E。

---

## 设计约定（改代码前先看）

- 纸 `#FBFAF7` / 墨 `#15202E` / 蓝 `#2563C9` / 线 `#E7E3D9`，圆角 6，页边距 20px（40rpx）
  - 注：以上是 `formal-v2/` 定稿稿的基线色；落地代码实际用的是暖白 `--paper #FAF9F6` + 橄榄绿 `--accent-500 #536B59`（见 `miniprogram/app.wxss`），论文按实际色板写
- 中文 Noto Sans SC，数字与编号 Noto Serif SC + 等宽数字
- 主按钮墨色实心；蓝色只给状态、刻度尺、tab 选中
- 卡片只在记录页出现，其余靠 1px 细线分区
- 触控 ≥44px，`:focus-visible` 可见，`prefers-reduced-motion` 降级
- 不用：发光投影、大圆角、宽字距、卡片列表 + 右箭头

---

## 下一步

| # | 事项 | 状态 |
|---|---|---|
| 1 | ~~修 2 条 P0 安全问题~~ | ✅ 2026-11-11 完成：JWT 密钥改环境变量、`/files/**` 改签名 URL |
| 2 | ~~补 `07_测试用例_V1.0.md`~~ | ✅ 2026-11-19 完成：129 条用例 + 12 条缺陷记录 |
| 3 | ~~`09_答辩演示脚本_V1.0.md`~~ | ✅ 2026-11-19 完成：10 分钟分镜 + 12 个预判问答 |
| 4 | 论文素材（08） | 🟡 4/5 章草稿已完成（`08_论文_第4-5章草稿.md`）；待写第 1 章综述、第 6 章测试与 18 张插图，大纲见 `outputs/thesis/` |

M0–M6 的功能开发已全部完成（详见 `04_开发方案_V1.0.md` §4）。

---

## 说明

- 单文件、零依赖、双击可开，是这个项目对前端产出的硬要求。
- `formal-v2/` 是 UI 的唯一依据；等 7 个页面落成 wxml/wxss 后，它和 `archive/` 可以一起删。
- 历史设计稿已清理，需要时：`git checkout e0fa8a4~1 -- <path>`。
