/**
 * utils/config.js —— 环境配置
 *
 * ⚠️ 真机调试必须用「电脑的局域网 IP」，不能用 localhost：
 *    手机上的 localhost 指的是「手机自己」，不是你的电脑。
 *
 * 这里的 DEFAULT_BASE_URL 只是**默认值**。运行时可被覆盖：
 *    登录页 → 长按底部「演示账号」→ 输入新的 IP:端口（存 storage，立即生效）
 *    这样换 WiFi / 连手机热点后不用改代码、不用重新编译。
 *
 * 真机调试四件套（缺一不可）：
 *    ① 手机与电脑**在同一个可互访的网段**（最稳的是手机开热点，电脑连上去）
 *    ② 开发者工具「详情 → 本地设置 → 不校验合法域名」勾上
 *    ③ 用「真机调试」模式（普通预览二维码不豁免 http 域名校验）
 *    ④ Windows 防火墙放行 8080（本机已有 java 的 Public 放行规则）
 *
 * 另一个常见坑：电脑装了 VPN（如 Radmin VPN），它的接口跃点数可能比 WiFi 更小，
 * 开发者工具会挑中 VPN 的网段做局域网调试通道，报
 *   「连接局域网 ws://26.x.x.x:8001/ 失败，已切换回广域网模式」
 * 这种情况下把 VPN 网卡临时禁用（或调高其接口跃点数）即可。
 *
 * 当前默认值说明：由 scripts/sync-ip.ps1 自动写入（start-backend.cmd 会调它）。
 * ⚠️ 这个值会随网络变化（换 WiFi、连手机热点、换教室网络都会变）。
 * 不用手动改：首页加载失败会自动探测并切换，登录页长按底部也能改。
 */

/** 默认接口前缀 */
const DEFAULT_BASE_URL = 'http://192.168.0.12:8080/api/v1'

/** 默认文件前缀（后端返回 /files/xxx 相对路径时拼这个） */
const DEFAULT_FILE_BASE = 'http://192.168.0.12:8080'

/**
 * 演示账号（仅登录页的「演示账号」一键填充用）。
 * 这是 sql/V1.1__seed_demo.sql 内置的演示数据，不是真实用户凭据；
 * 正式部署应删掉填充入口与这两项配置。
 */
const DEMO_ACCOUNT = { username: '2023001001', password: '123456' }

module.exports = { DEFAULT_BASE_URL, DEFAULT_FILE_BASE, DEMO_ACCOUNT }
