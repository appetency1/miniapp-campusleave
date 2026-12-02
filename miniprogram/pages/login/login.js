/**
 * pages/login/login.js —— 登录页（微信授权登录 + 首次绑定 + 换微信申诉）
 *
 * 主流程（03_API §3.4–§3.7）：
 *   进入页面 → wx.login 拿 code → POST /auth/wx-login
 *     ├ state=BOUND   → 存 token，reLaunch 首页（已绑定，无需密码）
 *     └ state=UNBOUND → 切到绑定表单，带 bindTicket 去 POST /auth/wx-bind
 *
 * 为什么未绑定不用错误码返回：小程序请求层对 HTTP 401 一律"清登录态 + 跳登录页"，
 * 而这里本来就在登录页 —— 用 4xx 会让绑定表单直接被刷掉。
 *
 * 换微信：微信与学号是 1:1，换微信后不能自助覆盖（否则谁拿到密码谁就能踢人），
 * 只能提交申诉 → 管理员在后台审核通过后改绑。申诉入口就在本页。
 *
 * 账号密码登录：仅调试兜底（后端 mock 开启、或后端未配微信时出现），
 * 教师/管理员仍走 Web 后台 + /auth/login。
 */
const { post } = require('../../utils/request')
const { saveAuth, getToken } = require('../../utils/auth')
const { DEMO_ACCOUNT } = require('../../utils/config')
const { getBaseUrl, setBaseUrl, probe } = require('../../utils/server')

