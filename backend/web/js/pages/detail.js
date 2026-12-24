/* ============================================================
   detail.js —— 申请详情（待审批 / 异常核验 / 台账共用）
   ------------------------------------------------------------
   版式：一张「审批单」——
     抬头（首字印章 + 姓名/班级 + 状态 chip + 已等时长）
     → 联系条（学号 / 电话 / 紧急联系人）
     → 01 申请内容（大号区间 + 刻度尺区间条 + 理由引用 + 单号/提交）
     → 02 材料（凭证卡，图片可点开灯箱；PDF 新标签打开）
     → 03 审批时间轴（完成 / 进行中 / 未开始）
     → 04 销假记录（有记录才显示）→ 05 续假记录（有才显示）
     → 吸底操作条（驳回 / 批准；保留 .action-bar/.action-note/.action-btns 供 ui.actionState 驱动）
   样式在 css/detail.css（.dk-* 独立作用域）；旧的 .kv/.tl 等仍留给异常核验页。
   ============================================================ */
(function () {
  var ADMIN = window.ADMIN;
  var ui = ADMIN.ui;
  var el = ui.el;

  var CHECK_TYPE = { GPS: '定位申报', MANUAL_REVIEW: '人工申诉', ON_CAMPUS_CONFIRM: '校内确认' };

  function isImage(name) { return /\.(png|jpe?g|webp|gif)$/i.test(name || ''); }

  /** 请假时长：10 小时 / 1 天 2 小时 / 45 分钟 */
  function durText(start, end) {
    if (!start || !end) return '';
    var mins = Math.round((end.getTime() - start.getTime()) / 60000);
    if (mins <= 0) return '';
    if (mins < 60) return mins + ' 分钟';
    var h = Math.floor(mins / 60);
    var m = mins % 60;
    if (h < 24) return h + ' 小时' + (m ? ' ' + m + ' 分钟' : '');
    var d = Math.floor(h / 24);
    var rh = h % 24;
    return d + ' 天' + (rh ? ' ' + rh + ' 小时' : '');
  }

  function fmtMD(str) {
    var d = ui.parse(str);
    return ui.fmtTime(str, 'md') + (d ? ' ' + ui.hm(d) : '');
  }

  /* ---------------- 抬头：谁 / 什么状态 ---------------- */
  function dkHead(app) {
    var name = app.studentName || '—';
    var st = ui.statusOf(app);
    var state = el('div', { class: 'dk-state' }, [
      el('span', { class: 'dk-chip dk-chip--' + st.tone }, [el('i', { 'aria-hidden': 'true' }), st.label])
    ]);
    if (app.status === 'PENDING') {
      state.appendChild(el('span', { class: 'dk-wait', text: ui.waitLabel(app.submittedAt) }));
    }
    return el('header', { class: 'dk-head' }, [
      el('div', { class: 'dk-who' }, [
        el('div', { class: 'dk-seal', 'aria-hidden': 'true', text: String(name).trim().charAt(0) || '生' }),
        el('div', {}, [
          el('div', { class: 'dk-name', text: name }),
          el('div', { class: 'dk-cls', text: app.className || '—' })
        ])
      ]),
      state
    ]);
  }

  /* ---------------- 联系条 ---------------- */
  function dkAddr(app) {
    var parts = [
      ['学号', app.studentNo || '—', true],
      ['电话', app.phone || '—', true],
      ['紧急联系人', app.emergencyContact || '—', false]
    ];
    var nodes = [];
    parts.forEach(function (p, i) {
      if (i) nodes.push(el('span', { class: 'dk-dot', 'aria-hidden': 'true' }));
      nodes.push(el('span', { class: 'dk-addr__l', text: p[0] }));
      nodes.push(el('span', { class: 'dk-addr__v' + (p[2] ? ' num' : ''), text: p[1] }));
    });
    return el('div', { class: 'dk-addr' }, nodes);
  }

  /* ---------------- 01 申请内容 ---------------- */
  function bodyApply(app) {
    var s = ui.parse(app.start);
    var e = ui.parse(app.end);
    var dur = durText(s, e);
    var body = [];

    body.push(el('div', { class: 'dk-scene' }, [
      el('span', { class: 'dk-scene__t', text: (app.scene || '—') + ' · ' + (app.type || '—') })
    ]));

    body.push(el('div', { class: 'dk-range' }, [
      el('div', { class: 'dk-point' }, [
        el('span', { class: 'dk-point__l', text: '开始' }),
        el('div', { class: 'dk-point__v' }, [
          el('span', { class: 'dk-date', text: ui.fmtTime(app.start, 'md') }),
          el('strong', { class: 'num', text: s ? ui.hm(s) : '—' })
        ])
      ]),
      el('div', { class: 'dk-arrow', 'aria-hidden': 'true' }, [
        el('i'), dur ? el('span', { text: dur }) : null, el('i')
      ]),
      el('div', { class: 'dk-point dk-point--end' }, [
        el('span', { class: 'dk-point__l', text: '结束' }),
        el('div', { class: 'dk-point__v' }, [
          el('span', { class: 'dk-date', text: ui.fmtTime(app.end, 'md') }),
          el('strong', { class: 'num', text: e ? ui.hm(e) : '—' })
        ])
      ])
    ]));

    // 刻度尺：把区间画成尺（和小程序同一个记忆点）
    body.push(el('div', { class: 'dk-ruler', 'aria-hidden': 'true' }, [
      el('div', { class: 'dk-ruler__bar' }),
      el('div', { class: 'dk-ruler__pin dk-ruler__pin--l' }),
      el('div', { class: 'dk-ruler__pin dk-ruler__pin--r' }),
      el('div', { class: 'dk-ruler__ticks' }),
      el('div', { class: 'dk-ruler__ticks--major' }),
      el('div', { class: 'dk-ruler__base' })
    ]));
    body.push(el('div', {
      class: 'dk-ruler__cap',
      text: app.scene === '离校'
        ? '离校需返校定位销假 · 若定位异常将转人工核验'
        : '校内请假 · 结束后由学生自主确认销假'
    }));

    var kv = el('dl', { class: 'dk-kv' }, [
      el('div', { class: 'dk-kv__row' }, [
        el('dt', { text: '理由' }),
        el('dd', { class: 'dk-quote', text: app.reason || '—' })
      ])
    ]);
    if (app.scene === '离校') {
      kv.appendChild(el('div', { class: 'dk-kv__row' }, [
        el('dt', { text: '去向' }),
        el('dd', { text: app.destination || '—' })
      ]));
    }
    body.push(kv);

    body.push(el('div', { class: 'dk-meta2' }, [
      el('span', {}, [el('span', { class: 'dk-meta2__k', text: '单号' }), el('b', { text: app.no || '—' })]),
      el('span', {}, [el('span', { class: 'dk-meta2__k', text: '提交' }), el('b', { text: fmtMD(app.submittedAt) })])
    ]));
    return body;
  }

  /* ---------------- 02 材料 ---------------- */
  function bodyMaterials(app) {
    var mats = app.materials || [];
    if (!mats.length) {
      return { body: [el('div', { class: 'dk-empty', text: '未上传材料' })], aux: '0 份' };
    }
    var images = [];
    var nodes = [];

    mats.forEach(function (m) {
      if (isImage(m.name)) {
        // 后端返回的 url 是 /uploads/xxx，与页面同源可直接加载；没有才退回占位图
        var src = m.url || ui.docImage(m.name, m.type + ' · ' + m.size);
        var idx = images.length;
        images.push({ src: src, label: m.name });
        var card = el('button', {
          class: 'dk-mat',
          attrs: { type: 'button', 'aria-label': '查看 ' + m.name }
        }, [
          el('span', { class: 'dk-mat__thumb' }, [el('img', { attrs: { src: src, alt: m.name } })]),
          el('span', { class: 'dk-mat__info' }, [
            el('span', { class: 'dk-mat__name', text: m.name }),
            el('span', { class: 'dk-mat__sub', text: (m.type || '材料') + ' · 由学生上传 · 仅供审批参考' }),
            el('span', { class: 'dk-mat__act' }, ['查看大图 ', el('i', { text: '↗' })])
          ])
        ]);
        card.addEventListener('click', function () { ui.lightbox(images, idx); });
        nodes.push(card);
      } else {
        // 后台相比小程序的价值就在这里：图片直接看、PDF/文档新标签打开（04 §3.3）。
        // 链接带签名（exp+sig），过期后刷新页面会重新取详情接口拿到新链接。
        var open = m.url
          ? el('a', { class: 'dk-mat__act', attrs: { href: m.url, target: '_blank', rel: 'noopener' }, text: '新标签打开 ↗' })
          : el('span', { class: 'dk-mat__act dk-mat__act--off', text: '暂不可预览' });
        var sub = [m.type, m.size].filter(Boolean).join(' · ') || '文件';
        nodes.push(el('div', { class: 'dk-mat dk-mat--file' }, [
          el('span', { class: 'dk-mat__thumb dk-mat__thumb--file' }, [ui.icon('file')]),
          el('span', { class: 'dk-mat__info' }, [
            el('span', { class: 'dk-mat__name', text: m.name }),
            el('span', { class: 'dk-mat__sub', text: sub }),
            open
          ])
        ]));
      }
    });

    return { body: [el('div', { class: 'dk-mats' }, nodes)], aux: mats.length + ' 份' };
  }

  /* ---------------- 03 时间轴 ---------------- */
  function timelineNodes(app) {
    var nodes = [];
    nodes.push({ title: '提交申请', time: app.submittedAt, state: 'done' });

    if (app.status === 'PENDING') {
      nodes.push({ title: '教师审批', time: '', state: 'now', hint: '待处理' });
    } else if (app.status === 'REJECTED') {
      nodes.push({ title: '教师审批', tag: '已驳回', time: '', state: 'done' });
    } else if (app.status === 'WITHDRAWN') {
      nodes.push({ title: '教师审批', tag: '学生已撤回', time: '', state: 'todo' });
    } else if (app.status === 'CANCELLED') {
      nodes.push({ title: '教师审批', tag: '已通过 · 后取消', time: app.approvedAt, state: 'done' });
    } else {
      nodes.push({ title: '教师审批', tag: '已通过', time: app.approvedAt, state: 'done' });
    }

    var passed = (app.checkins || []).filter(function (c) { return c.result === 'PASSED'; });
    var pendingReview = (app.checkins || []).filter(function (c) { return c.review === 'PENDING_REVIEW'; });

    if (passed.length) {
      nodes.push({ title: '销假', tag: '定位通过', time: passed[passed.length - 1].time, state: 'done' });
    } else if (pendingReview.length) {
      nodes.push({ title: '销假', tag: '待核验', time: pendingReview[pendingReview.length - 1].time, state: 'now' });
    } else {
      nodes.push({ title: '销假', time: '', state: 'todo' });
    }

    if (app.status === 'COMPLETED') {
      nodes.push({ title: '完成', time: app.actualEnd || app.end, state: 'done' });
    } else if (app.status === 'CANCELLED') {
      nodes.push({ title: '完成', tag: '已取消', time: '', state: 'done' });
    } else if (app.status === 'REJECTED' || app.status === 'WITHDRAWN') {
      nodes.push({ title: '完成', time: '', state: 'todo' });
    } else if (app.effective === 'OVERDUE') {
      nodes.push({ title: '完成', tag: '逾期未销假', time: '', state: 'now' });
    } else {
      nodes.push({ title: '完成', time: '', state: 'todo' });
    }
    return nodes;
  }

  function bodyTimeline(app) {
    var tl = el('ol', { class: 'dk-tl' });
    timelineNodes(app).forEach(function (n) {
      var timeText = n.time
        ? ui.fmtTime(n.time, 'md') + ' ' + ui.hm(ui.parse(n.time))
        : (n.state === 'now' ? '进行中' : '未开始');
      tl.appendChild(el('li', {
        class: n.state === 'done' ? 'is-done' : n.state === 'now' ? 'is-now' : ''
      }, [
        el('i', { class: 'dk-tl__dot', 'aria-hidden': 'true' }),
        el('div', { class: 'dk-tl__body' }, [
          el('div', { class: 'dk-tl__t' }, [
            n.title,
            n.tag ? el('span', { class: 'dk-tl__tag', text: n.tag }) : null
          ]),
          n.hint ? el('div', { class: 'dk-tl__s', text: n.hint }) : null
        ]),
        el('span', { class: 'dk-tl__time num' + (n.state === 'todo' ? ' dk-tl__time--todo' : ''), text: timeText })
      ]));
    });
    return [tl];
  }

  /* ---------------- 04 销假记录 ---------------- */
  function bodyCheckins(app) {
    var tbl = ui.table({
      className: 'tbl--tight',
      cols: [
        {
          label: '时间',
          width: 160,
          render: function (c) {
            return el('span', { class: 'num', style: { color: 'var(--ink-2)' }, text: fmtMD(c.time) });
          }
        },
        {
          label: '类型',
          width: 110,
          render: function (c) { return CHECK_TYPE[c.type] || c.type; }
        },
        {
          label: '结果',
          render: function (c) {
            var tone = c.result === 'FAILED' ? 'var(--red-600)' : c.result === 'PASSED' ? 'var(--teal-600)' : 'var(--ink-2)';
            var label = c.result === 'FAILED'
              ? (c.review === 'PENDING_REVIEW' ? '失败 · 待核验' : '失败')
              : c.result === 'PASSED' ? '通过' : c.result;
            var dist = typeof c.distance === 'number' ? Math.round(c.distance) + ' m' : '—';
            return el('span', {}, [
              el('span', { style: { color: tone, fontWeight: '500' }, text: label }),
              el('span', { style: { fontFamily: 'var(--mono)', fontSize: 'calc(11px * var(--fs, 1))', color: 'var(--ink-3)', marginLeft: '10px' }, text: '距离 ' + dist })
            ]);
          }
        }
      ],
      rows: app.checkins || [],
      rowKey: 'id'
    });
    return [el('div', { class: 'dk-tbl' }, [tbl])];
  }

  /* ---------------- 05 续假记录 ---------------- */
  function bodyExtension(app) {
    var ext = (window.STORE && window.STORE.extensions || []).filter(function (e) { return e.applicationId === app.id; })[0];
    if (!ext) return null;

    var label = ext.status === 'PENDING' ? '待审批' : ext.status === 'APPROVED' ? '已通过' : '已驳回';
    var tone = ext.status === 'PENDING' ? 'amber' : ext.status === 'APPROVED' ? 'teal' : 'ink';
    var nodes = [
      el('div', { class: 'dk-ext' }, [
        el('div', { class: 'dk-ext__line' }, [
          el('span', { class: 'dk-ext__to' }, [
            '申请延长至 ',
            el('b', { class: 'num', text: fmtMD(ext.requestedEnd) })
          ]),
          el('span', { class: 'dk-chip dk-chip--' + tone }, [el('i', { 'aria-hidden': 'true' }), label])
        ]),
        ext.comment ? el('div', { class: 'dk-quote dk-ext__comment', text: ext.comment }) : null
      ])
    ];
    return nodes;
  }

  /* ---------------- 分段壳：编号 + 标题 + 细线 ---------------- */
  function dkSection(no, title, children, aux) {
    var head = el('div', { class: 'dk-sec-h' }, [
      el('span', { class: 'dk-no', text: no }),
      el('h2', { text: title }),
      el('i', { class: 'dk-rule', 'aria-hidden': 'true' }),
      aux ? el('span', { class: 'dk-sec-r', text: aux }) : null
    ]);
    return el('section', { class: 'dk-sec' }, [head].concat(children));
  }

  /* ---------------- 操作条 ---------------- */
  function actionBar(app, opts) {
    var wrap = el('div', { class: 'action-wrap dk-action-wrap' });
    var slot = el('div');
    wrap.appendChild(slot);

    if (opts.receipt) {
      wrap.appendChild(el('div', { class: 'receipt dk-receipt' }, [
        ui.icon('check'),
        el('span', { text: opts.receipt })
      ]));
      return wrap;
    }

    var note = el('div', { class: 'action-note dk-actions__note', text: opts.note || '批准后学生首页立即变化，并收到通知' });
    var bar = el('div', { class: 'action-bar dk-actions' }, [
      note,
      el('div', { class: 'action-btns dk-actions__btns' }, [
        el('button', {
          class: 'btn btn--secondary',
          attrs: { type: 'button' },
          text: '驳回',
          onClick: openReject
        }),
        el('button', {
          class: 'btn btn--primary',
          attrs: { type: 'button' },
          text: '批准',
          onClick: function () { opts.onApprove && opts.onApprove(app); }
        })
      ])
    ]);

    var panel = null;
    function openReject() {
      if (panel) return;
      var p = ui.rejectPanel({
        onCancel: closeReject,
        onSubmit: function (reason) { closeReject(); opts.onReject && opts.onReject(app, reason); }
      });
      panel = p.node;
      slot.appendChild(panel);
      p.focus();
      document.addEventListener('keydown', onKey);
    }
    function closeReject() {
      if (!panel) return;
      panel.remove();
      panel = null;
      document.removeEventListener('keydown', onKey);
    }
    function onKey(e) { if (e.key === 'Escape') closeReject(); }

    wrap.appendChild(bar);
    return wrap;
  }

  /* ---------------- 组装 ---------------- */
  function render(app, opts) {
    opts = opts || {};
    var root = el('div', { class: 'detail fade-in' + (opts.pad ? ' detail--pad' : '') });
    var dk = el('div', { class: 'dk' });

    dk.appendChild(dkHead(app));
    dk.appendChild(dkAddr(app));

    var seq = 0;
    function nextNo() {
      seq += 1;
      return (seq < 10 ? '0' : '') + seq;
    }

    dk.appendChild(dkSection(nextNo(), '申请内容', bodyApply(app)));

    var mats = bodyMaterials(app);
    dk.appendChild(dkSection(nextNo(), '材料', mats.body, mats.aux));

    dk.appendChild(dkSection(nextNo(), '审批时间轴', bodyTimeline(app)));

    if ((app.checkins || []).length) {
      dk.appendChild(dkSection(nextNo(), '销假记录', bodyCheckins(app)));
    }
    var ext = bodyExtension(app);
    if (ext) {
      dk.appendChild(dkSection(nextNo(), '续假记录', ext));
    }

    var showBar = opts.receipt ? true
      : opts.type === 'pending' ? app.status === 'PENDING'
        : opts.type === 'records' ? false : true;
    if (showBar) dk.appendChild(actionBar(app, opts));

    root.appendChild(dk);
    return root;
  }

  ADMIN.detail = { render: render };

  /* ---------------- 台账详情 / 占位页 ---------------- */
  ADMIN.pages.records = function (page, ctx) {
    var id = ctx.params && ctx.params.id;

    if (id) {
      var app = ADMIN.store.appById(id);
      page.className = 'page page--scroll';
      if (!app) {
        page.appendChild(ui.pageHead({ title: '申请详情' }));
        page.appendChild(ui.empty({ title: '这条申请不在当前数据里。', note: '可能已被撤回或超出班级范围。' }));
        return;
      }
      ADMIN.shell.crumbs([
        { label: '申请记录', href: '#/records' },
        { label: app.studentName + ' · ' + app.type }
      ]);
      page.appendChild(ui.pageHead({ title: app.studentName + ' · ' + app.type, meta: app.no }));
      page.appendChild(render(app, { type: 'records' }));
      return;
    }

    // 其余路由：留空实现，保持可点通
    page.className = 'page page--scroll';
    var map = {
      '/records': {
        title: '申请记录',
        meta: '筛选、排序与批量导出于下一阶段实现',
        empty: { title: '这一步先不铺表格。', note: '申请记录与学生档案在下一阶段的 pass 里实现，详情页已可单独打开。' }
      },
      '/students': {
        title: '学生',
        meta: '计算机2301 / 2302 · 8 人',
        empty: { title: '学生档案还没接上。', note: '这一屏留给下一阶段：请假次数、当前状态与最近记录。' }
      },
      '/profile': {
        title: '个人信息',
        meta: '张明远 · 计算机学院',
        empty: { title: '个人信息与通知设置未在本阶段展开。', note: '如需调整班级范围，请使用顶栏右侧的班级范围切换。' }
      }
    };
    var conf = map[ctx.path] || map['/records'];
    page.appendChild(ui.pageHead({ title: conf.title, meta: conf.meta }));
    page.appendChild(ui.empty(conf.empty));
  };
})();
