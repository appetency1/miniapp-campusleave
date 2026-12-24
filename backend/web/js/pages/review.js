/* ============================================================
   review.js —— 异常核验（主从）
   判定标尺是本屏核心：0–2000m 线性轴，不画地图
   ============================================================ */
(function () {
  var ADMIN = window.ADMIN;
  var ui = ADMIN.ui;
  var el = ui.el;

  var RADIUS_M = 100;   // 与后端 OFF_CAMPUS_CHECK_RADIUS_M 默认值一致
  var AXIS_MAX = 2000;  // 标尺量程上限，超出贴右端并标 ≫

  var CHECK_TYPE = { GPS: '定位申报', MANUAL_REVIEW: '人工申诉', ON_CAMPUS_CONFIRM: '校内确认' };

  /* ---------------- 判定标尺 ---------------- */
  function buildRuler(app) {
    var ruler = el('div', { class: 'ruler' });
    ruler.appendChild(el('div', { class: 'ruler-axis' }));

    // 0–半径：安全区底色
    ruler.appendChild(el('div', {
      class: 'ruler-safe',
      style: { width: (RADIUS_M / AXIS_MAX * 100) + '%' }
    }));

    // 刻度 0 / 500 / 1000 / 1500 / 2000
    [0, 500, 1000, 1500, 2000].forEach(function (m) {
      var pct = m / AXIS_MAX * 100;
      ruler.appendChild(el('div', { class: 'ruler-tick', style: { left: pct + '%' } }));
      ruler.appendChild(el('div', {
        class: 'ruler-lab' + (m === 0 ? ' ruler-lab--l' : m === AXIS_MAX ? ' ruler-lab--r' : ''),
        style: m === 0 ? { left: 0 } : m === AXIS_MAX ? { right: 0 } : { left: pct + '%' },
        text: String(m)
      }));
    });

    // 半径线 + 说明
    var radiusPct = RADIUS_M / AXIS_MAX * 100;
    ruler.appendChild(el('div', { class: 'ruler-radius', style: { left: radiusPct + '%' } }));
    ruler.appendChild(el('div', {
      class: 'ruler-radius-lab' + (radiusPct < 14 ? ' ruler-radius-lab--l' : ''),
      style: { left: radiusPct + '%' },
      text: '校区半径 ' + RADIUS_M + 'm'
    }));

    // 记录点：同距离合并
    var groups = [];
    (app.checkins || []).forEach(function (c) {
      var d = Math.round(c.distance || 0);
      var hit = null;
      for (var i = 0; i < groups.length; i++) {
        if (groups[i].d === d) { hit = groups[i]; break; }
      }
      if (hit) hit.items.push(c);
      else groups.push({ d: d, items: [c] });
    });

    groups.forEach(function (g) {
      var over = g.d > AXIS_MAX;
      var pct = Math.min(g.d, AXIS_MAX) / AXIS_MAX * 100;
      var fail = g.items.some(function (c) { return c.result === 'FAILED'; });

      ruler.appendChild(el('div', {
        class: 'ruler-pt ' + (fail ? 'is-fail' : 'is-pass'),
        style: { left: pct + '%' }
      }));

      var align = pct < 8 ? ' ruler-pt-lab--l' : pct > 92 ? ' ruler-pt-lab--r' : '';
      ruler.appendChild(el('div', {
        class: 'ruler-pt-lab' + align,
        style: { left: pct + '%' },
        text: g.d + ' m' + (over ? ' ≫' : '')
      }));

      if (g.items.length > 1) {
        ruler.appendChild(el('div', {
          class: 'ruler-more',
          style: { left: pct + '%', bottom: '50px', transform: 'none', marginLeft: '8px' },
          text: g.items.length + ' 次'
        }));
      }
    });

    return ruler;
  }

  function verdictText(app) {
    var pending = (app.checkins || []).filter(function (c) { return c.review === 'PENDING_REVIEW'; });
    if (!pending.length) return null;
    var maxD = 0;
    pending.forEach(function (c) { maxD = Math.max(maxD, Math.round(c.distance || 0)); });
    var over = Math.max(0, maxD - RADIUS_M);
    var node = el('div', { class: 'ruler-verdict' });
    node.appendChild(el('span', { text: '判为失败 · 超出半径 ' }));
    node.appendChild(el('span', { class: 'mono', text: over + 'm' }));
    return node;
  }

  function buildVerdict(app) {
    var v = verdictText(app);
    if (v) return v;
    return el('div', { class: 'ruler-verdict ruler-verdict--pass', text: '记录均在校区半径内，无需干预。' });
  }

  /** 审批单式分区：编号 + 标题 + 细线（与 detail.js 的 .dk-sec 同款，样式在 detail.css） */
  function dkSec(no, title, children, aux) {
    var head = el('div', { class: 'dk-sec-h' }, [
      el('span', { class: 'dk-no', text: no }),
      el('h2', { text: title }),
      el('i', { class: 'dk-rule', 'aria-hidden': 'true' }),
      aux ? el('span', { class: 'dk-sec-r', text: aux }) : null
    ]);
    return el('section', { class: 'dk-sec' }, [head].concat(children));
  }

  /* ---------------- 页面 ---------------- */
  ADMIN.pages.review = function (page, ctx) {
    var paramId = ctx.params && ctx.params.id;

    page.className = 'page';
    // 同 pending.js：不要清空面包屑，由 autoCrumbs 按菜单兜底

    var queue = ADMIN.store.reviewQueue();
    ADMIN.shell.renderNav();

    var local = {
      list: queue.slice(),
      shown: queue[0] || null,
      sel: queue[0] ? String(queue[0].app.id) : null,
      receipt: null
    };

    if (paramId) {
      for (var i = 0; i < local.list.length; i++) {
        if (String(local.list[i].app.id) === String(paramId)) {
          local.shown = local.list[i];
          local.sel = String(paramId);
          break;
        }
      }
    }

    page.appendChild(ui.pageHead({
      title: '异常核验',
      right: [el('div', { class: 'head-note', text: '按上报时间升序' })]
    }));

    var listEl = el('div', { class: 'md-list' });
    var detailEl = el('div', { class: 'md-detail' });
    page.appendChild(el('div', { class: 'md' }, [listEl, detailEl]));

    /* ---------- 左列表 ---------- */
    function renderList() {
      listEl.innerHTML = '';
      if (!local.list.length) {
        listEl.appendChild(ui.empty({
          art: 'assets/asset-stationery.png',
          title: '没有待核验的记录；',
          note: '自动通过的记录在申请详情里。'
        }));
        return;
      }
      local.list.forEach(function (item) {
        var app = item.app;
        var dist = Math.round(item.checkin.distance || 0);
        var key = String(app.id);
        var btn = el('button', {
          class: 'li li--tall' + (local.sel === key ? ' is-on' : ''),
          attrs: { type: 'button' },
          onClick: function () {
            local.sel = key;
            local.shown = item;
            local.receipt = null;
            renderList();
            renderDetail();
          }
        }, [
          el('div', { class: 'li-row' }, [
            el('span', { class: 'li-name', text: app.studentName }),
            el('span', { class: 'li-kind', text: app.scene + ' · ' + app.type }),
            el('span', { class: 'li-dist', text: dist + ' m' })
          ]),
          el('div', { class: 'li-time', text: ui.waitLabel(item.checkin.time) })
        ]);
        listEl.appendChild(btn);
      });
    }

    /* ---------- 右详情 ---------- */
    function renderDetail() {
      detailEl.innerHTML = '';
      if (!local.shown) {
        detailEl.appendChild(ui.empty({
          art: 'assets/asset-stationery.png',
          title: '左侧没有待核验的记录。',
          note: '定位失败会先进入这里，自动通过的记录在申请详情里。'
        }));
        return;
      }
      detailEl.appendChild(detailView(local.shown));
    }

    function detailView(item) {
      var app = item.app;
      var root = el('div', { class: 'detail fade-in detail--pad' });
      var dk = el('div', { class: 'dk' });

      /* 抬头：学生 + 待核验 + 已等时长 */
      var name = app.studentName || '—';
      dk.appendChild(el('header', { class: 'dk-head' }, [
        el('div', { class: 'dk-who' }, [
          el('div', { class: 'dk-seal', 'aria-hidden': 'true', text: String(name).trim().charAt(0) || '?' }),
          el('div', {}, [
            el('div', { class: 'dk-name', text: name }),
            el('div', { class: 'dk-cls', text: (app.className || '—') + (app.studentNo ? ' · ' + app.studentNo : '') })
          ])
        ]),
        el('div', { class: 'dk-state' }, [
          el('span', { class: 'dk-chip dk-chip--red' }, [el('i', { 'aria-hidden': 'true' }), '待核验']),
          el('span', { class: 'dk-wait dk-wait--red', text: ui.waitLabel(item.checkin.time) })
        ])
      ]));

      /* 联系条：电话 / 紧急联系人 / 单号 */
      var addrParts = [
        ['电话', app.phone || '—', true],
        ['紧急联系人', app.emergencyContact || '—', false],
        ['单号', app.no || '—', true]
      ];
      var addrNodes = [];
      addrParts.forEach(function (p, i) {
        if (i) addrNodes.push(el('span', { class: 'dk-dot', 'aria-hidden': 'true' }));
        addrNodes.push(el('span', { class: 'dk-addr__l', text: p[0] }));
        addrNodes.push(el('span', { class: 'dk-addr__v' + (p[2] ? ' num' : ''), text: p[1] }));
      });
      dk.appendChild(el('div', { class: 'dk-addr' }, addrNodes));

      var seq = 0;
      function nextNo() {
        seq += 1;
        return (seq < 10 ? '0' : '') + seq;
      }

      /* 01 判定标尺 */
      dk.appendChild(dkSec(nextNo(), '判定标尺', [buildRuler(app), buildVerdict(app)],
        '0–' + AXIS_MAX + 'm 线性 · 半径 ' + RADIUS_M + 'm'));

      /* 02 学生核验说明 */
      var reasonText = item.checkin.note || '学生未填写说明。';
      var src = ui.fmtTime(item.checkin.time, 'md') + ' ' + ui.hm(ui.parse(item.checkin.time))
        + ' · ' + (CHECK_TYPE[item.checkin.type] || item.checkin.type);
      dk.appendChild(dkSec(nextNo(), '学生核验说明', [
        el('div', { class: 'dk-quote', text: reasonText }),
        el('div', { class: 'dk-quote__src', text: src })
      ]));

      /* 返校佐证（学生申请人工核验时可选上传） */
      if (item.checkin.evidenceUrl) {
        dk.appendChild(dkSec(nextNo(), '返校佐证', [
          el('a', {
            class: 'dk-mat dk-mat--file',
            attrs: { href: item.checkin.evidenceUrl, target: '_blank', rel: 'noopener' }
          }, [
            el('span', { class: 'dk-mat__thumb dk-mat__thumb--file' }, [ui.icon('file')]),
            el('span', { class: 'dk-mat__info' }, [
              el('span', { class: 'dk-mat__name', text: '学生上传的佐证照片' }),
              el('span', { class: 'dk-mat__sub', text: '链接 10 分钟内有效，过期请刷新本页重新获取' }),
              el('span', { class: 'dk-mat__act' }, ['新标签打开 ↗'])
            ])
          ])
        ]));
      }

      /* 历史定位记录 */
      var rows = app.checkins || [];
      var tbl = ui.table({
        className: 'tbl--tight',
        cols: [
          {
            label: '时间', width: 150,
            render: function (c) {
              return el('span', { class: 'num', style: { color: 'var(--ink-2)' }, text: ui.fmtTime(c.time, 'md') + ' ' + ui.hm(ui.parse(c.time)) });
            }
          },
          { label: '类型', width: 100, render: function (c) { return CHECK_TYPE[c.type] || c.type; } },
          {
            label: '结果',
            render: function (c) {
              var fail = c.result === 'FAILED';
              var label = fail
                ? (c.review === 'PENDING_REVIEW' ? '失败 · 待核验' : '失败')
                : c.result === 'PASSED' ? '通过' : c.result;
              var cls = fail
                ? (c.review === 'PENDING_REVIEW' ? 'rc-st rc-st--red' : 'rc-st rc-st--red rc-st--hollow')
                : c.result === 'PASSED' ? 'rc-st rc-st--green' : 'rc-st rc-st--ink rc-st--hollow';
              return el('span', { class: cls }, [el('i', { 'aria-hidden': 'true' }), label]);
            }
          },
          {
            label: '距离', width: 96, align: 'right',
            render: function (c) {
              return el('span', { class: 'num', style: { color: 'var(--ink-2)' }, text: Math.round(c.distance || 0) + ' m' });
            }
          }
        ],
        rows: rows,
        rowKey: 'id'
      });
      dk.appendChild(dkSec(nextNo(), '历史定位记录', [el('div', { class: 'dk-tbl' }, [tbl])]));

      /* 申请摘要（两列 kv） */
      var kv = el('dl', { class: 'dk-kv dk-kv--2' });
      [
        ['学生', app.studentName, false],
        ['学号', app.studentNo, true],
        ['班级', app.className, false],
        ['请假区间', ui.timeRange(app.start, app.end), true],
        ['场景', app.scene + ' · ' + app.type, false],
        ['单号', app.no, true]
      ].forEach(function (it) {
        kv.appendChild(el('div', { class: 'dk-kv__row' }, [
          el('dt', { text: it[0] }),
          el('dd', { class: it[2] ? 'num' : '', text: it[1] })
        ]));
      });
      dk.appendChild(dkSec(nextNo(), '申请摘要', [kv]));

      /* 操作区：保留 .action-wrap / .action-bar / .action-note / .action-btns 供 ui.actionState 驱动 */
      dk.appendChild(el('div', {
        class: 'dk-rule-note',
        text: '通过后：请假记为现在完成 · 逾期计入统计 · 待处理续假自动撤回'
      }));

      var wrap = el('div', { class: 'action-wrap dk-action-wrap' });
      var slot = el('div');
      wrap.appendChild(slot);

      if (local.receipt) {
        wrap.appendChild(el('div', { class: 'receipt dk-receipt' }, [ui.icon('check'), el('span', { text: local.receipt })]));
        dk.appendChild(wrap);
        root.appendChild(dk);
        return root;
      }

      var bar = el('div', { class: 'action-bar dk-actions' }, [
        el('div', { class: 'action-note dk-actions__note', text: '仍不确定时，可驳回并要求学生补交说明' }),
        el('div', { class: 'action-btns dk-actions__btns' }, [
          el('button', { class: 'btn btn--secondary', attrs: { type: 'button' }, text: '驳回', onClick: openReject }),
          el('button', { class: 'btn btn--primary', attrs: { type: 'button' }, text: '通过', onClick: function () { approve(item); } })
        ])
      ]);
      wrap.appendChild(bar);
      dk.appendChild(wrap);

      var panel = null;
      function openReject() {
        if (panel) return;
        var p = ui.rejectPanel({
          onCancel: closeReject,
          onSubmit: function (reason) { closeReject(); reject(item, reason); }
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

      root.appendChild(dk);
      return root;
    }

    /* ---------- 动作 ----------
       与 pending.js 同一套：先进入"提交中"，再等 Promise。
       以前是接口还没返回就写 `local.receipt = '已通过 · 刚刚 · 学生已收到销假通知'`
       并把记录从本地队列里删掉 —— 失败时屏幕上留着一份假回执，然后 alert + reload。
       现在成功存 flash 再 reload（新页面上 toast），失败在原位写红字。 */
    var busy = false;

    function errText(e) {
      return (e && e.message) ? e.message : '未知错误';
    }

    function submit(item, verdict, reason, verb) {
      if (busy) return;
      busy = true;
      var name = item.app.studentName || '';
      var ids = item.checkins.map(function (c) { return c.id; });
      ui.actionState(detailEl, 'busy', ids.length > 1 ? '正在提交 1/' + ids.length + '…' : '正在提交…');
      ADMIN.store.decideCheckins(ids, verdict, reason, function (i, total) {
        // 多条核验是串行 POST，进度必须写出来，否则长时间只有一个"正在提交…"
        if (total > 1) ui.actionState(detailEl, 'busy', '正在提交 ' + i + '/' + total + '…');
      }).then(function () {
        ADMIN.motion.flash((verdict === 'approved' ? '已通过 · ' : '已驳回 · ') + name);
        location.reload();
      }).catch(function (e) {
        busy = false;
        ui.actionState(detailEl, 'error', verb + '失败：' + errText(e));
      });
    }

    function approve(item) { submit(item, 'approved', null, '通过'); }
    function reject(item, reason) { submit(item, 'rejected', reason, '驳回'); }

    renderList();
    renderDetail();
    /* 一次性门控：左栏点选会整块重建，不门控就是"点一条闪一次" */
    if (ADMIN.motion) ADMIN.motion.enterList(listEl);
  };
})();
