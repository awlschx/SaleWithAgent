/* 管理员控制台入口：独立管理员账号登录、角色权限导航与全局提示。 */
(function () {
  const { createApp } = Vue;
  const PAGE_COMPONENTS = {
    dashboard: 'AdminDashboard',
    business: 'AdminBusiness',
    alerts: 'AdminAlerts',
    failures: 'AdminFailures',
    activities: 'AdminActivities',
    reconcile: 'AdminReconcile',
    orders: 'AdminOrders',
    products: 'AdminProducts',
    coupons: 'AdminCoupons',
    banners: 'AdminBanners',
    aftersales: 'AdminAfterSales',
    'admin-users': 'AdminUsers',
  };
  const NAV_ITEMS = [
    { group: '工作台', key: 'dashboard', label: '运行概览', perm: 'dashboard.view' },
    { group: '工作台', key: 'business', label: '经营看板', perm: 'dashboard.view' },
    { group: '商城运营', key: 'products', label: '商品管理', perm: 'products.view' },
    { group: '商城运营', key: 'orders', label: '订单管理', perm: 'orders.view' },
    { group: '商城运营', key: 'aftersales', label: '售后审核', perm: 'aftersales.view' },
    { group: '商城运营', key: 'coupons', label: '优惠券管理', perm: 'coupons.view' },
    { group: '商城运营', key: 'banners', label: '轮播图管理', perm: 'banners.view' },
    { group: '商城运营', key: 'activities', label: '秒杀活动', perm: 'activities.view' },
    { group: '系统管理', key: 'reconcile', label: '对账差异', perm: 'reconcile.view' },
    { group: '系统管理', key: 'alerts', label: '告警历史', perm: 'dashboard.view' },
    { group: '系统管理', key: 'failures', label: '故障恢复', perm: 'dashboard.view' },
    { group: '系统管理', key: 'admin-users', label: '管理员账号', perm: 'admin.users.manage' },
  ];
  /* 与后端 AdminPermissionChecker 保持一致的前端权限矩阵（仅用于导航/按钮显隐，最终以后端校验为准） */
  const ROLE_PERMS = {
    SUPER_ADMIN: ['*'],
    OPERATOR: [
      'dashboard.view', 'alerts.manage', 'activities.view', 'activities.manage', 'reconcile.view', 'reconcile.manage',
      'orders.view', 'orders.manage', 'products.view', 'products.manage', 'coupons.view', 'coupons.manage',
      'banners.view', 'banners.manage', 'aftersales.view',
    ],
    AFTER_SALE_REVIEWER: ['dashboard.view', 'orders.view', 'aftersales.view', 'aftersales.review'],
    MONITOR_VIEWER: [
      'dashboard.view', 'activities.view', 'reconcile.view', 'orders.view', 'products.view',
      'coupons.view', 'banners.view', 'aftersales.view',
    ],
  };
  const ROLE_LABELS = {
    SUPER_ADMIN: '超级管理员',
    OPERATOR: '运营',
    AFTER_SALE_REVIEWER: '售后审核',
    MONITOR_VIEWER: '只读监控',
  };

  const app = createApp({
    data: () => ({
      page: 'dashboard',
      adminJwt: AdminAPI.getAdminJwt(),
      adminInfo: AdminAPI.getAdminInfo(),
      reloadKey: 0,
      checking: !!AdminAPI.getAdminJwt(),
      toastMsg: '',
      drawer: false, finder: false, reveal: false,
      loginUsername: '',
      loginPassword: '',
      loggingIn: false,
      loginError: '',
    }),
    computed: {
      allowedNav() {
        return NAV_ITEMS.filter(item => this.can(item.perm));
      },
      groups() {
        const names = [...new Set(this.allowedNav.map(item => item.group))];
        return names.map(name => ({ name, items: this.allowedNav.filter(n => n.group === name) }));
      },
      current() { return this.allowedNav.find(item => item.key === this.page) || this.allowedNav[0]; },
      pageComponent() { return this.current && PAGE_COMPONENTS[this.current.key]; },
      loggedIn() { return !!this.adminJwt; },
      adminDisplay() {
        const info = this.adminInfo || {};
        return info.nickname || info.username || '管理员';
      },
      adminRole() {
        return (this.adminInfo && this.adminInfo.role) || '';
      },
      adminRoleLabel() {
        return ROLE_LABELS[this.adminRole] || this.adminRole || '未知角色';
      },
    },
    watch: {
      current: {
        immediate: true,
        handler(item) { document.title = (item?.label || '管理员登录') + ' · 深星空管理中心'; },
      },
    },
    async mounted() {
      this.syncHash();
      window.addEventListener('hashchange', this.syncHash);
      window.addEventListener('keydown', this.onKey);
      this.onVisibility = () => { if (!document.hidden) this.syncSession(); };
      document.addEventListener('visibilitychange', this.onVisibility);
      if (this.adminJwt) await this.verifySession();
    },
    beforeUnmount() {
      window.removeEventListener('hashchange', this.syncHash);
      window.removeEventListener('keydown', this.onKey);
      document.removeEventListener('visibilitychange', this.onVisibility);
      clearTimeout(this.toastTimer);
    },
    methods: {
      can(perm) {
        if (!this.adminJwt) return false;
        const perms = ROLE_PERMS[this.adminRole] || [];
        return perms.includes('*') || perms.includes(perm);
      },
      onKey(e) {
        if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k' && this.loggedIn &&
            !this.checking && !this.loginError && !document.querySelector('.admin-mask')) {
          e.preventDefault();
          this.finder = true;
        }
      },
      syncHash() {
        if (!this.allowedNav.length) {
          this.drawer = this.finder = false;
          return;
        }
        const allowed = this.allowedNav.map(item => item.key);
        const raw = (location.hash || '#dashboard').slice(1);
        const next = allowed.includes(raw) ? raw : (allowed[0] || 'dashboard');
        if (this.page !== next) {
          this.drawer = this.finder = false;
          this.page = next;
          window.scrollTo(0, 0);
        }
        if (next !== raw) {
          try { history.replaceState(null, '', '#' + next); } catch (e) { location.hash = next; }
        }
      },
      syncSession() {
        this.adminJwt = AdminAPI.getAdminJwt();
        this.adminInfo = AdminAPI.getAdminInfo();
        this.syncHash();
      },
      toast(message) {
        this.toastMsg = message;
        clearTimeout(this.toastTimer);
        this.toastTimer = setTimeout(() => { this.toastMsg = ''; }, 2800);
      },
      async verifySession() {
        if (!this.adminJwt) return;
        this.checking = true;
        try {
          const info = await AdminAPI.me();
          this.adminInfo = info;
          this.loginError = '';
          this.syncSession();
        } catch (e) {
          if (e.status === 401) {
            AdminAPI.clearAdminSession();
            this.syncSession();
            this.loginError = '管理员登录已失效，请重新登录';
          } else {
            this.loginError = e.message || '管理员登录态校验失败';
          }
        } finally {
          this.checking = false;
        }
      },
      async submitLogin() {
        if (this.loggingIn) return;
        const username = (this.loginUsername || '').trim();
        const password = this.loginPassword || '';
        if (!username || !password) { this.loginError = '请输入管理员账号和密码'; return; }
        this.loggingIn = true;
        this.loginError = '';
        try {
          await AdminAPI.login(username, password);
          this.loginPassword = '';
          this.reveal = false;
          this.syncSession();
          this.reloadKey++;
          this.toast('管理员登录成功');
        } catch (e) {
          this.loginError = e.message || '管理员登录失败';
        } finally {
          this.loggingIn = false;
        }
      },
      async logout() {
        try {
          await AdminAPI.logout();
        } catch (e) {
          /* 登出接口失败时也清理本地管理员登录态，避免页面继续使用旧 token */
        } finally {
          this.loginError = '';
          this.syncSession();
          this.reloadKey++;
          this.toast('已退出管理员登录');
        }
      },
    },
    template: `<div>
      <main v-if="!loggedIn || checking || loginError" class="gate">
        <header class="gate-top">
          <div class="admin-brand"><img src="../img/orbit.svg" alt=""><b>深星空</b><span>管理中心</span></div>
          <a href="/"><admin-icon name="back"/>返回商城</a>
        </header>
        <div class="gate-panel">
          <div class="gate-art" aria-hidden="true"></div>
          <form v-if="!loggedIn" class="admin-gate" @submit.prevent="submitLogin">
            <h1>管理员登录</h1>
            <p>使用管理员账号访问深星空工作台</p>
            <label for="admin-name">账号</label>
            <div class="gate-input">
              <admin-icon name="user"/>
              <input id="admin-name" v-model.trim="loginUsername" name="username" maxlength="64"
                autocomplete="username" placeholder="输入管理员账号" :disabled="loggingIn" required>
            </div>
            <label for="admin-pass">密码</label>
            <div class="gate-input">
              <admin-icon name="lock"/>
              <input id="admin-pass" v-model="loginPassword" name="password" :type="reveal?'text':'password'"
                maxlength="128" autocomplete="current-password" placeholder="输入密码" :disabled="loggingIn" required>
              <button type="button" class="icon-btn" @click="reveal=!reveal" :aria-label="reveal?'隐藏密码':'显示密码'">
                <admin-icon :name="reveal?'hide':'show'"/>
              </button>
            </div>
            <div v-if="loginError" class="admin-error" role="alert">{{ loginError }}</div>
            <button class="admin-btn primary" :disabled="loggingIn">{{ loggingIn ? '登录中…' : '登录' }}<admin-icon name="arrow"/></button>
            <div class="gate-footer">顾客购物请前往 <a class="admin-link" href="/#/login">商城登录</a></div>
          </form>
          <div v-else-if="checking" class="admin-gate" role="status">
            <h1>正在验证登录状态…</h1>
          </div>
          <div v-else class="admin-gate">
            <h1>无法确认登录状态</h1>
            <p role="alert">{{ loginError }}</p>
            <div class="admin-actions-row">
              <button class="admin-btn primary" @click="verifySession">重新验证</button>
              <button class="admin-btn" @click="logout">返回登录</button>
            </div>
          </div>
        </div>
      </main>
      <div v-else class="admin-layout">
        <aside class="admin-side"><admin-nav/></aside>
        <div class="admin-main">
          <header class="admin-top">
            <button class="icon-btn menu-btn" @click="drawer=true" aria-label="打开导航"><admin-icon name="menu"/></button>
            <div class="admin-crumb" v-if="current">
              <span>{{ current.group }}</span><admin-icon name="next"/>{{ current.label }}
            </div>
            <button class="admin-quick" @click="finder=true" aria-label="查找页面" aria-keyshortcuts="Control+k Meta+k">
              <admin-icon name="search"/><span>查找页面</span><kbd>Ctrl K</kbd>
            </button>
            <div class="admin-id" :title="adminDisplay + ' · ' + adminRoleLabel">
              <b>{{ adminDisplay.slice(0, 1) }}</b>
              <div>{{ adminDisplay }}<small>{{ adminRoleLabel }}</small></div>
            </div>
            <button class="icon-btn logout" @click="logout" title="退出登录" aria-label="退出管理员登录"><admin-icon name="logout"/></button>
          </header>
          <main class="admin-content">
            <component v-if="pageComponent" :is="pageComponent" :key="page + '-' + reloadKey"></component>
            <div v-else class="admin-empty">当前账号没有可访问的管理页面</div>
          </main>
        </div>
        <div class="admin-mask mobile-nav" v-if="drawer" v-layer @click.self="drawer=false">
          <aside role="dialog" aria-label="页面导航"><admin-nav mobile @close="drawer=false"/></aside>
        </div>
        <admin-finder v-if="finder" @close="finder=false"/>
      </div>
      <div class="admin-toast" v-if="toastMsg" role="status">{{ toastMsg }}</div>
    </div>`,
  });

  /* 多层详情和确认框共用焦点管理。退出时经原关闭按钮处理，保留提交中的禁用逻辑。 */
  app.directive('layer', {
    mounted(mask) {
      mask.previous = document.activeElement;
      const modal = mask.querySelector('[role="dialog"]');
      const close = modal.querySelector('.admin-x');
      modal.setAttribute('aria-modal', 'true');
      if (!modal.hasAttribute('aria-label')) modal.setAttribute('aria-label', modal.querySelector('h2')?.textContent || '操作确认');
      if (!close.hasAttribute('aria-label')) close.setAttribute('aria-label', '关闭');
      const first = modal.querySelector('input:enabled,textarea:enabled,select:enabled') || close;
      first.focus({ preventScroll: true });
      mask.addEventListener('keydown', e => {
        if (e.isComposing) return;
        if (e.key === 'Escape') { e.preventDefault(); close.click(); }
        if (e.key !== 'Tab') return;
        const controls = [...modal.querySelectorAll('input:enabled,textarea:enabled,select:enabled,button:enabled,a[href]')];
        if (controls.length && document.activeElement === controls[e.shiftKey ? 0 : controls.length - 1]) {
          e.preventDefault();
          controls[e.shiftKey ? controls.length - 1 : 0].focus();
        }
      });
    },
    unmounted(mask) { mask.previous?.focus({ preventScroll: true }); },
  });

  /* 窄屏用每行的字段名标注数值，表格仍以原来的 th 为唯一标题来源。 */
  function labelColumns(table) {
    const headers = Array.from(table.tHead.rows[0].cells, th => th.textContent);
    for (const row of table.tBodies[0].rows) {
      for (const cell of row.cells) cell.dataset.column = headers[cell.cellIndex];
    }
  }
  app.directive('columns', { mounted: labelColumns, updated: labelColumns });

  app.config.globalProperties.$fmtTime = AdminUtil.fmtTime;
  app.config.globalProperties.$jsonPretty = AdminUtil.jsonPretty;
  Object.entries(window.AdminComponents || {}).forEach(([name, component]) => app.component(name, component));
  app.mount('#admin-app');
})();
