/* ============================================================
   pages/records.js —— 申请记录 / 学生台账

   这两屏在上一版里是占位页（"下一阶段实现"）。M4 把它们补成真表格：
   数据直接来自 window.STORE（api.loadStore 一次性拉好的），
   筛选与排序都在内存里做 —— 学院量级（几百条）完全够用，
   等到几千条再换后端分页。

   放在 detail.js 之后加载，用于覆盖那里的占位实现。
   ============================================================ */
(function () {
  var ADMIN = window.ADMIN;
  var ui = ADMIN.ui;
  var el = ui.el;

  /* ---------------- 申请记录 ---------------- */

  var FILTERS = [
    { key: 'all', label: '全部', test: function () { return true; } },
    { key: 'pending', label: '待审批', test: function (a) { return a.status === 'PENDING'; } },
    { key: 'active', label: '在假', test: function (a) { return a.effective === 'IN_PROGRESS' || a.effective === 'WAITING_START'; } },
    { key: 'overdue', label: '逾期', test: function (a) { return a.effective === 'OVERDUE'; } },
    { key: 'closed', label: '已结束', test: function (a) { return ['COMPLETED', 'REJECTED', 'WITHDRAWN', 'CANCELLED'].indexOf(a.status) >= 0; } }
  ];

  /* 版式：统计条合一卡四格 → 下划线筛选 tab + 班级下拉 + 搜索 → 白卡宽行表格
     样式在 css/records.css（.rc-* 作用域）。 */

  /** "2026-12-23 19:29:xx" → "12-23 19:29" */
  function fmtSubmit(v) {
    if (!v) return '—';
    var s = String(v);
    return s.length >= 16 ? s.slice(5, 16) : s;
  }

  /** 区间拆成「日期 / 时段」两行：同日 12-24 / 08:00 — 18:00；跨日 12-23 → 12-24 / 08:00 — 08:00 */
  function rangeParts(a) {
    var s0 = a.start || '';
    var e0 = a.end || '';
    if (!s0 || !e0) return { d: '—', t: '' };
    var same = s0.slice(0, 10) === e0.slice(0, 10);
    return {
      d: same ? s0.slice(5, 10) : s0.slice(5, 10) + ' → ' + e0.slice(5, 10),
      t: s0.slice(11, 16) + ' — ' + e0.slice(11, 16)
    };
  }

  /** 状态 tone → .rc-st--* 类：teal/blue 都走绿色（进行中 / 待开始） */
  function stCls(st) {
    var map = { amber: 'amber', red: 'red', teal: 'green', blue: 'green', ink: 'ink' };
    return 'rc-st rc-st--' + (map[st.tone] || 'ink') + (st.solid ? '' : ' rc-st--hollow');
  }

  function recTable(rows) {
    var table = el('table', { class: 'rc-table' });
    var cg = el('colgroup');
    ['c-time', 'c-stu', 'c-cls', 'c-type', 'c-range', 'c-st'].forEach(function (c) {
      cg.appendChild(el('col', { class: c }));
    });
    table.appendChild(cg);

    table.appendChild(el('thead', {}, el('tr', {}, ['提交时间', '学生', '班级', '类型', '请假区间', '状态'].map(function (t) {
      return el('th', { text: t });
    }))));

    var tbody = el('tbody');
    rows.forEach(function (a) {
      var rp = rangeParts(a);
      var st = ui.statusOf(a);
      var tr = el('tr', { class: 'rc-row' }, [
        el('td', {}, [el('span', { class: 'rc-time', text: fmtSubmit(a.submittedAt) })]),
        el('td', {}, [
          el('div', { class: 'rc-stu' }, [
            el('span', { class: 'rc-seal', 'aria-hidden': 'true', text: String(a.studentName || '?').trim().charAt(0) || '?' }),
            el('span', { class: 'rc-stu__t' }, [
              el('span', { class: 'rc-stu__n', text: a.studentName || '—' }),
              el('span', { class: 'rc-stu__no', text: a.studentNo || '—' })
            ])
          ])
        ]),
        el('td', {}, [el('span', { class: 'rc-cls', text: a.className || '—' })]),
        el('td', {}, [
          el('span', { class: 'rc-kind' }, [
            el('span', { class: 'rc-tag' + (a.scene === '离校' ? ' rc-tag--off' : ''), text: a.scene || '—' }),
            el('span', { class: 'rc-type', text: a.type || '—' })
          ])
        ]),
        el('td', {}, [
          el('div', { class: 'rc-range__d', text: rp.d }),
          el('div', { class: 'rc-range__t', text: rp.t })
        ]),
        el('td', {}, [el('span', { class: stCls(st) }, [el('i', { 'aria-hidden': 'true' }), st.label])])
      ]);
      tr.addEventListener('click', function () { location.hash = '#/records/' + a.id; });
      tbody.appendChild(tr);
    });
    table.appendChild(tbody);
    return table;
  }

  ADMIN.pages.records = function (page, ctx) {
    var id = ctx.params && ctx.params.id;

    // 详情子路由：复用 detail.js 的渲染器
    if (id) {
      var app = ADMIN.store.appById(id);
      page.className = 'page page--scroll';
      if (!app) {
        page.appendChild(ui.pageHead({ title: '申请详情' }));
        page.appendChild(ui.empty({
          title: '这条申请不在当前数据里。',
          note: '可能已被撤回、已删除，或不在你负责的班级范围内。'
        }));
        return;
      }
      ADMIN.shell.crumbs([
        { label: '申请记录', href: '#/records' },
        { label: app.studentName + ' · ' + app.type }
      ]);
      page.appendChild(ui.pageHead({ title: app.studentName + ' · ' + app.type, meta: app.no }));
      page.appendChild(ADMIN.detail.render(app, { type: 'records' }));
      return;
    }

    page.className = 'page page--scroll';

    var state = { filter: 'all', kw: '', cls: '' };
    var all = STORE.apps || [];
    var searchTimer = 0;

    var totalAll = STORE.appsTotal || all.length;
    var truncated = !!STORE.appsTruncated;
    var head = ui.pageHead({
      title: '申请记录',
      meta: truncated
        ? '仅含你负责的班级 · 共 ' + totalAll + ' 条，当前显示最近 ' + all.length + ' 条（可用搜索或筛选缩小范围）'
        : '仅含你负责的班级'
    });
    page.appendChild(head);

    /* ---------- 统计条：一张卡四格 ---------- */
    var pendingCount = all.filter(function (a) { return a.status === 'PENDING'; }).length;
    var activeCount = all.filter(function (a) { return a.effective === 'IN_PROGRESS'; }).length;
    var overdueCount = all.filter(function (a) { return a.effective === 'OVERDUE'; }).length;

    page.appendChild(el('div', { class: 'rc-stats' }, [
      el('div', { class: 'rc-stat' }, [
        el('span', { class: 'rc-stat__l', text: '全部记录' }),
        el('strong', { class: 'rc-stat__v', text: String(all.length) })
      ]),
      el('div', { class: 'rc-stat' + (pendingCount ? ' rc-stat--amber' : '') }, [
        el('span', { class: 'rc-stat__l' }, [el('i', { 'aria-hidden': 'true' }), '待审批']),
        el('strong', { class: 'rc-stat__v', text: String(pendingCount) })
      ]),
      el('div', { class: 'rc-stat' }, [
        el('span', { class: 'rc-stat__l', text: '请假中' }),
        el('strong', { class: 'rc-stat__v', text: String(activeCount) })
      ]),
      el('div', { class: 'rc-stat' + (overdueCount ? ' rc-stat--red' : '') }, [
        el('span', { class: 'rc-stat__l' }, [el('i', { 'aria-hidden': 'true' }), '逾期']),
        el('strong', { class: 'rc-stat__v', text: String(overdueCount) })
      ])
    ]));

    /* ---------- 工具栏 ---------- */
    var bar = el('div', { class: 'rc-bar' });
    var tabs = el('div', { class: 'rc-tabs' });
    var tools = el('div', { class: 'rc-tools' });
    bar.appendChild(tabs);
    bar.appendChild(tools);

    /* 班级筛选：教师带多个班时（张老师 3 个班），记录全混在一张表里不好找。
       只列本人负责的班级（/teacher/profile 的 classList），单班教师不显示这个下拉。 */
    var clsNames = (STORE.teacher.classList || []).map(function (c) { return c.name; });
    if (clsNames.length > 1) {
      var clsSel = el('select', {
        attrs: { 'aria-label': '按班级筛选' },
        onChange: function (e) {
          state.cls = e.target.value;
          paint();
        }
      });
      clsSel.appendChild(el('option', { attrs: { value: '' }, text: '全部班级' }));
      clsNames.forEach(function (name) {
        clsSel.appendChild(el('option', { attrs: { value: name }, text: name }));
      });
      tools.appendChild(el('div', { class: 'rc-sel' }, [clsSel]));
    }

    var search = el('input', {
      type: 'search',
      placeholder: '搜索学生姓名 / 学号',
      autocomplete: 'off',
      /* 180ms 去抖：原来逐键整表重建（20 行 × 6 列 = 120 个 td），
         打字间隔 80–150ms 比任何一档入场动画都短 —— 重建永远打断动画，
         用户看到的是"表格一直半透明、字在发灰"。
         这里刻意保持零入场动效（筛选是"我问了一个问题，系统给答案"，
         答案晚 120ms 出现就是延迟读取）。去抖只解决"重建次数过多"。 */
      onInput: function (e) {
        state.kw = e.target.value.trim();
        clearTimeout(searchTimer);
        searchTimer = setTimeout(paint, 180);
      }
    });
    tools.appendChild(el('div', { class: 'rc-search' }, [
      el('span', {
        class: 'rc-search__ico',
        html: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round"><circle cx="11" cy="11" r="7"/><path d="M20 20l-3.6-3.6"/></svg>'
      }),
      search
    ]));
    page.appendChild(bar);

    var card = el('div', { class: 'rc-card' });
    page.appendChild(card);

    FILTERS.forEach(function (f) {
      var cnt = all.filter(f.test).length;
      var tab;
      tab = el('button', {
        class: 'rc-tab' + (f.key === state.filter ? ' is-on' : ''),
        attrs: { type: 'button' },
        dataset: { key: f.key },
        onClick: function () {
          state.filter = f.key;
          Array.prototype.forEach.call(tabs.children, function (n) {
            n.classList.toggle('is-on', n === tab);
          });
          paint();
        }
      }, [f.label, el('em', { text: String(cnt) })]);
      tabs.appendChild(tab);
    });

    function paint() {
      var f = FILTERS.filter(function (x) { return x.key === state.filter; })[0] || FILTERS[0];
      var kw = state.kw;
      var rows = all.filter(function (a) {
        if (!f.test(a)) return false;
        if (state.cls && a.className !== state.cls) return false;
        if (!kw) return true;
        return (a.studentName || '').indexOf(kw) >= 0 || (a.studentNo || '').indexOf(kw) >= 0;
      });

      card.innerHTML = '';
      if (!rows.length) {
        card.appendChild(el('div', { class: 'rc-empty' }, [
          el('div', { class: 'rc-empty__t', text: kw ? '没有符合条件的记录。' : '当前筛选下暂无数据。' }),
          el('div', { class: 'rc-empty__s', text: kw ? '换个关键词试试，或切回「全部」。' : '' })
        ]));
        return;
      }

      card.appendChild(recTable(rows));
      card.appendChild(el('div', { class: 'rc-foot' }, [
        el('span', {}, [
          '当前显示 ', el('b', { text: String(rows.length) }), ' 条 · 全部共 ',
          el('b', { text: String(totalAll) }), ' 条'
        ]),
        el('span', { text: '仅含你负责的班级 · 点击一行查看详情' })
      ]));
    }

    paint();
  };

  /* ---------------- 学生台账 ---------------- */

  /* 学生台账：与申请记录同一套 .rc-* 语言（统计条一卡四格 + 白卡宽行表格） */
  function stuStCls(v) {
    if (v === '请假中') return 'rc-st rc-st--green';
    if (v === '待审批') return 'rc-st rc-st--amber';
    if (v === '逾期') return 'rc-st rc-st--red';
    return 'rc-st rc-st--ink rc-st--hollow';
  }

  function stuTable(rows) {
    var table = el('table', { class: 'rc-table rc-table--stu' });
    var cg = el('colgroup');
    ['c-stu', 'c-cls', 'c-phone', 'c-num', 'c-num', 'c-num', 'c-st'].forEach(function (c) {
      cg.appendChild(el('col', { class: c }));
    });
    table.appendChild(cg);

    function th(t, right) { return el('th', { class: right ? 'ta-r' : '', text: t }); }
    table.appendChild(el('thead', {}, el('tr', {}, [
      th('学生'), th('班级'), th('手机'),
      th('申请', true), th('批准', true), th('完成', true), th('当前', true)
    ])));

    function num(n) {
      var v = n == null ? 0 : n;
      return el('span', { class: 'rc-num' + (v ? '' : ' rc-num--zero'), text: String(v) });
    }

    var tbody = el('tbody');
    rows.forEach(function (st) {
      var tr = el('tr', { class: 'rc-row' }, [
        el('td', {}, [
          el('div', { class: 'rc-stu' }, [
            el('span', { class: 'rc-seal', 'aria-hidden': 'true', text: String(st.name || '?').trim().charAt(0) || '?' }),
            el('span', { class: 'rc-stu__t' }, [
              el('span', { class: 'rc-stu__n', text: st.name || '—' }),
              el('span', { class: 'rc-stu__no', text: st.no || '—' })
            ])
          ])
        ]),
        el('td', {}, [el('span', { class: 'rc-cls', text: st.cls || '—' })]),
        el('td', {}, [el('span', { class: 'rc-time', text: st.phone || '—' })]),
        el('td', { class: 'ta-r' }, [num(st.total)]),
        el('td', { class: 'ta-r' }, [num(st.approved)]),
        el('td', { class: 'ta-r' }, [num(st.completed)]),
        el('td', { class: 'ta-r' }, [
          el('span', { class: stuStCls(st.current) }, [el('i', { 'aria-hidden': 'true' }), st.current || '—'])
        ])
      ]);
      tr.addEventListener('click', function () {
        // 没有独立的学生详情路由时，先跳到记录页并带上学生关键词，等价于"看他的全部申请"
        location.hash = '#/records';
        setTimeout(function () {
          var input = document.querySelector('.rc-search input');
          if (input) {
            input.value = st.no;
            input.dispatchEvent(new Event('input', { bubbles: true }));
          }
        }, 120);
      });
      tbody.appendChild(tr);
    });
    table.appendChild(tbody);
    return table;
  }

  ADMIN.pages.students = function (page) {
    page.className = 'page page--scroll';
    var all = STORE.students || [];

    page.appendChild(ui.pageHead({
      title: '学生',
      meta: '仅含你负责的班级'
    }));

    var clsSet = {};
    all.forEach(function (x) { if (x.cls) clsSet[x.cls] = 1; });
    var inLeave = all.filter(function (x) { return x.current === '请假中'; }).length;
    var pending = all.filter(function (x) { return x.current === '待审批'; }).length;

    /* ---------- 统计条：一张卡四格 ---------- */
    page.appendChild(el('div', { class: 'rc-stats' }, [
      el('div', { class: 'rc-stat' }, [
        el('span', { class: 'rc-stat__l', text: '学生总数' }),
        el('strong', { class: 'rc-stat__v', text: String(all.length) })
      ]),
      el('div', { class: 'rc-stat' }, [
        el('span', { class: 'rc-stat__l', text: '覆盖班级' }),
        el('strong', { class: 'rc-stat__v', text: String(Object.keys(clsSet).length) })
      ]),
      el('div', { class: 'rc-stat' + (inLeave ? ' rc-stat--green' : '') }, [
        el('span', { class: 'rc-stat__l' }, [el('i', { 'aria-hidden': 'true' }), '请假中']),
        el('strong', { class: 'rc-stat__v', text: String(inLeave) })
      ]),
      el('div', { class: 'rc-stat' + (pending ? ' rc-stat--amber' : '') }, [
        el('span', { class: 'rc-stat__l' }, [el('i', { 'aria-hidden': 'true' }), '待审批']),
        el('strong', { class: 'rc-stat__v', text: String(pending) })
      ])
    ]));

    /* ---------- 工具栏 ---------- */
    var state = { kw: '' };
    var searchTimer2 = 0;
    var bar = el('div', { class: 'rc-bar' }, [
      el('span', { class: 'rc-bar__hint', text: '按姓名或学号筛选' }),
      el('div', { class: 'rc-tools' }, [
        el('div', { class: 'rc-search' }, [
          el('span', {
            class: 'rc-search__ico',
            html: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round"><circle cx="11" cy="11" r="7"/><path d="M20 20l-3.6-3.6"/></svg>'
          }),
          el('input', {
            type: 'search',
            placeholder: '搜索姓名 / 学号',
            autocomplete: 'off',
            // 同 records：逐键重建去抖 180ms；零入场动效
            onInput: function (e) {
              state.kw = e.target.value.trim();
              clearTimeout(searchTimer2);
              searchTimer2 = setTimeout(paint, 180);
            }
          })
        ])
      ])
    ]);
    page.appendChild(bar);

    var card = el('div', { class: 'rc-card' });
    page.appendChild(card);

    function paint() {
      var kw = state.kw;
      var rows = all.filter(function (s) {
        if (!kw) return true;
        return (s.name || '').indexOf(kw) >= 0 || (s.no || '').indexOf(kw) >= 0;
      });

      card.innerHTML = '';
      if (!rows.length) {
        card.appendChild(el('div', { class: 'rc-empty' }, [
          el('div', { class: 'rc-empty__t', text: '没有匹配的学生。' }),
          el('div', { class: 'rc-empty__s', text: '检查关键词，或确认班级绑定是否完整。' })
        ]));
        return;
      }

      card.appendChild(stuTable(rows));
      card.appendChild(el('div', { class: 'rc-foot' }, [
        el('span', {}, [
          '当前显示 ', el('b', { text: String(rows.length) }), ' 人 · 共 ',
          el('b', { text: String(all.length) }), ' 人'
        ]),
        el('span', { text: '仅含你负责的班级 · 点击一行查看其申请记录' })
      ]));
    }

    paint();
  };
})();
