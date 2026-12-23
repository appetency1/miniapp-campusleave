/* ============================================================
   login.js —— 登录屏（深绿版画 × 纸面单据）
   ------------------------------------------------------------
   布局：左插画（深绿底 + 奶油色校园线稿） / 右表单（纸底）。
   行为与旧版一致：
     - POST /auth/login 拿 JWT → loadStore() 拉齐后台数据 → enterApp()
     - 学生学号（2023001001）提示改用小程序，不登录
     - 演示账号一键填入（T2023001 / 123456）
     - 成功后标题右侧盖「准」章，停 520ms 让章落稳再进工作台
   新增：密码显隐切换、逐字段错误态（下划线变红）、按钮 loading 态。
   ============================================================ */
(function () {
  var ADMIN = window.ADMIN;
  var ui = ADMIN.ui;
  var el = ui.el;

  var DEMO = { no: 'T2023001', pwd: '123456' };
  var STUDENT_NO = '2023001001';
  var IDLE = '账号由学校统一发放，忘记密码请联系管理员';

  var ICON_MARK = '<svg viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round" stroke-linejoin="round">'
    + '<path d="M8 13.8V7"/>'
    + '<path d="M8 7.2c0-2.7 1.9-4.7 4.6-4.9-.2 2.9-1.9 4.7-4.6 4.9z"/>'
    + '<path d="M8 9.8C5.6 9.6 4.1 8.1 3.7 5.4c2.5.2 4 1.7 4.3 4.4z"/>'
    + '</svg>';
  var ICON_EYE = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">'
    + '<path d="M2.6 12s3.4-6.4 9.4-6.4S21.4 12 21.4 12s-3.4 6.4-9.4 6.4S2.6 12 2.6 12z"/>'
    + '<circle cx="12" cy="12" r="2.6"/>'
    + '</svg>';
  var ICON_EYE_OFF = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">'
    + '<path d="M2.6 12s3.4-6.4 9.4-6.4S21.4 12 21.4 12s-3.4 6.4-9.4 6.4S2.6 12 2.6 12z"/>'
    + '<circle cx="12" cy="12" r="2.6"/>'
    + '<path d="M4 4l16 16"/>'
    + '</svg>';

  ADMIN.pages.login = function (page) {
    if (page && page.parentNode) page.remove();

    var root = document.getElementById('login-root');
    if (!root) return;
    root.innerHTML = '';

    /* ---------------- 控件 ---------------- */
    var noInput = el('input', {
      id: 'lg-acc',
      name: 'acc',
      class: 'lg-input lg-input--mono',
      type: 'text',
      placeholder: '如 T2023001',
      autocomplete: 'username',
      spellcheck: 'false'
    });
    var pwdInput = el('input', {
      id: 'lg-pwd',
      name: 'pwd',
      class: 'lg-input',
      type: 'password',
      placeholder: '请输入密码',
      autocomplete: 'current-password'
    });

    var eyeShow = el('span', { class: 'lg-eye__show', html: ICON_EYE });
    var eyeHide = el('span', { class: 'lg-eye__hide', html: ICON_EYE_OFF });
    var eye = el('button', {
      class: 'lg-eye',
      type: 'button',
      'aria-label': '显示密码',
      'aria-pressed': 'false'
    }, [eyeShow, eyeHide]);

    var fieldAcc = el('div', { class: 'lg-field' }, [
      el('label', { text: '工号', attrs: { for: 'lg-acc' } }),
      el('div', { class: 'lg-field__box' }, [noInput]),
      el('i', { class: 'lg-field__bar', 'aria-hidden': 'true' })
    ]);
    var fieldPwd = el('div', { class: 'lg-field' }, [
      el('label', { text: '密码', attrs: { for: 'lg-pwd' } }),
      el('div', { class: 'lg-field__box' }, [pwdInput, eye]),
      el('i', { class: 'lg-field__bar', 'aria-hidden': 'true' })
    ]);

    var submitSpin = el('span', { class: 'lg-submit__spin', 'aria-hidden': 'true' });
    var submitText = el('span', { class: 'lg-submit__text', text: '登 录' });
    var submitArrow = el('span', { class: 'lg-submit__arrow', text: '→', 'aria-hidden': 'true' });
    var submit = el('button', { class: 'lg-submit', type: 'submit' }, [submitSpin, submitText, submitArrow]);

    var demoLink = el('button', { class: 'lg-demo', type: 'button', text: '填入演示账号' });
    var secureNote = el('span', { class: 'lg-secure', text: 'JWT 鉴权 · 仅限教职工' });

    var hint = el('p', {
      id: 'lg-hint',
      class: 'lg-hint',
      text: IDLE,
      role: 'status',
      'aria-live': 'polite'
    });

    var seal = el('span', { class: 'lg-seal', text: '准', 'aria-hidden': 'true' });

    /* ---------------- 小工具 ---------------- */
    function say(text, kind) {
      hint.textContent = text;
      hint.className = 'lg-hint' + (kind ? ' is-' + kind : '');
    }
    function clearErrors() {
      fieldAcc.classList.remove('is-error');
      fieldPwd.classList.remove('is-error');
    }
    var busy = false;
    function setBusy(on, text) {
      busy = on;
      submit.disabled = on;
      submit.classList.toggle('is-loading', on);
      if (on) submit.setAttribute('aria-busy', 'true');
      else submit.removeAttribute('aria-busy');
      submitText.textContent = text || (on ? '正在登录…' : '登 录');
    }

    /* ---------------- 交互 ---------------- */
    demoLink.addEventListener('click', function () {
      noInput.value = DEMO.no;
      pwdInput.value = DEMO.pwd;
      clearErrors();
      say(IDLE, '');
      seal.classList.remove('is-on');
      noInput.focus();
    });

    eye.addEventListener('click', function () {
      var show = pwdInput.type === 'password';
      pwdInput.type = show ? 'text' : 'password';
      eye.classList.toggle('is-on', show);
      eye.setAttribute('aria-label', show ? '隐藏密码' : '显示密码');
      eye.setAttribute('aria-pressed', show ? 'true' : 'false');
      pwdInput.focus();
    });

    noInput.addEventListener('keydown', function (e) {
      if (e.key === 'Enter') { e.preventDefault(); pwdInput.focus(); }
    });

    [noInput, pwdInput].forEach(function (input) {
      input.addEventListener('input', function () {
        clearErrors();
        if (hint.className.indexOf('is-') > -1) {
          say(IDLE, '');
          seal.classList.remove('is-on');
        }
      });
    });

    var form = el('form', { class: 'lg-form', novalidate: 'novalidate' }, [
      fieldAcc,
      fieldPwd,
      submit,
      el('div', { class: 'lg-row2' }, [demoLink, secureNote]),
      hint
    ]);

    form.addEventListener('submit', function (e) {
      e.preventDefault();
      if (busy) return;

      var no = noInput.value.trim();
      var pw = pwdInput.value;

      if (!no) {
        fieldAcc.classList.add('is-error');
        say('请输入工号', 'error');
        noInput.focus();
        return;
      }
      if (!pw) {
        fieldPwd.classList.add('is-error');
        say('请输入密码', 'error');
        pwdInput.focus();
        return;
      }
      if (no === STUDENT_NO) {
        say('学生请使用微信小程序端登录，Web 后台仅限教师与管理员。', 'warn');
        return;
      }

      setBusy(true, '正在登录…');
      seal.classList.remove('is-on');

      ADMIN.api.login(no, pw)
        .then(function () {
          return ADMIN.api.loadStore();
        })
        .then(function () {
          // 盖章 → 停一息 → 进工作台（章落稳了再翻页）
          setBusy(true, '验证通过');
          seal.classList.add('is-on');
          say('验证通过，正在进入工作台…', 'ok');
          setTimeout(function () {
            setBusy(false, null);
            ADMIN.shell.enterApp();
          }, 520);
        })
        .catch(function (err) {
          setBusy(false, null);
          fieldAcc.classList.add('is-error');
          fieldPwd.classList.add('is-error');
          say((err && err.message) || '登录失败，请稍后重试', 'error');
        });
    });

    /* ---------------- 版式 ---------------- */
    var brand = el('div', { class: 'lg-brand' }, [
      el('span', { class: 'lg-brand__mark', html: ICON_MARK }),
      el('span', { class: 'lg-brand__name', text: '校园请假' }),
      el('span', { class: 'lg-brand__en', text: 'Campus Leave' })
    ]);

    var art = el('section', { class: 'lg-art', 'aria-hidden': 'true' }, [
      brand,
      el('div', { class: 'lg-art__body' }, [
        el('div', { class: 'lg-kicker', text: '教师与管理员工作台' }),
        el('h2', { class: 'lg-statement' }, ['每一次出发与归来，', el('br'), '都被认真对待。']),
        el('p', { class: 'lg-desc', text: '请假申请、续假审批、销假核验与记录归档，都在同一条时间线上。' })
      ]),
      el('div', { class: 'lg-art__foot' }, [
        el('img', { class: 'lg-art__campus', src: 'assets/login-campus-light.png', alt: '' }),
        el('div', { class: 'lg-meta' }, [
          el('span', { text: 'EST. 2026' }),
          el('span', { text: 'CAMPUS LEAVE · FACULTY & ADMIN' })
        ])
      ])
    ]);

    var mobileBrand = el('div', { class: 'lg-mbrand' }, [
      el('span', { class: 'lg-mbrand__mark', html: ICON_MARK }),
      el('span', { text: '校园请假' })
    ]);

    var focusTitle = el('div', {}, [
      el('div', { class: 'lg-eyebrow', text: 'SIGN IN' }),
      el('h1', { class: 'lg-title', text: '欢迎回来' }),
      el('p', { class: 'lg-sub', text: '请使用学校发放的工号登录' })
    ]);

    var panel = el('section', { class: 'lg-panel' }, [
      el('div', { class: 'lg-panel__inner' }, [
        mobileBrand,
        el('header', { class: 'lg-top' }, [
          el('span', { class: 'lg-role' }, [el('i', { class: 'lg-role__dot' }), '教师 · 管理员']),
          el('span', { class: 'lg-top__ver', text: 'v1.0 · 2026' })
        ]),
        el('div', { class: 'lg-main' }, [
          el('div', { class: 'lg-title-row' }, [focusTitle, seal]),
          form
        ]),
        el('footer', { class: 'lg-foot' }, [
          el('span', { text: '学生请使用微信小程序端' }),
          el('span', { class: 'lg-foot__meta', text: '校园请假 · 后台' })
        ])
      ])
    ]);

    root.appendChild(el('div', { class: 'lg' }, [art, panel]));

    setTimeout(function () { noInput.focus(); }, 80);
  };
})();
