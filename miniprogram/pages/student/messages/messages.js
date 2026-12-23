/**
 * pages/student/messages/messages.js —— 消息中心
 *
 * 接口：
 *   GET    /student/messages               列表
 *   GET    /student/messages/unread-count  未读数（tabBar 角标）
 *   POST   /student/messages/{id}/read     单条已读
 *   POST   /student/messages/read-all      全部已读
 *   DELETE /student/messages/{id}          删除（V1.5 软删除）
 *
 * 交互约定：点一条消息 → 标记已读 → 立即更新本地状态（不整页重刷），
 * 这样列表不会"跳一下"，体验更稳。
 * 向左拖动一行 → 右侧露出「标为已读/未读」与「删除」；同一时刻只允许开一行。
 */
const { get, post, request } = require('../../../utils/request')
const { getToken } = require('../../../utils/auth')
const F = require('../../../utils/format')

Page({
  data: {
    statusBarHeight: 20,
    list: [],
    unread: 0,
    loading: true,
    error: '',
    /** 正在跟手拖动的行下标（-1 = 没有），用于拖动期间关掉 CSS 过渡 */
    dragIdx: -1,
    dragging: false
  },
  /** 行最多能左移多少 px（= 操作区宽度 300rpx，按屏宽换算，负数） */
  maxOffset: 150,
  /** 当前展开的行下标（-1 = 没有） */
  openIdx: -1,

  onLoad() {
    if (!getToken()) {
      wx.reLaunch({ url: '/pages/login/login' })
      return
    }
    const info = wx.getWindowInfo ? wx.getWindowInfo() : wx.getSystemInfoSync()
    const w = info.windowWidth || 375
    this.maxOffset = -Math.round((300 / 750) * w)
    this.setData({ statusBarHeight: info.statusBarHeight || 20 })
  },

  onShow() {
    if (typeof this.getTabBar === 'function' && this.getTabBar()) {
      this.getTabBar().setData({ selected: 2 })
    }
    this.load()
  },

  onPullDownRefresh() {
    this.load().then(() => wx.stopPullDownRefresh())
  },

  async load() {
    try {
      const list = await get('/student/messages')
      const messages = (list || []).map(m => ({
        id: m.id,
        type: m.type,
        title: m.title,
        content: m.content,
        businessId: m.businessId,
        businessType: m.businessType,
        isRead: m.isRead,
        timeText: this.relativeTime(m.createdAt),
        /** 行左移的像素（0 = 收起，负值 = 已展开操作区） */
        offsetX: 0
      }))
      const unread = messages.filter(m => !m.isRead).length

      this.openIdx = -1
      this.setData({ list: messages, unread, loading: false, error: '' })
      this.syncBadge(unread)
    } catch (err) {
      this.setData({ loading: false, error: err.message || '加载失败' })
    }
  },

  /**
   * 相对时间：今天显示 "14:20"，昨天 "昨天"，更早显示 "10.18"。
   * 比绝对时间更符合消息列表的阅读习惯。
   */
  relativeTime(str) {
    const t = F.parseTime(str)
    const now = new Date()
    const isToday = t.toDateString() === now.toDateString()
    if (isToday) return F.hm(t)

    const yesterday = new Date(now.getTime() - 86400000)
    if (t.toDateString() === yesterday.toDateString()) return '昨天'

    return F.md(t)
  },

  /** 把未读数同步到 tabBar 角标 */
  syncBadge(unread) {
    if (typeof this.getTabBar === 'function' && this.getTabBar()) {
      this.getTabBar().setData({ unread: unread || 0 })
    }
  },

  /**
   * 点一条消息：标记已读 + 跳转到关联申请详情。
   *
   * 注意别写成"已读才跳、未读只标已读"——那样用户点第一条新消息毫无反应，
   * 必须点第二次才进得去，是明显的体感 bug。
   */
  async openMessage(id) {
    const idx = this.data.list.findIndex(m => m.id === id)
    if (idx < 0) return

    const msg = this.data.list[idx]

    if (!msg.isRead) {
      try {
        await post('/student/messages/' + id + '/read')
        // 局部更新，避免整页重刷导致列表闪动
        const key = 'list[' + idx + '].isRead'
        const unread = Math.max(0, this.data.unread - 1)
        this.setData({ [key]: true, unread })
        this.syncBadge(unread)
      } catch (err) {
        // 标记已读失败不阻断跳转：用户点消息首先是要看内容
        console.warn('mark read failed', err)
      }
    }

    if (msg.businessType === 'APPLICATION' && msg.businessId) {
      wx.navigateTo({
        url: '/pages/student/detail/detail?id=' + msg.businessId,
        // 详情页可能因权限/删除打不开，兜底提示而不是白屏
        fail: () => wx.showToast({ title: '该申请已不存在', icon: 'none' })
      })
    }
  },

  // ==================== 向左拖动：标为已读/未读、删除 ====================

  /** 改某一行的一个字段（path 写法避免整列表重渲染） */
  setRow(idx, field, value) {
    if (idx < 0) return
    this.setData({ ['list[' + idx + '].' + field]: value })
  },

  /** 设置某一行的左移量 */
  setOffset(idx, px) {
    this.setRow(idx, 'offsetX', px)
  },

  /** 量一行当前的高度（删除收起动画的起点） */
  measureRow(id) {
    return new Promise((resolve) => {
      if (!wx.createSelectorQuery) return resolve(0)
      wx.createSelectorQuery()
        .select('#sw-' + id)
        .boundingClientRect((rect) => resolve(rect ? rect.height : 0))
        .exec()
    })
  },

  /** 从列表里真正移除一行（收起动画结束后调用） */
  removeRow(id) {
    const list = this.data.list.filter(m => m.id !== id)
    this.setData({ list })
  },

  closeOpen() {
    if (this.openIdx < 0) return
    const i = this.openIdx
    this.openIdx = -1
    this.setOffset(i, 0)
  },

  onTouchStart(e) {
    const idx = e.currentTarget.dataset.idx
    const t = e.touches && e.touches[0]
    if (t == null || idx == null) return
    // 摸别的行时先把已展开的那行收起来
    if (this.openIdx >= 0 && this.openIdx !== idx) this.closeOpen()
    this.touch = {
      idx,
      startX: t.clientX,
      startY: t.clientY,
      startTime: Date.now(),
      startOffset: this.data.list[idx].offsetX || 0,
      dir: '',
      moved: false
    }
  },

  onTouchMove(e) {
    const tc = this.touch
    if (!tc) return
    const t = e.touches && e.touches[0]
    if (t == null) return
    const dx = t.clientX - tc.startX
    const dy = t.clientY - tc.startY

    // 先定方向：横向才接管，纵向留给页面滚动。
    // 阈值别太小（原来 6px）：手指点按时轻微抖动就会被判成横向拖动，
    // 松手后 300ms 吞掉 tap，用户体感就是"点消息没反应、进不去详情"。
    if (!tc.dir) {
      const adx = Math.abs(dx)
      const ady = Math.abs(dy)
      if (adx < 12 && ady < 12) return
      if (adx > ady * 1.2) {
        tc.dir = 'x'
        this.openIdx = -1
        this.setData({ dragging: true, dragIdx: tc.idx })
      } else {
        tc.dir = 'y'
        return
      }
    }
    if (tc.dir !== 'x') return

    tc.moved = true
    let off = tc.startOffset + dx
    if (off > 0) off = 0
    if (off < this.maxOffset) off = this.maxOffset
    this.setOffset(tc.idx, off)
  },

  onTouchEnd() {
    const tc = this.touch
    if (!tc) return
    this.touch = null

    // 松手先记下"实际被拖了多远"（要在回弹重置 offset 之前取）
    const draggedPx = Math.abs((this.data.list[tc.idx].offsetX || 0) - tc.startOffset)

    if (tc.dir === 'x') {
      const off = this.data.list[tc.idx].offsetX || 0
      const open = off < this.maxOffset * 0.4
      this.openIdx = open ? tc.idx : -1
      this.setOffset(tc.idx, open ? this.maxOffset : 0)
    }
    this.setData({ dragging: false, dragIdx: -1 })

    // 点击判定自己做，不依赖小程序的 tap 事件：
    // 行上同时绑了 touchstart / touchmove / touchend 后，真机上的 tap 并不可靠
    // （整个触摸序列被吞掉、tap 根本不派发），表现为"点消息毫无反应"。
    // 这里只要「没定过方向（位移 < 12px）+ 实际拖动 ≤ 8px + 500ms 内松手」就当点击。
    const isTap = !tc.dir && draggedPx <= 8 && (Date.now() - tc.startTime) < 500
    if (!isTap) return

    // 有行展开时，点一下只负责收起，不触发跳转
    if (this.openIdx >= 0) {
      this.closeOpen()
      return
    }
    const row = this.data.list[tc.idx]
    if (row && row.id != null) this.openMessage(row.id)
  },

  onTouchCancel() {
    const tc = this.touch
    this.touch = null
    if (tc && tc.dir === 'x' && this.data.list[tc.idx]) {
      const off = this.data.list[tc.idx].offsetX || 0
      const open = off < this.maxOffset * 0.4
      this.openIdx = open ? tc.idx : -1
      this.setOffset(tc.idx, open ? this.maxOffset : 0)
    }
    this.setData({ dragging: false, dragIdx: -1 })
  },

  /**
   * 切换已读/未读（左滑操作区第一个按钮）。
   * 已读 → 标为未读（未读数 +1）；未读 → 标为已读（未读数 -1）。
   */
  async onToggleRead(e) {
    const id = e.currentTarget.dataset.id
    const idx = this.data.list.findIndex(m => m.id === id)
    if (idx < 0) return

    const toRead = !this.data.list[idx].isRead
    try {
      await post('/student/messages/' + id + (toRead ? '/read' : '/unread'))
      const unread = toRead
        ? Math.max(0, this.data.unread - 1)
        : this.data.unread + 1
      this.openIdx = -1
      this.touch = null
      this.setData({
        ['list[' + idx + '].isRead']: toRead,
        ['list[' + idx + '].offsetX']: 0,
        unread
      })
      this.syncBadge(unread)
    } catch (err) {
      this.openIdx = -1
      this.setOffset(idx, 0)
      wx.showToast({ title: (err && err.message) || '操作失败', icon: 'none' })
    }
  },

  /**
   * 删除一条消息：先删服务端，成功后做「量高度 → 收到 0 + 渐隐」的收起动画，
   * 动画结束再从列表移除（下方消息会平滑上移，不会突然跳一行）。
   */
  async onDelete(e) {
    const id = e.currentTarget.dataset.id
    const idx = this.data.list.findIndex(m => m.id === id)
    if (idx < 0) return

    const msg = this.data.list[idx]
    try {
      await request('/student/messages/' + id, 'DELETE')
      const unread = msg.isRead ? this.data.unread : Math.max(0, this.data.unread - 1)
      this.openIdx = -1
      this.touch = null
      this.setData({ unread })
      this.syncBadge(unread)
      wx.showToast({ title: '已删除', icon: 'none' })

      const h = await this.measureRow(id)
      if (h > 0) {
        // 先把当前高度写成 px（无过渡，视觉不动），下一帧再收到 0，触发过渡
        this.setRow(idx, 'height', h)
        const collapse = () => {
          this.setRow(idx, 'height', 0)
          this.setRow(idx, 'collapsing', true)
          setTimeout(() => this.removeRow(id), 260)
        }
        if (wx.nextTick) wx.nextTick(collapse)
        else setTimeout(collapse, 16)
      } else {
        this.removeRow(id)
      }
    } catch (err) {
      // 删除失败：把行收回去，避免"按钮还开着但消息还在"
      this.openIdx = -1
      this.setOffset(idx, 0)
      wx.showToast({ title: (err && err.message) || '删除失败', icon: 'none' })
    }
  },

  /** 全部已读 */
  async onReadAll() {
    if (this.data.unread === 0) return
    try {
      await post('/student/messages/read-all')
      const list = this.data.list.map(m => Object.assign({}, m, { isRead: true }))
      this.setData({ list, unread: 0 })
      this.syncBadge(0)
    } catch (err) {
      wx.showToast({ title: err.message || '操作失败', icon: 'none' })
    }
  }
})
