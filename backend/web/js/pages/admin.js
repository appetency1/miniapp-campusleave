/* ============================================================
   pages/admin.js —— 管理端 4 个页面（账号 / 班级 / 辅导员绑定 / 系统配置）

   为什么四页放一个文件：它们共用同一套"表格 + 抽屉表单"骨架，
   拆成四个文件会有四份重复的 field/drawer/refresh 代码。
   路由器上仍是四个独立路由（#/admin/users 等），互不影响。

   数据来源：window.STORE.admin（由 api.loadAdminStore 一次拉齐）。
   写操作成功后统一调 ADMIN.api.refresh() 再重绘当前页——不做局部改内存，
   避免"界面显示改了、后端其实失败"。
   ============================================================ */
(function () {
  var ADMIN = window.ADMIN;
  var ui = ADMIN.ui;
  var el = ui.el;
  var api = ADMIN.api;

  /* ================= 通用：字段与抽屉表单 ================= */

  function field(label, input, hint) {
    return el('div', { class: 'field' }, [
      el('label', { class: 'field-label', text: label }),
      input,
      hint ? el('div', { class: 'field-hint', text: hint }) : null
    ]);
  }

  function textInput(placeholder, value, type) {
    return el('input', {
      class: 'input',
      attrs: {
        type: type || 'text',
        placeholder: placeholder || '',
        value: value == null ? '' : value,
        autocomplete: 'off'
      }
    });
  }

  function selectInput(options, value) {
    var s = el('select', { class: 'input' });
    options.forEach(function (o) {
      var opt = el('option', { attrs: { value: String(o.value) }, text: o.label });
      if (String(o.value) === String(value)) opt.selected = true;
      s.appendChild(opt);
    });
    return s;
  }

  /**
   * 打开一个抽屉表单。
   * @param {string} title
   * @param {Array}  fields  [{key, label, type, options, placeholder, hint, value}]
   * @param {string} submitText
   * @param {Function} onSubmit (values) => Promise
   */
  function openForm(title, fields, submitText, onSubmit) {
    var inputs = {};
    var nodes = fields.map(function (f) {
      var input;
      if (f.type === 'select') input = selectInput(f.options, f.value);
      else input = textInput(f.placeholder, f.value, f.type === 'password' ? 'password' : 'text');
      input.id = 'f-' + f.key;
      inputs[f.key] = input;
      return field(f.label, input, f.hint);
    });

    /* role="alert" 比那 120ms 的显影重要得多：错误必须让读屏打断当前朗读。
       只加在错误容器上，不给整个表单加。 */
    var err = el('div', { class: 'form-err', attrs: { role: 'alert' } });
    var submit = el('button', { class: 'btn btn--primary', attrs: { type: 'submit' }, text: submitText });
    var cancel = el('button', { class: 'btn btn--secondary', attrs: { type: 'button' }, text: '取消' });

    var form = el('form', { class: 'drawer-form' }, [
      el('div', { class: 'drawer-title', text: title })
    ].concat(nodes).concat([
      err,
      el('div', { class: 'drawer-actions' }, [cancel, submit])
    ]));

    var d = ui.drawer(form);
    var busy = false;
    cancel.addEventListener('click', d.close);
    form.addEventListener('submit', function (e) {
      e.preventDefault();
      // 回车可能连续触发 submit：busy 兜底，按钮 disabled 在部分浏览器拦不住隐式提交
      if (busy) return;
      busy = true;
      var values = {};
      fields.forEach(function (f) { values[f.key] = (inputs[f.key].value || '').trim(); });
      submit.disabled = true;
      submit.textContent = '提交中…';
      Promise.resolve(onSubmit(values)).then(function () {
        d.close();
      }).catch(function (ex) {
        busy = false;
        submit.disabled = false;
        submit.textContent = submitText;
        err.textContent = (ex && ex.message) || '操作失败';
      });
    });

    /* 焦点交给 ui.drawer() 统一处理（打开时自动聚焦面板内第一个可聚焦元素）。
       原来这里有个 setTimeout(60) 手动聚焦 —— 60ms 是个时序赌注，而且只在
       这一个调用点修了，其他抽屉仍然没有焦点。 */
  }

  /** 写操作统一出口：成功后刷新 STORE 并重绘当前页。
      写已经成功但刷新失败时，不能把整个操作报成「操作失败」导致用户重复提交。 */
  function act(promise, okText) {
    return promise.then(function () {
      return api.refresh().then(function () {
        if (okText) toast(okText);
      }, function (e) {
        console.warn('[admin] 刷新失败（写操作已成功）', e);
        toast((okText ? okText + '成功' : '操作成功') + '，但数据刷新失败，请刷新页面');
      }).then(function () {
        ADMIN.shell.rerender();
      });
    });
  }

  // 轻提示统一走 ui.toast（app.js 顶栏也要用），这里保留同名薄封装，
  // 免得改十几处调用点
  function toast(text) {
    ADMIN.ui.toast(text);
  }

  /** 页头右侧的动作按钮 */
  function headBtn(text, onClick) {
    return el('button', { class: 'btn btn--primary btn--sm', attrs: { type: 'button' }, text: text, onClick: onClick });
  }

  var statStrip = ui.statStrip;

  /* ================= 0. 概览（管理员首页） ================= */

  function greetWord() {
    var h = new Date().getHours();
    if (h < 6) return '凌晨好';
    if (h < 12) return '上午好';
    if (h < 14) return '中午好';
    if (h < 18) return '下午好';
    return '晚上好';
  }

  function num(n) { return String(n == null ? 0 : n).replace(/\B(?=(\d{3})+(?!\d))/g, ','); }

  /** 折线图：7 天两条线（离校 / 校内），带网格与面积渐变 */
  function trendSvg(trend) {
    var W = 420, H = 190, padL = 32, padR = 12, padT = 14, padB = 26;
    var iw = W - padL - padR, ih = H - padT - padB;
    var n = trend.length || 1;
    var max = 10;
    trend.forEach(function (t) { max = Math.max(max, t.off || 0, t.on || 0); });
    max = Math.ceil(max / 10) * 10;

    function xAt(i) { return padL + (n === 1 ? iw / 2 : iw * i / (n - 1)); }
    function yAt(v) { return padT + ih - ih * (v || 0) / max; }

    function path(key) {
      return trend.map(function (t, i) {
        return (i ? 'L' : 'M') + xAt(i).toFixed(1) + ' ' + yAt(t[key]).toFixed(1);
      }).join(' ');
    }
    function areaPath(key) {
      return path(key)
        + ' L' + xAt(n - 1).toFixed(1) + ' ' + (padT + ih)
        + ' L' + xAt(0).toFixed(1) + ' ' + (padT + ih) + ' Z';
    }

    var grid = '';
    for (var g = 0; g <= 5; g++) {
      var v = max * g / 5;
      var y = yAt(v);
      grid += '<line x1="' + padL + '" y1="' + y.toFixed(1) + '" x2="' + (W - padR) + '" y2="' + y.toFixed(1) + '" stroke="#E6EBE0" stroke-width="1"/>';
      grid += '<text x="' + (padL - 8) + '" y="' + (y + 3.5).toFixed(1) + '" text-anchor="end" font-size="9" fill="#9AA49D">' + Math.round(v) + '</text>';
    }

    var labels = trend.map(function (t, i) {
      return '<text x="' + xAt(i).toFixed(1) + '" y="' + (H - 8) + '" text-anchor="middle" font-size="9" fill="#9AA49D">' + t.date + '</text>';
    }).join('');

    var dots = function (key, color) {
      return trend.map(function (t, i) {
        return '<circle cx="' + xAt(i).toFixed(1) + '" cy="' + yAt(t[key]).toFixed(1) + '" r="2.6" fill="#fff" stroke="' + color + '" stroke-width="1.6"/>';
      }).join('');
    };

    /* 三个动作并行收尾在 320ms，不是串行相加（串行会变成 320+180+120=620，严重越界）：
       线先"划"出来（stroke 生长），面再"洇"上去（fill-opacity），最后点才出现。
       pathLength="1" 是关键：进度归一成 0–1，纯 CSS 就能跑，
       不需要 getTotalLength()、不需要 JS 量长度。
       明确否决"遮罩扫过"：要额外 clipPath + 跟随移动的 rect，等比缩放的 viewBox
       一改窗口尺寸就得重算裁剪，在零构建项目里维护成本远高于收益。 */
    return '<svg viewBox="0 0 ' + W + ' ' + H + '" class="ah-svg" preserveAspectRatio="xMidYMid meet">'
      + '<defs>'
      + '<linearGradient id="gOff" x1="0" y1="0" x2="0" y2="1"><stop offset="0%" stop-color="#4A7C59" stop-opacity=".18"/><stop offset="100%" stop-color="#4A7C59" stop-opacity="0"/></linearGradient>'
      + '<linearGradient id="gOn" x1="0" y1="0" x2="0" y2="1"><stop offset="0%" stop-color="#C9A227" stop-opacity=".16"/><stop offset="100%" stop-color="#C9A227" stop-opacity="0"/></linearGradient>'
      + '</defs>'
      + grid
      + '<path class="ah-trend-area" d="' + areaPath('off') + '" fill="url(#gOff)"/>'
      + '<path class="ah-trend-area" d="' + areaPath('on') + '" fill="url(#gOn)"/>'
      + '<path class="ah-trend-line ah-trend-line--off" pathLength="1" d="' + path('off') + '" fill="none" stroke="#4A7C59" stroke-width="2" stroke-linejoin="round" stroke-linecap="round"/>'
      + '<path class="ah-trend-line ah-trend-line--on" pathLength="1" d="' + path('on') + '" fill="none" stroke="#C9A227" stroke-width="2" stroke-linejoin="round" stroke-linecap="round"/>'
      // 数据点全体同时出现（逐点 24ms 会把总时长推到 320ms 之外）
      + '<g class="ah-trend-dots">'
      + dots('off', '#4A7C59')
      + dots('on', '#C9A227')
      + '</g>'
      + labels
      + '</svg>';
  }

  /** 环形图：类型分布，中间显示总数 */
  function donutSvg(types, total) {
    var size = 132, cx = size / 2, cy = size / 2, R = 56, r = 39;
    var colors = ['#2F6B45', '#C9A227', '#A8B5A0', '#D9DED6'];
    var sum = types.reduce(function (a, t) { return a + (t.value || 0); }, 0);

    if (!sum) {
      return '<svg viewBox="0 0 ' + size + ' ' + size + '" class="ah-donut-svg">'
        + '<circle cx="' + cx + '" cy="' + cy + '" r="' + ((R + r) / 2) + '" fill="none" stroke="#E6EBE0" stroke-width="' + (R - r) + '"/>'
        + '</svg>';
    }

    var acc = 0;
    var paths = types.map(function (t, i) {
      var a0 = acc / sum * Math.PI * 2 - Math.PI / 2;
      acc += t.value || 0;
      var a1 = acc / sum * Math.PI * 2 - Math.PI / 2;
      var large = (a1 - a0) > Math.PI ? 1 : 0;
      var x0 = cx + R * Math.cos(a0), y0 = cy + R * Math.sin(a0);
      var x1 = cx + R * Math.cos(a1), y1 = cy + R * Math.sin(a1);
      var x2 = cx + r * Math.cos(a1), y2 = cy + r * Math.sin(a1);
      var x3 = cx + r * Math.cos(a0), y3 = cy + r * Math.sin(a0);
      var d = 'M' + x0.toFixed(2) + ' ' + y0.toFixed(2)
        + ' A' + R + ' ' + R + ' 0 ' + large + ' 1 ' + x1.toFixed(2) + ' ' + y1.toFixed(2)
        + ' L' + x2.toFixed(2) + ' ' + y2.toFixed(2)
        + ' A' + r + ' ' + r + ' 0 ' + large + ' 0 ' + x3.toFixed(2) + ' ' + y3.toFixed(2) + ' Z';
      return '<path class="ah-donut-seg" d="' + d + '" fill="' + colors[i % colors.length] + '"/>';
    }).join('');

    /* 扇区是 fill 路径（没有 stroke），所以不能用 stroke-dasharray 描边生长，
       改成各段 opacity 0→1 分段落墨（css/motion.css）。也不能用旋转扫过：
       中途会露出"半片饼"，看着像加载失败。 */
    return '<svg viewBox="0 0 ' + size + ' ' + size + '" class="ah-donut-svg">'
      + paths
      + '<text x="' + cx + '" y="' + (cy - 7) + '" text-anchor="middle" font-size="9" fill="#7C877F">总计</text>'
      + '<text class="ah-donut-total" x="' + cx + '" y="' + (cy + 15) + '" text-anchor="middle" font-size="18" font-weight="700" fill="#1F2A24">' + num(total) + '</text>'
      + '</svg>';
  }

  ADMIN.pages.adminHome = function (page) {
    page.className = 'page page--scroll';

    var ov = (STORE.admin && STORE.admin.overview) || {};
    var st = ov.stats || {};
    var dl = ov.deltas || {};
    var trend = ov.trend || [];
    var types = ov.types || [];
    var recent = ov.recent || [];
    var alerts = ov.alerts || [];
    var todo = ov.todo || {};

    var now = new Date();
    var WEEK = ['周日', '周一', '周二', '周三', '周四', '周五', '周六'];

    var root = el('div', { class: 'wb' });
    var main = el('div', { class: 'wb-main' });
    var side = el('div', { class: 'wb-side' });
    root.appendChild(main);
    root.appendChild(side);
    page.appendChild(root);

    /* ---------- 问候 + 手写标语 ---------- */
    main.appendChild(el('div', { class: 'ah-head' }, [
      el('div', {}, [
        el('h1', { class: 'ah-title', text: greetWord() + '，' + (STORE.teacher.name || '管理员') }),
        el('div', { class: 'ah-date', text: (now.getMonth() + 1) + '月' + now.getDate() + '日 · ' + WEEK[now.getDay()] })
      ]),
      el('div', { class: 'ah-slogan', text: '用心管理  保障每一份请假' })
    ]));

    /* ---------- 四个统计卡 ---------- */
    var STATS = [
      { icon: 'stat-student', label: '学生总数', value: st.studentTotal, delta: dl.studentTotal, unit: '较上月' },
      { icon: 'stat-apply', label: '今日申请', value: st.todayApplications, delta: dl.todayApplications, unit: '较昨日' },
      { icon: 'stat-active', label: '请假中', value: st.inProgress, delta: dl.inProgress, unit: '较昨日' },
      { icon: 'stat-pending', label: '待处理', value: st.pending, delta: dl.pending, unit: '较昨日' }
    ];
    var statRow = el('div', { class: 'ah-stats' });
    STATS.forEach(function (s) {
      var d = s.delta || 0;
      var tone = d > 0 ? 'up' : d < 0 ? 'down' : 'flat';
      var deltaText = d === 0 ? '持平' : (d > 0 ? '↑ ' : '↓ ') + Math.abs(d) + ' ' + s.unit;
      statRow.appendChild(el('div', { class: 'ah-stat' }, [
        el('span', { class: 'ah-stat-ico' }, [ui.pngIcon(s.icon, 26)]),
        el('div', { class: 'ah-stat-body' }, [
          el('span', { class: 'ah-stat-label', text: s.label }),
          el('span', { class: 'ah-stat-value', text: num(s.value) }),
          el('span', { class: 'ah-stat-delta ah-stat-delta--' + tone, text: deltaText })
        ])
      ]));
    });
    main.appendChild(statRow);

    /* ---------- 图表行 ---------- */
    var charts = el('div', { class: 'ah-charts' });

    var trendCard = el('div', { class: 'wb-card ah-chart' }, [
      el('div', { class: 'wb-card-head' }, [
        el('span', { class: 'wb-card-title', text: '请假概况' }),
        el('span', { class: 'ah-legend-inline' }, [
          el('i', { class: 'ah-dot ah-dot--off' }), el('span', { text: '离校请假' }),
          el('i', { class: 'ah-dot ah-dot--on' }), el('span', { text: '校内请假' })
        ])
      ])
    ]);
    var trendBox = el('div', { class: 'ah-svg-box' });
    trendBox.innerHTML = trendSvg(trend);
    trendCard.appendChild(trendBox);
    charts.appendChild(trendCard);

    var donutCard = el('div', { class: 'wb-card ah-chart ah-chart--donut' }, [
      el('div', { class: 'wb-card-head' }, [
        el('span', { class: 'wb-card-title', text: '请假类型分布' })
      ])
    ]);
    var donutWrap = el('div', { class: 'ah-donut' });
    var donutBox = el('div', { class: 'ah-donut-box' });
    donutBox.innerHTML = donutSvg(types, ov.typeTotal || 0);
    donutWrap.appendChild(donutBox);

    var legend = el('div', { class: 'ah-donut-legend' });
    var COLORS = ['#2F6B45', '#C9A227', '#A8B5A0', '#D9DED6'];
    if (types.length) {
      types.forEach(function (t, i) {
        legend.appendChild(el('div', { class: 'ah-legend-row' }, [
          el('i', { class: 'ah-dot', style: { background: COLORS[i % COLORS.length] } }),
          el('span', { class: 'ah-legend-name', text: t.name }),
          el('span', { class: 'ah-legend-val', text: String(t.value) }),
          el('span', { class: 'ah-legend-pct', text: t.pct + '%' })
        ]));
      });
    } else {
      legend.appendChild(el('div', { class: 'ah-legend-empty', text: '近 7 天没有申请记录' }));
    }
    donutWrap.appendChild(legend);
    donutCard.appendChild(donutWrap);
    charts.appendChild(donutCard);
    main.appendChild(charts);

    /* ---------- 最近申请动态 ---------- */
    var recentCard = el('div', { class: 'wb-card wb-recent' }, [
      el('div', { class: 'wb-card-head' }, [
        el('span', { class: 'wb-card-title', text: '最近申请动态' }),
        el('a', { class: 'wb-card-more', href: '#/admin/records', text: '全部 ›' })
      ])
    ]);
    if (recent.length) {
      recentCard.appendChild(ui.table({
        rowKey: 'id',
        cols: [
          {
            label: '提交', width: 82, render: function (a) {
              return el('span', { class: 'wb-time', text: String(a.submittedAt || '').slice(11, 16) });
            }
          },
          {
            label: '学生', width: 176, render: function (a) {
              return el('span', { class: 'cell-2' }, [
                el('span', { text: a.studentName }),
                el('span', { class: 'cell-sub', text: a.className || '—' })
              ]);
            }
          },
          { label: '类型 · 场景', width: 126, render: function (a) { return a.type + ' · ' + a.scene; } },
          { label: '请假区间', render: function (a) { return el('span', { class: 'wb-time', text: adminRange(a.start, a.end) }); } },
          {
            label: '状态', width: 94, render: function (a) {
              return el('span', { class: 'pill ' + adminPill(a.status, a.effective), text: adminPillText(a.status, a.effective) });
            }
          }
        ],
        rows: recent
      }));
    } else {
      recentCard.appendChild(ui.empty({ art: 'assets/asset-stationery.png', title: '还没有申请记录。', note: '学生提交后会出现在这里。' }));
    }
    main.appendChild(recentCard);

    /* ---------- 右栏 ---------- */
    side.appendChild(el('div', { class: 'ah-status' }, [
      el('div', { class: 'ah-status-text' }, [
        el('div', { class: 'ah-status-title' }, [
          el('span', { class: 'ah-status-dot' }),
          el('span', { text: '系统运行正常' })
        ]),
        el('div', { class: 'ah-status-note', text: '请假管理系统各项功能正常' })
      ]),
      el('div', { class: 'ah-status-art' })
    ]));

    var todoCard = el('div', { class: 'wb-card side-card' }, [
      el('div', { class: 'wb-card-head ah-side-head' }, [
        el('span', { class: 'wb-card-title', text: '待处理事项' }),
        el('a', { class: 'wb-card-more', href: '#/admin/apps', text: '全部 ›' })
      ])
    ]);
    /* 待办 / 提醒各用一个独立容器：错落需要"同类型的兄弟节点"才能按序排延迟。
       直接挂在卡片里，卡片头也是一个 div，序号会错位。 */
    var todoList = el('div', { class: 'ah-side-list' });
    [
      { icon: 'nav-checklist', label: '待审批申请', value: todo.pending || 0, tone: 'amber', href: '#/admin/apps' },
      { icon: 'nav-shield', label: '异常核验', value: todo.pendingReview || 0, tone: 'red', href: '#/admin/review' },
      { icon: 'nav-doc', label: '待处理续假', value: todo.pendingExtension || 0, tone: 'blue', href: '#/admin/apps' }
    ].forEach(function (t) {
      todoList.appendChild(el('a', { class: 'ah-todo-row', href: t.href }, [
        ui.pngIcon(t.icon, 17),
        el('span', { class: 'ah-todo-label', text: t.label }),
        el('span', { class: 'ah-badge ah-badge--' + t.tone, text: String(t.value) })
      ]));
    });
    todoCard.appendChild(todoList);
    side.appendChild(todoCard);

    var alertCard = el('div', { class: 'wb-card side-card' }, [
      el('div', { class: 'wb-card-head ah-side-head' }, [
        el('span', { class: 'wb-card-title', text: '系统提醒' })
      ])
    ]);
    var alertList = el('div', { class: 'ah-side-list' });
    (alerts.length ? alerts : [{ tone: 'info', text: '暂无提醒', note: '', time: '' }]).forEach(function (a) {
      alertList.appendChild(el('div', { class: 'ah-alert-row' }, [
        el('span', { class: 'ah-alert-dot ah-alert-dot--' + (a.tone || 'info') }),
        el('div', { class: 'ah-alert-body' }, [
          el('div', { class: 'ah-alert-text', text: a.text }),
          el('div', { class: 'ah-alert-time', text: a.time || '' })
        ])
      ]));
    });
    alertCard.appendChild(alertList);
    side.appendChild(alertCard);

    side.appendChild(el('div', { class: 'ah-promo' }, [
      el('div', { class: 'ah-promo-title', text: '守护校园的每一份请假' }),
      el('div', { class: 'ah-promo-note', text: '让管理更简单，让关怀更近一步' }),
      el('div', { class: 'ah-promo-art' })
    ]));

    /* 右栏两组列表逐条落位（与图表绘制同时进行，页面是"拼装"出来的） */
    if (ADMIN.motion && ADMIN.motion.enterList) {
      ADMIN.motion.enterList(todoList);
      ADMIN.motion.enterList(alertList);
    }
  };

  function adminRange(s0, e0) {
    var s = String(s0 || ''), e = String(e0 || '');
    if (!s || !e) return '';
    return s.slice(5, 16) + ' — ' + e.slice(11, 16);
  }

  function adminPillText(status, eff) {
    if (status === 'PENDING') return '待审批';
    if (status === 'REJECTED') return '已取回';
    if (status === 'WITHDRAWN') return '已撤回';
    if (status === 'CANCELLED') return '已取消';
    if (status === 'COMPLETED' || eff === 'COMPLETED') return '已销假';
    if (eff === 'IN_PROGRESS') return '请假中';
    if (eff === 'OVERDUE') return '逾期';
    return '已通过';
  }

  function adminPill(status, eff) {
    if (status === 'PENDING') return 'pill--amber';
    if (status === 'REJECTED' || status === 'CANCELLED') return 'pill--red';
    if (status === 'COMPLETED' || eff === 'COMPLETED') return 'pill--gray';
    if (eff === 'IN_PROGRESS') return 'pill--blue';
    return 'pill--green';
  }


  /* ================= 占位页 ================= */
  ADMIN.pages.soon = function (page) {
    page.className = 'page page--scroll';
    page.appendChild(ui.pageHead({ title: '开发中' }));
    page.appendChild(el('div', { class: 'wb-card' }, [
      ui.empty({
        art: 'assets/asset-stationery.png',
        title: '这个页面还没做',
        note: '管理员端的业务数据视图（全校请假申请 / 记录 / 核验 / 请假规则）还没实现，先用「概览」看统计，或切到教师账号看明细。'
      })
    ]));
  };

  /* ================= 3.6 申请列表（请假申请 / 请假记录 / 异常核验共用） ================= */

  /** 三个菜单共用一套列表，靠 URL 判断取哪一份数据 */
  function appsMode() {
    var p = (ADMIN.router && ADMIN.router.current()) || '';
    if (p.indexOf('/admin/records') === 0) return 'records';
    if (p.indexOf('/admin/review') === 0) return 'review';
    return 'pending';
  }

  var APPS_META = {
    pending: { title: '请假申请', scope: 'pending', note: '按提交时间倒序 · 全校口径' },
    records: { title: '请假记录', scope: 'all', note: '全部状态 · 按提交时间倒序' },
    review: { title: '异常核验', scope: 'all', review: 'PENDING_REVIEW', note: '定位失败的申请，需要人工核验' }
  };

  function appPillText(r) {
    if (r.status === 'PENDING') return '待审批';
    if (r.status === 'REJECTED') return '已取回';
    if (r.status === 'WITHDRAWN') return '已撤回';
    if (r.status === 'CANCELLED') return '已取消';
    if (r.status === 'COMPLETED' || r.effective === 'COMPLETED') return '已销假';
    if (r.effective === 'IN_PROGRESS') return '请假中';
    if (r.effective === 'OVERDUE') return '逾期';
    if (r.needReview) return '待核验';
    return '已通过';
  }

  function appPill(r) {
    if (r.needReview) return 'pill--red';
    if (r.status === 'PENDING') return 'pill--amber';
    if (r.status === 'REJECTED' || r.status === 'CANCELLED') return 'pill--red';
    if (r.status === 'COMPLETED' || r.effective === 'COMPLETED') return 'pill--gray';
    if (r.effective === 'IN_PROGRESS') return 'pill--blue';
    return 'pill--green';
  }

  /** 申请详情抽屉：管理员只读，不做审批动作 */
  function openAppDetail(r) {
    var inner = el('div', { class: 'app-detail' }, [
      el('div', { class: 'drawer-title', text: r.studentName + ' · ' + r.type + ' · ' + r.scene }),
      el('div', { class: 'app-detail-sub' }, [
        el('span', { class: 'mono', text: r.applicationNo || '' }),
        el('span', { class: 'pill ' + appPill(r), text: appPillText(r) }),
        r.unassigned && r.status === 'PENDING'
          ? el('span', { class: 'pill pill--amber', text: '待办池 · 无辅导员' }) : null
      ].filter(Boolean))
    ]);
    var dr = ui.drawer(inner);
    var rows = [
      ['学生', r.studentName + '（' + (r.studentNo || '—') + '）'],
      ['班级', r.className || '—'],
      ['类型 · 场景', r.type + ' · ' + r.scene],
      ['请假区间', (r.start || '') + ' → ' + (r.end || '')],
      ['提交时间', r.submittedAt || '—'],
      ['请假原因', r.reason || '—']
    ];
    if (r.sceneCode === 'OFF_CAMPUS') rows.push(['离校去向', r.destination || '—']);
    if (r.contactPhone) rows.push(['联系电话', r.contactPhone]);
    if (r.approvedByName) {
      rows.push(['审批人', r.approvedByName + (r.approvedAt ? ' · ' + r.approvedAt : '')]);
    }
    if (r.cancelReason) rows.push(['取消原因', r.cancelReason]);
    if (r.needReview) rows.push(['核验状态', '学生定位失败，等待人工核验']);

    var list = el('div', { class: 'app-detail-list' });
    rows.forEach(function (kv) {
      list.appendChild(el('div', { class: 'app-detail-row' }, [
        el('span', { class: 'app-detail-k', text: kv[0] }),
        el('span', { class: 'app-detail-v', text: kv[1] })
      ]));
    });
    inner.appendChild(list);

    // 管理员纠错入口（V1.9）：代批 / 驳回 / 重开 / 强制关闭
    var ops = el('div', { class: 'drawer-actions' });
    var done = function (p, okText) {
      return act(p, okText).then(function () { dr.close(); });
    };
    if (r.status === 'PENDING') {
      ops.appendChild(el('button', {
        class: 'btn btn--secondary', attrs: { type: 'button' }, text: '驳回',
        onClick: function () {
          var reason = window.prompt('驳回理由（必填）');
          if (!reason || !reason.trim()) return;
          done(api.post('/admin/applications/' + r.id + '/reject', { reason: reason }), '已驳回');
        }
      }));
      ops.appendChild(el('button', {
        class: 'btn btn--primary', attrs: { type: 'button' }, text: '管理员通过',
        onClick: function () {
          if (!window.confirm('确认通过该申请？')) return;
          done(api.post('/admin/applications/' + r.id + '/approve', { comment: '管理员代批' }), '已通过');
        }
      }));
    } else if (['REJECTED', 'WITHDRAWN', 'CANCELLED'].indexOf(r.status) >= 0) {
      ops.appendChild(el('button', {
        class: 'btn btn--secondary', attrs: { type: 'button' }, text: '重开申请',
        onClick: function () {
          var reason = window.prompt('重开原因（必填）');
          if (!reason || !reason.trim()) return;
          done(api.post('/admin/applications/' + r.id + '/reopen', { reason: reason }), '已重开');
        }
      }));
    } else if (r.status === 'APPROVED') {
      ops.appendChild(el('button', {
        class: 'btn btn--secondary', attrs: { type: 'button' }, text: '强制关闭',
        onClick: function () {
          var reason = window.prompt('关闭原因（必填）');
          if (!reason || !reason.trim()) return;
          done(api.post('/admin/applications/' + r.id + '/close', { reason: reason }), '已关闭');
        }
      }));
    }
    if (ops.children.length) inner.appendChild(ops);
  }

  ADMIN.pages.adminApps = function (page) {
    page.className = 'page page--scroll';

    var mode = appsMode();
    var meta = APPS_META[mode];
    var PAGE_SIZE = 50;
    var state = { kw: '', status: '', page: 1, total: 0, pool: false };

    page.appendChild(ui.pageHead({
      title: meta.title,
      right: [el('div', { class: 'page-meta', text: meta.note })]
    }));

    var statBox = el('div', {});
    page.appendChild(statBox);

    var bar = el('div', { class: 'tbl-toolbar' });
    if (mode === 'pending') {
      // 管理员待办池：无辅导员（或原辅导员停用）的待审批申请
      bar.appendChild(el('button', {
        class: 'btn btn--secondary btn--sm', attrs: { type: 'button' }, text: '只看待办池（无辅导员）',
        onClick: function (e) {
          state.pool = !state.pool;
          state.page = 1;
          e.currentTarget.textContent = state.pool ? '看待审批全部' : '只看待办池（无辅导员）';
          load();
        }
      }));
    }
    if (mode === 'records') {
      var seg = el('div', { class: 'seg' });
      [
        { key: '', label: '全部' },
        { key: 'PENDING', label: '待审批' },
        { key: 'APPROVED', label: '已通过' },
        { key: 'COMPLETED', label: '已销假' },
        { key: 'REJECTED', label: '已驳回' }
      ].forEach(function (f) {
        seg.appendChild(el('button', {
          class: 'seg-item' + (f.key === '' ? ' is-on' : ''),
          attrs: { type: 'button' },
          dataset: { key: f.key },
          text: f.label,
          onClick: function () {
            state.status = f.key;
            state.page = 1;
            Array.prototype.forEach.call(seg.children, function (n) {
              n.classList.toggle('is-on', n.dataset.key === f.key);
            });
            load();
          }
        }));
      });
      bar.appendChild(seg);
    }
    bar.appendChild(el('input', {
      class: 'input input--search',
      attrs: { type: 'search', placeholder: '搜索姓名 / 学号 / 班级', autocomplete: 'off' },
      onInput: function (e) {
        state.kw = e.target.value.trim();
        state.page = 1;
        clearTimeout(bar._t);
        bar._t = setTimeout(load, 260);
      }
    }));
    page.appendChild(bar);

    var box = el('div', { class: 'tbl-wrap' });
    page.appendChild(box);
    var pager = el('div', { class: 'page-meta', style: { padding: '10px 0', display: 'flex', gap: '12px', alignItems: 'center' } });
    page.appendChild(pager);
    box.appendChild(ui.empty({ title: '加载中…', note: '' }));

    function load() {
      // 状态筛选走后端 status 参数；以前是取前 100 条在前端再 filter —— 前 100 里没有就假空
      var qs = ['size=' + PAGE_SIZE, 'page=' + state.page];
      if (meta.scope) qs.push('scope=' + meta.scope);
      if (meta.review) qs.push('review=' + meta.review);
      if (state.status) qs.push('status=' + state.status);
      if (state.pool) qs.push('pool=true');
      if (state.kw) qs.push('keyword=' + encodeURIComponent(state.kw));

      api.get('/admin/applications?' + qs.join('&')).then(function (res) {
        var list = (res && res.list) || [];
        state.total = (res && res.total) || 0;
        var totalPages = Math.max(1, Math.ceil(state.total / PAGE_SIZE));

        statBox.innerHTML = '';
        statBox.appendChild(statStrip([
          { label: '匹配总数', value: state.total },
          { label: '本页待审批', value: list.filter(function (r) { return r.status === 'PENDING'; }).length },
          { label: '本页请假中', value: list.filter(function (r) { return r.effective === 'IN_PROGRESS'; }).length },
          { label: '本页待核验', value: list.filter(function (r) { return r.needReview; }).length, warn: list.some(function (r) { return r.needReview; }) }
        ]));

        box.innerHTML = '';
        pager.innerHTML = '';
        if (!list.length) {
          box.appendChild(ui.empty({
            art: 'assets/asset-stationery.png',
            title: mode === 'review' ? '没有待核验的申请。' : '没有匹配的申请。',
            note: mode === 'review' ? '学生位置校验失败后才会进入这里。' : '换个关键词或筛选条件试试。'
          }));
        } else {
          box.appendChild(ui.table({
            rowKey: 'id',
            cols: [
              {
                label: '学生', width: 172, render: function (r) {
                  return el('span', { class: 'cell-2' }, [
                    el('span', { text: r.studentName }),
                    el('span', { class: 'cell-sub', text: r.className || '—' })
                  ]);
                }
              },
              { label: '类型 · 场景', width: 118, render: function (r) { return r.type + ' · ' + r.scene; } },
              {
                label: '请假区间', render: function (r) {
                  return el('span', { class: 'wb-time', text: adminRange(r.start, r.end) });
                }
              },
              {
                label: '提交', width: 116, render: function (r) {
                  return el('span', { class: 'wb-time', text: String(r.submittedAt || '').slice(5, 16) });
                }
              },
              {
                label: '状态', width: 92, render: function (r) {
                  return el('span', { class: 'pill ' + appPill(r), text: appPillText(r) });
                }
              },
              {
                label: '操作', width: 76, align: 'right', render: function (r) {
                  return el('button', {
                    class: 'link-btn', attrs: { type: 'button' }, text: '查看',
                    onClick: function (e) { e.stopPropagation(); openAppDetail(r); }
                  });
                }
              }
            ],
            rows: list
          }));
        }

        // 真分页：后端 total 驱动，不再"只显示前 N 条还说是全部"
        if (state.total > 0) {
          pager.appendChild(el('span', {
            text: '第 ' + state.page + ' / ' + totalPages + ' 页 · 共 ' + state.total + ' 条'
          }));
          if (state.page > 1) {
            pager.appendChild(el('button', {
              class: 'link-btn', attrs: { type: 'button' }, text: '上一页',
              onClick: function () { state.page -= 1; load(); }
            }));
          }
          if (state.page < totalPages) {
            pager.appendChild(el('button', {
              class: 'link-btn', attrs: { type: 'button' }, text: '下一页',
              onClick: function () { state.page += 1; load(); }
            }));
          }
          if (state.page > totalPages) { state.page = totalPages; load(); }
        }
      }).catch(function (e) {
        box.innerHTML = '';
        box.appendChild(ui.empty({ title: '加载失败', note: e.message || '' }));
      });
    }

    load();
  };

  /* ================= 1. 账号 ================= */

  ADMIN.pages.adminUsers = function (page) {
    page.className = 'page page--scroll';
    var all = (STORE.admin && STORE.admin.users) || [];
    var state = { role: '', kw: '' };

    page.appendChild(ui.pageHead({
      // 标题与左侧菜单「账号管理」保持一致：原来标题只写"账号"，
      // 从下拉跳过来的人不容易确认自己到没到对的地方
      title: '账号管理',
      right: [
        el('div', { class: 'page-meta', text: '共 ' + all.length + ' 个' }),
        headBtn('新建账号', function () { openCreateUser(); })
      ]
    }));

    page.appendChild(statStrip([
      { label: '账号总数', value: all.length },
      { label: '学生', value: all.filter(function (u) { return u.role === 'STUDENT'; }).length },
      { label: '教师', value: all.filter(function (u) { return u.role === 'TEACHER'; }).length },
      { label: '已停用', value: all.filter(function (u) { return u.status !== 'ACTIVE'; }).length, warn: true }
    ]));

    var bar = el('div', { class: 'tbl-toolbar' });
    var seg = el('div', { class: 'seg' });
    [
      { key: '', label: '全部' },
      { key: 'STUDENT', label: '学生' },
      { key: 'TEACHER', label: '教师' },
      { key: 'ADMIN', label: '管理员' }
    ].forEach(function (f) {
      seg.appendChild(el('button', {
        class: 'seg-item' + (f.key === state.role ? ' is-on' : ''),
        attrs: { type: 'button' },
        dataset: { key: f.key },
        text: f.label,
        onClick: function (e) {
          state.role = f.key;
          Array.prototype.forEach.call(seg.children, function (n) {
            n.classList.toggle('is-on', n.dataset.key === f.key);
          });
          paint();
        }
      }));
    });
    bar.appendChild(seg);
    bar.appendChild(el('input', {
      class: 'input input--search',
      attrs: { type: 'search', placeholder: '搜索账号 / 姓名', autocomplete: 'off' },
      onInput: function (e) { state.kw = e.target.value.trim(); paint(); }
    }));
    page.appendChild(bar);

    var box = el('div', { class: 'tbl-wrap' });
    page.appendChild(box);

    function paint() {
      var rows = all.filter(function (u) {
        if (state.role && u.role !== state.role) return false;
        if (!state.kw) return true;
        return (u.username || '').indexOf(state.kw) >= 0 || (u.realName || '').indexOf(state.kw) >= 0;
      });
      box.innerHTML = '';
      if (!rows.length) {
        box.appendChild(ui.empty({ title: '没有匹配的账号。', note: '换个关键词，或切换角色筛选。' }));
        return;
      }
      box.appendChild(ui.table({
        rowKey: 'id',
        cols: [
          { label: '账号', width: 140, render: function (u) { return el('span', { class: 'mono', text: u.username }); } },
          { label: '姓名', width: 100, key: 'realName' },
          { label: '角色', width: 90, render: function (u) { return roleLabel(u.role); } },
          {
            label: '归属', width: 220, render: function (u) {
              // 账号列已经是学号/工号了，这里只给班级或院系，别重复
              if (u.role === 'STUDENT') return u.className || '未分班';
              if (u.role === 'TEACHER') return u.department || '—';
              return '—';
            }
          },
          {
            label: '手机', width: 130, render: function (u) {
              return el('span', { class: 'mono', text: u.phone || '—' });
            }
          },
          {
            label: '状态', width: 80, render: function (u) {
              return el('span', { class: 'tag ' + (u.status === 'ACTIVE' ? 'tag--ok' : 'tag--quiet'), text: u.status === 'ACTIVE' ? '正常' : '已停用' });
            }
          },
          {
            // 只有学生会有微信绑定；教师/管理员永远显示 "—"
            label: '微信', width: 84, render: function (u) {
              if (u.role !== 'STUDENT') return el('span', { class: 'page-meta', text: '—' });
              return el('span', {
                class: 'tag ' + (u.wxBound ? 'tag--ok' : 'tag--quiet'),
                text: u.wxBound ? '已绑定' : '未绑定'
              });
            }
          },
          {
            label: '操作', width: 170, align: 'right', render: function (u) {
              var wrap = el('div', { class: 'row-acts' });
              wrap.appendChild(el('button', {
                class: 'link-btn', attrs: { type: 'button' }, text: '重置密码',
                onClick: function (e) {
                  e.stopPropagation();
                  openResetPwd(u);
                }
              }));
              if (u.role === 'STUDENT' && u.wxBound) {
                wrap.appendChild(el('button', {
                  class: 'link-btn', attrs: { type: 'button' }, text: '解绑微信',
                  onClick: function (e) {
                    e.stopPropagation();
                    unbindWx(u);
                  }
                }));
              }
              wrap.appendChild(el('button', {
                class: 'link-btn ' + (u.status === 'ACTIVE' ? 'link-btn--danger' : ''),
                attrs: { type: 'button' },
                text: u.status === 'ACTIVE' ? '停用' : '启用',
                onClick: function (e) {
                  e.stopPropagation();
                  toggleUser(u);
                }
              }));
              return wrap;
            }
          }
        ],
        rows: rows
      }));
    }

    function roleLabel(r) {
      return r === 'STUDENT' ? '学生' : r === 'TEACHER' ? '教师' : '管理员';
    }

    /**
     * 强制解绑微信（03_API §7.5）。
     *
     * 用于学生线下找来的场景。注意：解绑后学生下次进入小程序会回到「未绑定」，
     * 如果他的旧微信还在用，等于旧微信也失效 —— 所以必须先确认再执行。
     */
    function unbindWx(u) {
      var ok = window.confirm(
        '确认解绑 ' + u.realName + '（' + u.username + '）的微信？\n\n' +
        '解绑后该微信下次进入小程序需要重新绑定学号。'
      );
      if (!ok) return;
      act(api.del('/admin/users/' + u.id + '/wx-binding'), '已解绑');
    }

    function toggleUser(u) {
      var next = u.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE';
      act(api.put('/admin/users/' + u.id + '/status', { status: next }),
        next === 'ACTIVE' ? '已启用' : '已停用');
    }

    function openResetPwd(u) {
      openForm('重置密码 · ' + u.realName, [
        { key: 'newPassword', label: '新密码', type: 'password', placeholder: '至少 6 位', hint: '重置后请当面告知本人，系统不会发送短信' }
      ], '确认重置', function (v) {
        if ((v.newPassword || '').length < 6) throw new Error('密码至少 6 位');
        return act(api.put('/admin/users/' + u.id + '/password', { newPassword: v.newPassword }), '密码已重置');
      });
    }

    function openCreateUser() {
      var classes = (STORE.admin.classes || []).filter(function (c) { return c.status === 'ACTIVE'; });
      openForm('新建账号', [
        { key: 'role', label: '角色', type: 'select', options: [
          { value: 'STUDENT', label: '学生' },
          { value: 'TEACHER', label: '教师' },
          { value: 'ADMIN', label: '管理员' }
        ] },
        { key: 'username', label: '账号（学号 / 工号）', placeholder: '如 2023001001' },
        { key: 'realName', label: '姓名', placeholder: '真实姓名' },
        { key: 'phone', label: '手机号', placeholder: '选填' },
        { key: 'classId', label: '所属班级（学生必填）', type: 'select',
          options: [{ value: '', label: '— 非学生可留空 —' }].concat(classes.map(function (c) {
            return { value: c.id, label: c.className };
          })) },
        { key: 'teacherNo', label: '工号（教师必填）', placeholder: '如 T2023003' },
        { key: 'department', label: '院系（教师）', placeholder: '如 计算机学院' },
        { key: 'initialPassword', label: '初始密码', placeholder: '默认 123456' }
      ], '创建', function (v) {
        if (!v.username || !v.realName) throw new Error('账号与姓名必填');
        var body = {
          username: v.username, realName: v.realName, role: v.role,
          phone: v.phone, initialPassword: v.initialPassword || '123456'
        };
        if (v.role === 'STUDENT') {
          if (!v.classId) throw new Error('学生必须选择班级');
          body.classId = Number(v.classId);
          body.studentNo = v.username;
        }
        if (v.role === 'TEACHER') {
          if (!v.teacherNo) throw new Error('教师必须填工号');
          body.teacherNo = v.teacherNo;
          body.department = v.department;
        }
        return act(api.post('/admin/users', body), '账号已创建');
      });
    }

    paint();
  };

  /* ================= 1.5 学生管理 ================= */

  ADMIN.pages.adminStudents = function (page) {
    page.className = 'page page--scroll';

    var all = (STORE.admin.users || []).filter(function (u) { return u.role === 'STUDENT'; });
    var classes = (STORE.admin.classes || []).filter(function (c) { return c.status === 'ACTIVE'; });
    var state = { cls: '', kw: '' };

    page.appendChild(ui.pageHead({
      title: '学生管理',
      right: [
        el('div', { class: 'page-meta', text: '共 ' + all.length + ' 名学生' }),
        headBtn('新建学生', function () { openCreateStudent(); })
      ]
    }));

    function uniqClasses() {
      var m = {};
      all.forEach(function (u) { if (u.className) m[u.className] = 1; });
      return Object.keys(m);
    }

    page.appendChild(statStrip([
      { label: '学生总数', value: all.length },
      { label: '覆盖班级', value: uniqClasses().length },
      { label: '正常账号', value: all.filter(function (u) { return u.status === 'ACTIVE'; }).length },
      { label: '已停用', value: all.filter(function (u) { return u.status !== 'ACTIVE'; }).length, warn: all.some(function (u) { return u.status !== 'ACTIVE'; }) }
    ]));

    var bar = el('div', { class: 'tbl-toolbar' });
    var sel = el('select', { class: 'input input--filter' });
    sel.appendChild(el('option', { attrs: { value: '' }, text: '全部班级' }));
    uniqClasses().forEach(function (name) {
      sel.appendChild(el('option', { attrs: { value: name }, text: name }));
    });
    sel.addEventListener('change', function () { state.cls = sel.value; paint(); });
    bar.appendChild(sel);

    bar.appendChild(el('input', {
      class: 'input input--search',
      attrs: { type: 'search', placeholder: '搜索学号 / 姓名', autocomplete: 'off' },
      onInput: function (e) { state.kw = e.target.value.trim(); paint(); }
    }));
    page.appendChild(bar);

    var box = el('div', { class: 'tbl-wrap' });
    page.appendChild(box);

    function rows() {
      return all.filter(function (u) {
        if (state.cls && u.className !== state.cls) return false;
        if (!state.kw) return true;
        return (u.studentNo || u.username || '').indexOf(state.kw) >= 0 || (u.realName || '').indexOf(state.kw) >= 0;
      });
    }

    function paint() {
      var list = rows();
      box.innerHTML = '';
      if (!list.length) {
        box.appendChild(ui.empty({ art: 'assets/asset-stationery.png', title: '没有匹配的学生。', note: '换个班级或关键词试试。' }));
        return;
      }
      box.appendChild(ui.table({
        rowKey: 'id',
        cols: [
          { label: '学号', width: 140, render: function (u) { return el('span', { class: 'mono', text: u.studentNo || u.username }); } },
          { label: '姓名', width: 110, key: 'realName' },
          { label: '班级', render: function (u) { return u.className || el('span', { class: 'cell-sub', text: '未分班' }); } },
          { label: '手机', width: 136, render: function (u) { return el('span', { class: 'mono cell-sub', text: u.phone || '—' }); } },
          {
            label: '状态', width: 86, render: function (u) {
              return el('span', { class: 'tag ' + (u.status === 'ACTIVE' ? 'tag--ok' : 'tag--quiet'), text: u.status === 'ACTIVE' ? '正常' : '已停用' });
            }
          },
          {
            label: '操作', width: 168, align: 'right', render: function (u) {
              var wrap = el('div', { class: 'row-acts' });
              wrap.appendChild(el('button', {
                class: 'link-btn', attrs: { type: 'button' }, text: '重置密码',
                onClick: function (e) {
                  e.stopPropagation();
                  openForm('重置密码 · ' + u.realName, [
                    { key: 'newPassword', label: '新密码', type: 'password', placeholder: '至少 6 位', hint: '重置后请当面告知本人' }
                  ], '确认重置', function (v) {
                    if ((v.newPassword || '').length < 6) throw new Error('密码至少 6 位');
                    return act(api.put('/admin/users/' + u.id + '/password', { newPassword: v.newPassword }), '密码已重置');
                  });
                }
              }));
              wrap.appendChild(el('button', {
                class: 'link-btn ' + (u.status === 'ACTIVE' ? 'link-btn--danger' : ''),
                attrs: { type: 'button' },
                text: u.status === 'ACTIVE' ? '停用' : '启用',
                onClick: function (e) {
                  e.stopPropagation();
                  act(api.put('/admin/users/' + u.id + '/status', { status: u.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE' }),
                    u.status === 'ACTIVE' ? '已停用' : '已启用');
                }
              }));
              return wrap;
            }
          }
        ],
        rows: list
      }));
    }

    function openCreateStudent() {
      openForm('新建学生', [
        { key: 'username', label: '学号', placeholder: '如 2023001005' },
        { key: 'realName', label: '姓名' },
        { key: 'classId', label: '班级', type: 'select', options: classes.map(function (c) {
          return { value: c.id, label: c.className };
        }) },
        { key: 'phone', label: '手机号', placeholder: '选填' },
        { key: 'initialPassword', label: '初始密码', placeholder: '默认 123456' }
      ], '创建', function (v) {
        if (!v.username || !v.realName) throw new Error('学号与姓名必填');
        if (!v.classId) throw new Error('必须选择班级');
        return act(api.post('/admin/users', {
          username: v.username, realName: v.realName, role: 'STUDENT',
          studentNo: v.username, classId: Number(v.classId),
          phone: v.phone, initialPassword: v.initialPassword || '123456'
        }), '学生已创建');
      });
    }

    paint();
  };

  /* ================= 1.6 教师管理 ================= */

  ADMIN.pages.adminTeachers = function (page) {
    page.className = 'page page--scroll';

    var all = (STORE.admin.users || []).filter(function (u) { return u.role === 'TEACHER'; });
    var bindings = STORE.admin.bindings || [];
    var classes = (STORE.admin.classes || []).filter(function (c) { return c.status === 'ACTIVE'; });
    var state = { kw: '' };

    /* 注意：/admin/teacher-classes 的 teacherId 已统一为 user.id（与 /admin/users 同一套主键）。
       这里仍按工号对齐绑定关系，不依赖主键语义，两种后端版本都能正常显示。 */
    function classesOf(u) {
      if (!u.teacherNo) return [];
      return bindings.filter(function (b) { return b.teacherNo === u.teacherNo; });
    }

    page.appendChild(ui.pageHead({
      title: '教师管理',
      right: [
        el('div', { class: 'page-meta', text: '共 ' + all.length + ' 名教师' }),
        headBtn('新建教师', function () { openCreateTeacher(); })
      ]
    }));

    var noClass = all.filter(function (t) { return classesOf(t).length === 0; }).length;
    page.appendChild(statStrip([
      { label: '教师总数', value: all.length },
      { label: '已带班', value: all.length - noClass },
      { label: '未带班', value: noClass, warn: noClass > 0 },
      { label: '绑定关系', value: bindings.length }
    ]));

    var bar = el('div', { class: 'tbl-toolbar' });
    bar.appendChild(el('input', {
      class: 'input input--search',
      attrs: { type: 'search', placeholder: '搜索工号 / 姓名 / 院系', autocomplete: 'off' },
      onInput: function (e) { state.kw = e.target.value.trim(); paint(); }
    }));
    page.appendChild(bar);

    var box = el('div', { class: 'tbl-wrap' });
    page.appendChild(box);

    function paint() {
      var list = all.filter(function (u) {
        if (!state.kw) return true;
        return [u.teacherNo, u.realName, u.department].some(function (x) {
          return (x || '').indexOf(state.kw) >= 0;
        });
      });
      box.innerHTML = '';
      if (!list.length) {
        box.appendChild(ui.empty({ art: 'assets/asset-stationery.png', title: '没有匹配的教师。', note: '换个关键词试试。' }));
        return;
      }
      box.appendChild(ui.table({
        rowKey: 'id',
        cols: [
          { label: '工号', width: 130, render: function (u) { return el('span', { class: 'mono', text: u.teacherNo || u.username }); } },
          { label: '姓名', width: 110, key: 'realName' },
          { label: '院系', width: 170, render: function (u) { return u.department || '—'; } },
          {
            label: '负责班级', render: function (u) {
              var bs = classesOf(u);
              if (!bs.length) return el('span', { class: 'cell-sub', text: '未绑定班级' });
              return el('span', { class: 'cell-2' }, bs.map(function (b) {
                return el('span', { class: 'chk-chip', text: b.className });
              }));
            }
          },
          { label: '手机', width: 136, render: function (u) { return el('span', { class: 'mono cell-sub', text: u.phone || '—' }); } },
          {
            label: '操作', width: 168, align: 'right', render: function (u) {
              var wrap = el('div', { class: 'row-acts' });
              wrap.appendChild(el('button', {
                class: 'link-btn', attrs: { type: 'button' }, text: '重置密码',
                onClick: function (e) {
                  e.stopPropagation();
                  openForm('重置密码 · ' + u.realName, [
                    { key: 'newPassword', label: '新密码', type: 'password', placeholder: '至少 6 位' }
                  ], '确认重置', function (v) {
                    if ((v.newPassword || '').length < 6) throw new Error('密码至少 6 位');
                    return act(api.put('/admin/users/' + u.id + '/password', { newPassword: v.newPassword }), '密码已重置');
                  });
                }
              }));
              wrap.appendChild(el('button', {
                class: 'link-btn ' + (u.status === 'ACTIVE' ? 'link-btn--danger' : ''),
                attrs: { type: 'button' },
                text: u.status === 'ACTIVE' ? '停用' : '启用',
                onClick: function (e) {
                  e.stopPropagation();
                  act(api.put('/admin/users/' + u.id + '/status', { status: u.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE' }),
                    u.status === 'ACTIVE' ? '已停用' : '已启用');
                }
              }));
              return wrap;
            }
          }
        ],
        rows: list
      }));
    }

    function openCreateTeacher() {
      openForm('新建教师', [
        { key: 'teacherNo', label: '工号', placeholder: '如 T2023005' },
        { key: 'realName', label: '姓名' },
        { key: 'department', label: '院系', placeholder: '如 计算机学院' },
        { key: 'phone', label: '手机号', placeholder: '选填' },
        { key: 'initialPassword', label: '初始密码', placeholder: '默认 123456' }
      ], '创建', function (v) {
        if (!v.teacherNo || !v.realName) throw new Error('工号与姓名必填');
        return act(api.post('/admin/users', {
          username: v.teacherNo, realName: v.realName, role: 'TEACHER',
          teacherNo: v.teacherNo, department: v.department,
          phone: v.phone, initialPassword: v.initialPassword || '123456'
        }), '教师已创建');
      });
    }

    paint();
  };

  /** 改派班级的辅导员：一个班级只能有一个，所以先解绑旧的再绑新的 */
  function openAssignTeacher(cls) {
    var teachers = (STORE.admin.users || []).filter(function (u) {
      return u.role === 'TEACHER' && u.status === 'ACTIVE';
    });
    var bindings = STORE.admin.bindings || [];
    var current = bindings.filter(function (b) { return b.classId === cls.id; })[0];

    openForm('改派辅导员 · ' + cls.className, [
      {
        key: 'teacherId', label: '负责教师', type: 'select',
        hint: current ? '当前辅导员：' + current.teacherName + '，改派会先解绑' : '该班级还没有辅导员',
        options: teachers.map(function (t) {
          return { value: t.id, label: t.realName + '（' + (t.teacherNo || t.username) + '）' };
        })
      }
    ], '确认改派', function (v) {
      if (!v.teacherId) throw new Error('请选择教师');
      // 走原子的改派接口：同一个事务里查旧绑定并换成新老师（选原辅导员时无操作返回），
      // 不再「先 DELETE 再 POST」—— 后一步失败会让整个班没有辅导员、学生全提不了假。
      // teacherId 统一是 user.id（与 /admin/users、/admin/teacher-classes 一致）。
      return act(api.post('/admin/classes/' + cls.id + '/counselor', {
        teacherId: Number(v.teacherId)
      }), '已改派');
    });
  }

  /* ================= 2. 班级 ================= */

  ADMIN.pages.adminClasses = function (page) {
    page.className = 'page page--scroll';
    var all = (STORE.admin && STORE.admin.classes) || [];

    page.appendChild(ui.pageHead({
      title: '班级',
      right: [
        el('div', { class: 'page-meta', text: '共 ' + all.length + ' 个' }),
        headBtn('新建班级', function () {
          openForm('新建班级', [
            { key: 'className', label: '班级名称', placeholder: '如 计算机科学与技术3班' },
            { key: 'classCode', label: '班级编码', placeholder: '如 CS2303，唯一' },
            { key: 'major', label: '专业', placeholder: '选填' },
            { key: 'grade', label: '年级', placeholder: '如 2023' }
          ], '创建', function (v) {
            if (!v.className || !v.classCode) throw new Error('名称与编码必填');
            return act(api.post('/admin/classes', v), '班级已创建');
          });
        })
      ]
    }));

    var box = el('div', { class: 'tbl-wrap' });
    page.appendChild(box);

    if (!all.length) {
      box.appendChild(ui.empty({ title: '还没有班级。', note: '先建班级，再给学生开户并绑定辅导员。' }));
      return;
    }

    box.appendChild(ui.table({
      rowKey: 'id',
      cols: [
        { label: '班级', render: function (c) { return c.className; } },
        { label: '编码', width: 110, render: function (c) { return el('span', { class: 'mono', text: c.classCode }); } },
        { label: '专业', width: 160, render: function (c) { return c.major || '—'; } },
        { label: '年级', width: 80, render: function (c) { return c.grade || '—'; } },
        {
          label: '学生数', width: 90, align: 'right', render: function (c) {
            return el('span', { class: 'mono', text: String(c.studentCount) });
          }
        },
        {
          label: '辅导员', width: 150, render: function (c) {
            return c.teacherName ? c.teacherName : el('span', { class: 'cell-sub', text: '未绑定' });
          }
        },
        {
          label: '状态', width: 80, render: function (c) {
            return el('span', {
              class: 'tag ' + (c.status === 'ACTIVE' ? 'tag--ok' : 'tag--quiet'),
              text: c.status === 'ACTIVE' ? '启用' : '停用'
            });
          }
        },
        {
          label: '操作', width: 176, align: 'right', render: function (c) {
            var wrap = el('div', { class: 'row-acts' });
            wrap.appendChild(el('button', {
              class: 'link-btn', attrs: { type: 'button' }, text: '改派辅导员',
              onClick: function (e) {
                e.stopPropagation();
                openAssignTeacher(c);
              }
            }));
            wrap.appendChild(el('button', {
              class: 'link-btn link-btn--danger', attrs: { type: 'button' }, text: '停用',
              onClick: function (e) {
                e.stopPropagation();
                if (!confirm('停用后该班级不再出现在开户列表里。班上有学生时会被拒绝。确认停用？')) return;
                act(api.del('/admin/classes/' + c.id), '已停用');
              }
            }));
            return wrap;
          }
        }
      ],
      rows: all
    }));
  };

  /* ================= 3. 辅导员绑定 ================= */

  ADMIN.pages.adminBindings = function (page) {
    page.className = 'page page--scroll';
    var all = (STORE.admin && STORE.admin.bindings) || [];
    var classes = (STORE.admin && STORE.admin.classes) || [];
    var teachers = ((STORE.admin && STORE.admin.users) || []).filter(function (u) { return u.role === 'TEACHER'; });
    var unbound = classes.filter(function (c) {
      return !all.some(function (b) { return b.classId === c.id; });
    });

    page.appendChild(ui.pageHead({
      title: '辅导员绑定',
      right: [
        el('div', { class: 'page-meta', text: all.length + ' 条绑定 · ' + unbound.length + ' 个班级未绑定' }),
        headBtn('新增绑定', function () {
          if (!unbound.length) { toast('所有班级都已绑定辅导员'); return; }
          openForm('绑定辅导员', [
            { key: 'teacherId', label: '教师', type: 'select', options: teachers.map(function (t) {
              return { value: t.id, label: t.realName + '（' + (t.teacherNo || t.username) + '）' };
            }) },
            { key: 'classId', label: '班级', type: 'select', options: unbound.map(function (c) {
              return { value: c.id, label: c.className };
            }) },
          ], '绑定', function (v) {
            if (!v.teacherId || !v.classId) throw new Error('教师与班级都要选');
            return act(api.post('/admin/teacher-classes', {
              teacherId: Number(v.teacherId), classId: Number(v.classId)
            }), '已绑定');
          });
        })
      ]
    }));

    var box = el('div', { class: 'tbl-wrap' });
    page.appendChild(box);

    if (!all.length) {
      box.appendChild(ui.empty({
        title: '还没有绑定关系。',
        note: '班级没有辅导员时，该班学生提交请假会被直接拒绝（42204）。'
      }));
      return;
    }

    box.appendChild(ui.table({
      rowKey: 'id',
      cols: [
        { label: '教师', render: function (b) { return b.teacherName; } },
        { label: '工号', width: 120, render: function (b) { return el('span', { class: 'mono', text: b.teacherNo || '—' }); } },
        { label: '负责班级', render: function (b) { return b.className; } },
        {
          label: '绑定时间', width: 150, render: function (b) {
            return el('span', { class: 'mono cell-sub', text: b.createdAt || '—' });
          }
        },
        {
          label: '操作', width: 100, align: 'right', render: function (b) {
            return el('button', {
              class: 'link-btn link-btn--danger', attrs: { type: 'button' }, text: '解绑',
              onClick: function (e) {
                e.stopPropagation();
                if (!confirm('解绑后 ' + b.className + ' 的学生将无法提交申请，确认？')) return;
                act(api.del('/admin/teacher-classes/' + b.id), '已解绑');
              }
            });
          }
        }
      ],
      rows: all
    }));
  };

  /* ================= 3.5 请假规则 ================= */

  ADMIN.pages.adminRules = function (page) {
    page.className = 'page page--scroll';

    var configs = (STORE.admin && STORE.admin.configs) || [];

    page.appendChild(ui.pageHead({
      title: '请假规则',
      right: [el('div', { class: 'page-meta', text: '改完立即生效 · 数值写错会影响销假判定' })]
    }));

    /* 按用途分组：销假判定相关的参数单独一组，避免和演示开关混在一起 */
    var GROUPS = [
      {
        title: '定位与销假',
        desc: '离校请假销假时会用校区坐标 + 半径判定是否在校外，改错会导致销假一律失败。',
        keys: ['CAMPUS_CENTER_LAT', 'CAMPUS_CENTER_LNG', 'OFF_CAMPUS_CHECK_RADIUS_M']
      },
      {
        title: '提醒与超时',
        desc: '控制请假开始前的提醒时机、逾期判定的宽限窗口。',
        keys: ['START_REMINDER_WINDOW_MINUTES', 'OVERDUE_GRACE_MINUTES', 'EXTENSION_MAX_COUNT']
      },
      {
        title: '演示开关',
        desc: '仅供答辩演示使用，正式使用请保持关闭。',
        keys: ['MOCK_LOCATION']
      }
    ];

    var used = {};
    GROUPS.forEach(function (g) { g.keys.forEach(function (k) { used[k] = 1; }); });
    var rest = configs.filter(function (c) { return !used[c.key]; });
    if (rest.length) {
      GROUPS.push({ title: '其他', desc: '未归类的配置项。', keys: rest.map(function (c) { return c.key; }) });
    }

    var byKey = {};
    configs.forEach(function (c) { byKey[c.key] = c; });

    GROUPS.forEach(function (g) {
      var items = g.keys.map(function (k) { return byKey[k]; }).filter(Boolean);
      if (!items.length) return;

      var card = el('div', { class: 'wb-card ah-rule-card' }, [
        el('div', { class: 'wb-card-head' }, [
          el('span', { class: 'wb-card-title', text: g.title })
        ]),
        el('div', { class: 'ah-rule-desc', text: g.desc })
      ]);

      items.forEach(function (c) {
        var input = el('input', {
          class: 'input input--inline',
          attrs: { value: c.value, autocomplete: 'off' }
        });
        var save = function () {
          var v = (input.value || '').trim();
          if (v === c.value) return;
          input.classList.add('is-saving');
          api.put('/admin/configs/' + encodeURIComponent(c.key), { configValue: v })
            .then(function () {
              input.classList.remove('is-saving');
              input.classList.add('is-saved');
              c.value = v;
              setTimeout(function () { input.classList.remove('is-saved'); }, 900);
            })
            .catch(function (e) {
              input.classList.remove('is-saving');
              input.classList.add('is-err');
              alert('保存失败：' + (e.message || ''));
              input.value = c.value;
              setTimeout(function () { input.classList.remove('is-err'); }, 900);
            });
        };
        input.addEventListener('blur', save);
        input.addEventListener('keydown', function (e) {
          if (e.key === 'Enter') { e.preventDefault(); input.blur(); }
        });

        card.appendChild(el('div', { class: 'ah-rule-row' }, [
          el('div', { class: 'ah-rule-key' }, [
            el('span', { class: 'mono cfg-key', text: c.key }),
            el('span', { class: 'ah-rule-label', text: c.description || '' })
          ]),
          input
        ]));
      });

      page.appendChild(card);
    });

    if (!configs.length) {
      page.appendChild(el('div', { class: 'wb-card' }, [
        ui.empty({ art: 'assets/asset-stationery.png', title: '没有配置项。', note: '检查 system_config 表是否已初始化。' })
      ]));
    }
  };

  /* ================= 4. 系统配置 ================= */

  ADMIN.pages.adminConfigs = function (page) {
    page.className = 'page page--scroll';
    var all = (STORE.admin && STORE.admin.configs) || [];

    page.appendChild(ui.pageHead({
      title: '系统配置',
      right: [
        el('div', { class: 'page-meta', text: '改完立即生效 · 数值型配置写错会直接影响销假判定' })
      ]
    }));

    var box = el('div', { class: 'tbl-wrap' });
    page.appendChild(box);

    if (!all.length) {
      box.appendChild(ui.empty({ title: '没有配置项。', note: '检查 system_config 表是否已初始化。' }));
      return;
    }

    box.appendChild(ui.table({
      rowKey: 'key',
      cols: [
        { label: '配置项', width: 296, render: function (c) { return el('span', { class: 'mono cfg-key', text: c.key }); } },
        { label: '说明', render: function (c) { return c.description || '—'; } },
        { label: '类型', width: 104, render: function (c) { return c.type || '—'; } },
        {
          label: '值', width: 200, render: function (c) {
            var input = el('input', {
              class: 'input input--inline',
              attrs: { value: c.value, autocomplete: 'off' },
              dataset: { key: c.key }
            });
            var save = function () {
              var v = (input.value || '').trim();
              if (v === c.value) return;
              input.classList.add('is-saving');
              api.put('/admin/configs/' + encodeURIComponent(c.key), { configValue: v })
                .then(function () {
                  input.classList.remove('is-saving');
                  input.classList.add('is-saved');
                  c.value = v;
                  setTimeout(function () { input.classList.remove('is-saved'); }, 900);
                })
                .catch(function (e) {
                  input.classList.remove('is-saving');
                  input.classList.add('is-err');
                  alert('保存失败：' + (e.message || ''));
                  input.value = c.value;
                  setTimeout(function () { input.classList.remove('is-err'); }, 900);
                });
            };
            input.addEventListener('blur', save);
            input.addEventListener('keydown', function (e) {
              if (e.key === 'Enter') { e.preventDefault(); input.blur(); }
            });
            return input;
          }
        },
        {
          label: '更新时间', width: 140, render: function (c) {
            return el('span', { class: 'mono cell-sub', text: c.updatedAt || '—' });
          }
        }
      ],
      rows: all
    }));
  };

  /* ================= 1.6 微信解绑申诉 ================= */

  /**
   * 换微信申诉审核（03_API §7.5）。
   *
   * 背景：微信与学号 1:1 绑定，学生换微信后旧微信失效、新微信进不来（学号已被占）。
   * 允许"学号+密码就能覆盖旧绑定"等于谁拿到密码谁就能踢人，所以改成申诉 + 人工审核。
   * 通过 = 同一事务里删旧绑 + 建新绑，学生下次进小程序直接进首页。
   */
  ADMIN.pages.adminWxAppeals = function (page) {
    page.className = 'page page--scroll';
    var all = (window.STORE.admin && window.STORE.admin.wxAppeals) || [];
    var state = { status: 'PENDING' };

    page.appendChild(ui.pageHead({
      title: '微信申诉',
      right: [el('div', { class: 'page-meta', text: '共 ' + all.length + ' 条' })]
    }));

    page.appendChild(statStrip([
      { label: '待审核', value: all.filter(function (r) { return r.status === 'PENDING'; }).length, warn: true },
      { label: '已通过', value: all.filter(function (r) { return r.status === 'APPROVED'; }).length },
      { label: '已驳回', value: all.filter(function (r) { return r.status === 'REJECTED'; }).length }
    ]));

    var bar = el('div', { class: 'tbl-toolbar' });
    var seg = el('div', { class: 'seg' });
    [
      { key: 'PENDING', label: '待审核' },
      { key: 'APPROVED', label: '已通过' },
      { key: 'REJECTED', label: '已驳回' },
      { key: '', label: '全部' }
    ].forEach(function (f) {
      seg.appendChild(el('button', {
        class: 'seg-item' + (f.key === state.status ? ' is-on' : ''),
        attrs: { type: 'button' },
        dataset: { key: f.key },
        text: f.label,
        onClick: function (e) {
          state.status = f.key;
          Array.prototype.forEach.call(seg.children, function (n) {
            n.classList.toggle('is-on', n.dataset.key === f.key);
          });
          paint();
        }
      }));
    });
    bar.appendChild(seg);
    bar.appendChild(el('span', {
      class: 'page-meta',
      text: '通过即改绑：旧微信立即失效，学生用新微信进入直接到首页'
    }));
    page.appendChild(bar);

    var box = el('div', { class: 'tbl-wrap' });
    page.appendChild(box);

    function paint() {
      var rows = all.filter(function (r) {
        return !state.status || r.status === state.status;
      });
      box.innerHTML = '';
      if (!rows.length) {
        box.appendChild(ui.empty({
          title: '没有待审核的申诉。',
          note: '学生换微信后会在小程序登录页提交申诉，这里会实时出现。'
        }));
        return;
      }
      box.appendChild(ui.table({
        rowKey: 'id',
        cols: [
          { label: '提交时间', width: 118, render: function (r) { return el('span', { class: 'mono', text: r.createdAt }); } },
          { label: '学号', width: 116, render: function (r) { return el('span', { class: 'mono', text: r.studentNo || '—' }); } },
          { label: '姓名', width: 84, key: 'realName' },
          { label: '班级', width: 160, render: function (r) { return r.className || '—'; } },
          { label: '说明', render: function (r) { return r.reason || '—'; } },
          {
            label: '状态', width: 84, render: function (r) {
              var cls = r.status === 'APPROVED' ? 'tag--ok' : (r.status === 'REJECTED' ? 'tag--quiet' : 'tag');
              var txt = r.status === 'PENDING' ? '待审核' : (r.status === 'APPROVED' ? '已通过' : '已驳回');
              return el('span', { class: 'tag ' + cls, text: txt });
            }
          },
          {
            label: '操作', width: 170, align: 'right', render: function (r) {
              var wrap = el('div', { class: 'row-acts' });
              if (r.status !== 'PENDING') {
                wrap.appendChild(el('span', { class: 'page-meta', text: r.reviewNote || '—' }));
                return wrap;
              }
              wrap.appendChild(el('button', {
                class: 'link-btn', attrs: { type: 'button' }, text: '通过并改绑',
                onClick: function (e) { e.stopPropagation(); approve(r); }
              }));
              wrap.appendChild(el('button', {
                class: 'link-btn link-btn--danger', attrs: { type: 'button' }, text: '驳回',
                onClick: function (e) { e.stopPropagation(); reject(r); }
              }));
              return wrap;
            }
          }
        ],
        rows: rows
      }));
    }

    function approve(r) {
      var ok = window.confirm(
        '确认通过？\n\n' + (r.realName || '') + '（' + (r.studentNo || '') + '）将改绑到申诉时使用的新微信，\n' +
        '旧微信立即无法再登录小程序。'
      );
      if (!ok) return;
      act(api.post('/admin/wx-appeals/' + r.id + '/approve', {}), '已通过，学号已改绑到新微信');
    }

    function reject(r) {
      openForm('驳回申诉 · ' + (r.realName || ''), [
        { key: 'note', label: '驳回理由', placeholder: '如：无法确认本人身份，请到辅导员处核实' }
      ], '确认驳回', function (v) {
        return act(api.post('/admin/wx-appeals/' + r.id + '/reject', { note: v.note }), '已驳回');
      });
    }

    paint();
  };

  /* ================= 4. 请假类型管理（V1.4） ================= */

  /** 管理员统一维护请假类型：新增 / 改名 / 启停 / 删除（被申请引用过的不能删）。 */
  ADMIN.pages.adminLeaveTypes = function (page) {
    page.className = 'page page--scroll';
    var all = (window.STORE.admin && window.STORE.admin.leaveTypes) || [];
    var activeCount = all.filter(function (t) { return t.status === 'ACTIVE'; }).length;

    page.appendChild(ui.pageHead({
      title: '请假类型',
      right: [
        el('div', { class: 'page-meta', text: '共 ' + all.length + ' 个 · 可用 ' + activeCount + ' 个' }),
        headBtn('新增类型', function () {
          openForm('新增请假类型', [
            { key: 'name', label: '类型名称', placeholder: '如 病假 / 丧假，最多 20 字' }
          ], '创建', function (v) {
            if (!v.name || !v.name.trim()) throw new Error('请填写类型名称');
            return act(api.post('/admin/leave-types', { name: v.name.trim() }), '类型已创建');
          });
        })
      ]
    }));

    var box = el('div', { class: 'tbl-wrap' });
    page.appendChild(box);

    if (!all.length) {
      box.appendChild(ui.empty({ title: '还没有请假类型。', note: '至少需要一个可用的请假类型，学生才能提交申请。' }));
      return;
    }

    box.appendChild(ui.table({
      rowKey: 'id',
      cols: [
        { label: '名称', render: function (t) { return t.name; } },
        { label: '编码', width: 110, render: function (t) { return el('span', { class: 'mono', text: t.code }); } },
        {
          label: '使用次数', width: 100, align: 'right', render: function (t) {
            return el('span', { class: 'mono', text: String(t.usageCount) });
          }
        },
        {
          label: '状态', width: 90, render: function (t) {
            return el('span', {
              class: 'tag ' + (t.status === 'ACTIVE' ? 'tag--ok' : 'tag--quiet'),
              text: t.status === 'ACTIVE' ? '启用' : '停用'
            });
          }
        },
        {
          label: '操作', width: 190, align: 'right', render: function (t) {
            var wrap = el('div', { class: 'row-acts' });
            wrap.appendChild(el('button', {
              class: 'link-btn', attrs: { type: 'button' }, text: '改名',
              onClick: function (e) {
                e.stopPropagation();
                openForm('改名 · ' + t.name, [
                  { key: 'name', label: '类型名称', placeholder: '最多 20 字', value: t.name }
                ], '保存', function (v) {
                  if (!v.name || !v.name.trim()) throw new Error('请填写类型名称');
                  return act(api.put('/admin/leave-types/' + t.id, { name: v.name.trim() }), '已保存');
                });
              }
            }));
            wrap.appendChild(el('button', {
              class: 'link-btn' + (t.status === 'ACTIVE' ? ' link-btn--danger' : ''),
              attrs: { type: 'button' },
              text: t.status === 'ACTIVE' ? '停用' : '启用',
              onClick: function (e) {
                e.stopPropagation();
                var next = t.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE';
                if (next === 'DISABLED' && !confirm('停用后学生端不再显示「' + t.name + '」，历史申请仍可正常查看。确认停用？')) return;
                act(api.put('/admin/leave-types/' + t.id + '/status', { status: next }), next === 'ACTIVE' ? '已启用' : '已停用');
              }
            }));
            wrap.appendChild(el('button', {
              class: 'link-btn link-btn--danger', attrs: { type: 'button' }, text: '删除',
              onClick: function (e) {
                e.stopPropagation();
                if (!confirm('删除后不可恢复；已被申请使用过的类型不能删除（只能停用）。确认删除「' + t.name + '」？')) return;
                act(api.del('/admin/leave-types/' + t.id), '已删除');
              }
            }));
            return wrap;
          }
        }
      ],
      rows: all
    }));
  };
})();
