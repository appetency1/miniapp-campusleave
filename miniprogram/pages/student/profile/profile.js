/**
 * pages/student/profile/profile.js —— 我的
 *
 * 数据来源：GET /student/home 一次拿到 student（姓名/学号/班级/辅导员/紧急联系人）+ stats。
 * 为什么复用首页接口而不新建 /student/profile：
 *   两者返回的数据高度重合（都是"学生基本信息 + 统计"），
 *   新建一个接口意味着两处 SQL、两处维护，收益很小。
 *
 * 退出登录：先调 /auth/logout（后端把 token_version +1，旧 token 立即作废，V1.7），
 * 再清本地 token → reLaunch 登录页；退出接口失败也不阻塞本地退出。
 */
const { get, put, post } = require('../../../utils/request')
const { getToken, getUser, clearAuth } = require('../../../utils/auth')

/** 印章首字：取姓名第一个字，空则用「我」 */
function initialOf(name) {
  const s = String(name || '').trim()
  return s ? s.charAt(0) : '我'
}

Page({
  data: {
    statusBarHeight: 20,
    realName: '',
    /** 学生证卡印章上的首字 */
    initial: '我',
    studentNo: '',
    className: '',
    counselorName: '',
    emergencyContact: '',
    emergencyPhone: '',
    /** 当前账号是否绑定了微信（决定「微信登录」行显示解绑还是未绑定） */
    wxBound: false,
    stats: {
      totalApplications: 0,
      completed: 0,
      currentOverdue: 0,
      averageDays: 0
    }
  },

  onLoad() {
    if (!getToken()) {
      wx.reLaunch({ url: '/pages/login/login' })
      return
    }
    const info = wx.getWindowInfo ? wx.getWindowInfo() : wx.getSystemInfoSync()
    const cached = getUser() || {}
    this.setData({
      statusBarHeight: info.statusBarHeight || 20,
      realName: cached.realName || '',
      initial: initialOf(cached.realName),
      studentNo: cached.username || ''
    })
  },

  onShow() {
    if (typeof this.getTabBar === 'function' && this.getTabBar()) {
      const self = this
      // 未读数也要同步，否则从消息页切过来角标会丢
      get('/student/messages/unread-count')
        .then(res => {
          if (self.getTabBar()) self.getTabBar().setData({ selected: 3, unread: res.unread || 0 })
        })
        .catch(() => {
          if (self.getTabBar()) self.getTabBar().setData({ selected: 3 })
        })
      this.getTabBar().setData({ selected: 3 })
    }
    this.load()
  },

  async load() {
    try {
      const d = await get('/student/home')
      const student = d.student || {}
      const stats = d.stats || {}
      const name = student.realName || this.data.realName
      this.setData({
        realName: name,
        initial: initialOf(name),
        studentNo: student.studentNo || this.data.studentNo,
        className: student.className || '',
        counselorName: student.counselorName || '',
        emergencyContact: student.emergencyContact || '',
        emergencyPhone: student.emergencyPhone || '',
        stats: {
          totalApplications: stats.totalApplications || 0,
          completed: stats.completed || 0,
          currentOverdue: stats.currentOverdue || 0,
          averageDays: stats.averageDays || 0
        }
      })
    } catch (err) {
      // 静默失败：缓存的姓名/学号仍可显示，不至于整页空白
    }

    // 微信绑定状态单独问一次（/student/home 没有这个字段）。
    // 拿不到就不显示解绑入口，不影响本页其它内容。
    try {
      const me = await get('/auth/me')
      this.setData({ wxBound: !!me.wxBound })
    } catch (e) {
      // ignore
    }
  },

  /**
   * 编辑紧急联系人 / 电话。
   *
   * <p>为什么由学生自己维护：紧急联系人属于学生档案，教师无权改档案（数据边界是
   * "负责班级的请假数据"）；管理员只在开户时录初始值，家长换号必须学生自己能改。
   */
  onEditContact() {
    this.promptEdit('紧急联系人', this.data.emergencyContact, (v) => {
      this.saveProfile(v, this.data.emergencyPhone)
    })
  },

  onEditContactPhone() {
    this.promptEdit('紧急联系电话', this.data.emergencyPhone, (v) => {
      this.saveProfile(this.data.emergencyContact, v)
    })
  },

  promptEdit(label, current, done) {
    // showModal 的 editable 需要基础库 2.17.1+；不支持时给明确提示，
    // 否则会弹一个没有输入框的窗，点确定反而把原值清空。
    if (!wx.canIUse('showModal.object.editable')) {
      wx.showToast({ title: '当前微信版本不支持编辑，请升级', icon: 'none' })
      return
    }
    wx.showModal({
      title: label,
      editable: true,
      placeholderText: current ? '当前：' + current : '请输入' + label,
      confirmText: '保存',
      success: (res) => {
        if (!res.confirm) return
        done((res.content || '').trim())
      }
    })
  },

  async saveProfile(contact, phone) {
    try {
      await put('/student/profile', { emergencyContact: contact, emergencyPhone: phone })
      this.setData({ emergencyContact: contact || '', emergencyPhone: phone || '' })
      wx.showToast({ title: '已保存', icon: 'none' })
    } catch (e) {
      wx.showToast({ title: e.message || '保存失败', icon: 'none' })
    }
  },

  /** 去修改密码（独立页面：三个输入框，弹窗链式太难受） */
  onChangePassword() {
    wx.navigateTo({ url: '/pages/student/password/password' })
  },

  /**
   * 解绑微信（03_API §3.6）。
   *
   * 必须再输一次密码：只凭 token 就能解绑的话，手机被同事拿到就能把微信踢下线。
   * 解绑后本地登录态立即清掉 —— 学生解绑的目的就是"换微信"，不退出会让人以为
   * 旧微信还能用。
   */
  onUnbindWx() {
    if (!this.data.wxBound) return
    if (!wx.canIUse('showModal.object.editable')) {
      wx.showToast({ title: '当前微信版本不支持，请升级', icon: 'none' })
      return
    }
    wx.showModal({
      title: '解绑微信',
      content: '',
      editable: true,
      placeholderText: '请输入登录密码',
      confirmText: '解绑',
      confirmColor: '#B23A28',
      success: async (res) => {
        if (!res.confirm) return
        const pwd = (res.content || '').trim()
        if (!pwd) {
          wx.showToast({ title: '请输入密码', icon: 'none' })
          return
        }
        try {
          await post('/auth/wx-unbind', { password: pwd })
          clearAuth()
          wx.showModal({
            title: '已解绑',
            content: '请用新的微信重新进入小程序并绑定学号。',
            showCancel: false,
            success: () => wx.reLaunch({ url: '/pages/login/login' })
          })
        } catch (e) {
          wx.showToast({ title: e.message || '解绑失败', icon: 'none' })
        }
      }
    })
  },

  /** 退出登录：二次确认，避免误触 */
  onLogout() {
    wx.showModal({
      title: '退出登录',
      content: '退出后需要重新输入学号和密码',
      confirmText: '退出',
      confirmColor: '#B23A28',
      success: (res) => {
        if (!res.confirm) return
        // 通知后端把 token_version +1，旧 token 立即作废（V1.7）；请求失败也照常清本地退出
        post('/auth/logout').catch(() => {}).then(() => {
          clearAuth()
          wx.reLaunch({ url: '/pages/login/login' })
        })
      }
    })
  }
})