Page({
  data: {
    /** wx | bind | appeal | password */
    phase: 'wx',
    loading: false,
    error: '',
    /** 后端是否处于微信 mock 模式（true 才显示"账号密码登录"调试入口） */
    devMock: false,
    /** 绑定/申诉票据，来自 wx-login 的 UNBOUND 响应，5 分钟有效 */
    bindTicket: '',

    studentNo: '',
    password: '',
    reason: '',

    /** 当前聚焦的字段名，用于把底线变墨色 */
    focus: '',

    demoText: DEMO_ACCOUNT.username + ' / ' + DEMO_ACCOUNT.password,
    /** 当前接口地址（去掉 /api/v1，只显示 host，方便一眼核对） */
    apiHost: ''
  },

  onLoad() {
    // 已登录（比如从别的入口回来）直接进首页
    if (getToken()) {
      wx.reLaunch({ url: '/pages/student/home/home' })
      return
    }
    this.refreshApiHost()
    // 进来就先试一次微信登录：已绑定的学生完全无感，未绑定的才看到表单
    this.doWxLogin()
  },

  onShow() {
    this.refreshApiHost()
  },

  /** 刷新底部显示的接口地址 */
  refreshApiHost() {
    this.setData({ apiHost: getBaseUrl().replace(/^https?:\/\//, '').replace(/\/api\/v1$/, '') })
  },

  // ==================== 微信登录 ====================

  /** 手动点"微信一键登录" / 错误后重试 */
  onWxLogin() {
    if (this.data.loading) return
    this.doWxLogin()
  },

  /**
   * wx.login → /auth/wx-login → 分流。
   *
   * 注意：code 只能用一次且 5 分钟过期，所以每次重试都要重新 wx.login，
   * 不能把上一次的 code 存起来复用（会拿到 40163 code been used）。
   */
  async doWxLogin() {
    this.setData({ loading: true, error: '' })
    try {
      const code = await this.getWxCode()
      const data = await post('/auth/wx-login', { code })

      if (data && data.state === 'BOUND' && data.token) {
        this.enterHome(data)
        return
      }

      // 未绑定：进入绑定表单。devMock 决定是否显示"账号密码登录"入口
      this.setData({
        loading: false,
        phase: 'bind',
        bindTicket: data.bindTicket || '',
        devMock: !!data.devMock,
        error: ''
      })
    } catch (err) {
      // 50301 = 后端没配 WECHAT_APPID/SECRET；此时也允许走密码登录兜底
      const noWxConfig = err && err.code === 50301
      this.setData({
        loading: false,
        error: err.message || '微信登录失败，请重试',
        devMock: noWxConfig || this.data.devMock
      })
    }
  },

  /** wx.login 的 Promise 封装：拿不到 code 一律当失败（拿不到就没法换 openid） */
  getWxCode() {
    return new Promise((resolve, reject) => {
      wx.login({
        success: (res) => {
          if (res && res.code) resolve(res.code)
          else reject({ code: -1, message: '微信登录失败，请退出小程序后重试' })
        },
        fail: () => reject({ code: -1, message: '微信登录失败，请检查网络后重试' })
      })
    })
  },

  /** 登录成功：落 token → 进首页（微信登录与密码登录共用） */
  enterHome(data) {
    if (data.user && data.user.role !== 'STUDENT') {
      this.setData({
        loading: false,
        error: '该账号为教师或管理员，请使用电脑端访问'
      })
      return
    }
    saveAuth(data.token, data.user)
    getApp().globalData.user = data.user
    wx.reLaunch({ url: '/pages/student/home/home' })
  },

  // ==================== 首次绑定 ====================

  async onBind() {
    if (this.data.loading) return

    const studentNo = (this.data.studentNo || '').trim()
    const password = this.data.password || ''
    if (!studentNo) return this.setData({ error: '请输入学号' })
    if (!password) return this.setData({ error: '请输入密码' })

    this.setData({ loading: true, error: '' })
    try {
      const data = await post('/auth/wx-bind', {
        bindTicket: this.data.bindTicket,
        studentNo,
        password
      })
      this.enterHome(data)
    } catch (err) {
      // 40905 票据过期 → 必须重新走一次微信登录（票据是一次性的）
      if (err && err.code === 40905) {
        this.setData({ loading: false, error: '绑定超时了，正在重新获取…' })
        this.doWxLogin()
        return
      }
      this.setData({ loading: false, error: err.message || '绑定失败，请重试' })
    }
  },

  // ==================== 换微信申诉 ====================

  async onAppeal() {
    if (this.data.loading) return

    const studentNo = (this.data.studentNo || '').trim()
    const password = this.data.password || ''
    if (!studentNo) return this.setData({ error: '请输入学号' })
    if (!password) return this.setData({ error: '请输入密码' })

    this.setData({ loading: true, error: '' })
    try {
      await post('/auth/wx-appeal', {
        bindTicket: this.data.bindTicket,
        studentNo,
        password,
        reason: (this.data.reason || '').trim()
      })
      this.setData({ loading: false })
      wx.showModal({
        title: '申诉已提交',
        content: '管理员审核通过后，本微信会自动绑到你的学号。\n请稍后重新进入小程序查看。',
        showCancel: false,
        success: () => this.setData({ phase: 'wx', error: '', password: '', reason: '' })
      })
    } catch (err) {
      if (err && err.code === 40905) {
        this.setData({ loading: false, error: '超时了，正在重新获取…' })
        this.doWxLogin()
        return
      }
      this.setData({ loading: false, error: err.message || '提交失败，请重试' })
    }
  },

  // ==================== 账号密码登录（调试兜底） ====================

  async onPasswordLogin() {
    if (this.data.loading) return

    const studentNo = (this.data.studentNo || '').trim()
    const password = this.data.password || ''
    if (!studentNo) return this.setData({ error: '请输入学号' })
    if (!password) return this.setData({ error: '请输入密码' })

    this.setData({ loading: true, error: '' })
    try {
      const data = await post('/auth/login', { username: studentNo, password })
      this.enterHome(data)
    } catch (err) {
      this.setData({ loading: false, error: err.message || '登录失败，请重试' })
    }
  },

  // ==================== 阶段切换 ====================

  toBind() {
    this.setData({ phase: 'bind', error: '' })
  },

  toAppeal() {
    this.setData({ phase: 'appeal', error: '' })
  },

  toPassword() {
    this.setData({ phase: 'password', error: '' })
  },

  toWx() {
    this.setData({ phase: 'wx', error: '' })
    this.doWxLogin()
  },

  // ==================== 输入 ====================

  onStudentNoInput(e) {
    this.setData({ studentNo: e.detail.value, error: '' })
  },

  onPasswordInput(e) {
    this.setData({ password: e.detail.value, error: '' })
  },

  onReasonInput(e) {
    this.setData({ reason: e.detail.value, error: '' })
  },

  onFocus(e) {
    this.setData({ focus: e.currentTarget.dataset.name })
  },

  onBlur() {
    this.setData({ focus: '' })
  },

  /** 一键填充演示账号（仅调试登录阶段可见） */
  fillDemo() {
    this.setData({ studentNo: DEMO_ACCOUNT.username, password: DEMO_ACCOUNT.password, error: '' })
  },

  // ==================== 后端地址切换（联调） ====================

  /**
   * 切换后端地址（长按/点击底部「接口」行触发）。
   *
   * 场景：真机调试时后端地址必须是电脑的局域网 IP，换 WiFi / 连手机热点后 IP 会变。
   * 提供「自动探测」——并发探一批常见网段，第一个通的直接用，不用手动敲 IP。
   */
  onServerTap() {
    const current = getBaseUrl()
    const items = [
      '自动探测（推荐，先连同一个 WiFi）',
      '127.0.0.1:8080（开发者工具本机）',
      '10.225.223.179:8080（上次的 WLAN）',
      '手动输入…'
    ]

    wx.showActionSheet({
      alertText: '当前：' + current,
      itemList: items,
      success: (res) => {
        if (res.tapIndex === 0) {
          this.autoProbe()
          return
        }
        if (res.tapIndex === items.length - 1) {
          this.askCustomHost()
          return
        }
        const picked = items[res.tapIndex].replace(/（.*$/, '')
        setBaseUrl(picked)
        this.refreshApiHost()
        wx.showToast({ title: '已切换到 ' + picked, icon: 'none' })
      }
    })
  },

  async autoProbe() {
    wx.showLoading({ title: '正在探测…', mask: true })
    const host = await probe()
    wx.hideLoading()

    if (host) {
      const saved = setBaseUrl(host)
      this.refreshApiHost()
      wx.showModal({
        title: '已找到后端',
        content: saved + '\n\n现在可以登录了。',
        showCancel: false
      })
    } else {
      wx.showModal({
        title: '没有找到后端',
        content: '说明手机和电脑不在同一个网络里，或电脑的 8080 被防火墙挡住。\n\n' +
          '最稳的做法：手机开「个人热点」→ 电脑连这个热点 → 再点一次自动探测。',
        showCancel: false
      })
    }
  },

  askCustomHost() {
    wx.showModal({
      title: '后端地址',
      editable: true,
      placeholderText: '如 192.168.43.12:8080',
      content: getBaseUrl().replace(/^https?:\/\//, '').replace(/\/api\/v1$/, ''),
      success: (res) => {
        if (!res.confirm) return
        const v = (res.content || '').trim()
        if (!v) return
        const saved = setBaseUrl(v)
        this.refreshApiHost()
        wx.showToast({ title: '已保存，重新登录生效', icon: 'none' })
      }
    })
  }
})
