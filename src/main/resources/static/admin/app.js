/* 管理员控制台入口：独立管理员账号登录、页面导航与全局提示。 */
(function () {
  const { createApp } = Vue;
  const PAGE_COMPONENTS = {
    dashboard: 'AdminDashboard',
    activities: 'AdminActivities',
    reconcile: 'AdminReconcile',
    aftersales: 'AdminAfterSales',
  };
  const NAV_ITEMS = [
    { key: 'dashboard', label: '运行概览' },
    { key: 'activities', label: '活动管理' },
    { key: 'reconcile', label: '对账差异' },
    { key: 'aftersales', label: '售后审核' },
  ];

  const app = createApp({
    data: () => ({
      page: 'dashboard',
      adminJwt: AdminAPI.getAdminJwt(),
      adminInfo: AdminAPI.getAdminInfo(),
      reloadKey: 0,
      checking: !!AdminAPI.getAdminJwt(),
      toastMsg: '',
      navItems: NAV_ITEMS,
      loginUsername: '',
      loginPassword: '',
      loggingIn: false,
      loginError: '',
    }),
    computed: {
      pageComponent() { return PAGE_COMPONENTS[this.page] || 'AdminDashboard'; },
      pageTitle() {
        const item = NAV_ITEMS.find(n => n.key === this.page);
        return item ? item.label : '管理后台';
      },
      loggedIn() { return !!this.adminJwt; },
      adminDisplay() {
        const info = this.adminInfo || {};
        return info.nickname || info.username || '管理员';
      },
      adminRole() {
        return (this.adminInfo && this.adminInfo.role) || 'SUPER_ADMIN';
      },
    },
    async mounted() {
      this.syncHash();
      window.addEventListener('hashchange', this.syncHash);
      this.onVisibility = () => { if (!document.hidden) this.syncSession(); };
      document.addEventListener('visibilitychange', this.onVisibility);
      if (this.adminJwt) await this.verifySession();
    },
    beforeUnmount() {
      window.removeEventListener('hashchange', this.syncHash);
      document.removeEventListener('visibilitychange', this.onVisibility);
      clearTimeout(this.toastTimer);
    },
    methods: {
      syncHash() {
        const raw = (location.hash || '#dashboard').slice(1);
        this.page = PAGE_COMPONENTS[raw] ? raw : 'dashboard';
      },
      syncSession() {
        this.adminJwt = AdminAPI.getAdminJwt();
        this.adminInfo = AdminAPI.getAdminInfo();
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
    template: `<div class="admin-layout">
      <aside class="admin-side">
        <div class="admin-brand"><b>秒杀管理后台</b><span>Admin Console</span></div>
        <nav class="admin-nav">
          <a v-for="item in navItems" :key="item.key" :href="'#' + item.key" :class="{ on: page === item.key }">{{ item.label }}</a>
        </nav>
        <div class="admin-side-foot">
          <a href="/" target="_blank" rel="noopener">打开商城首页</a>
          <span>{{ loggedIn ? '独立管理员账号已登录' : '请使用管理员账号登录' }}</span>
        </div>
      </aside>
      <div class="admin-main">
        <header class="admin-top">
          <div class="admin-top-title"><h2>{{ pageTitle }}</h2><span class="admin-muted">Operations · Seckill</span></div>
          <div class="admin-top-actions">
            <template v-if="loggedIn">
              <span class="admin-admin-name">{{ adminDisplay }}<small>{{ adminRole }}</small></span>
              <button class="admin-btn small ghost" @click="logout">退出管理员登录</button>
            </template>
            <a class="admin-link" href="/#/login" target="_blank" rel="noopener">用户登录</a>
          </div>
        </header>
        <main class="admin-content">
          <div v-if="!loggedIn" class="admin-gate">
            <h1>管理员登录</h1>
            <p>管理员使用独立账号登录，账号数据保存在 admin_user 表，与商城用户账号完全分离。</p>
            <div class="admin-form-grid gate-grid">
              <label class="admin-field"><span>管理员账号</span><input v-model.trim="loginUsername" maxlength="64" autocomplete="username" placeholder="管理员账号" :disabled="loggingIn" @keyup.enter="submitLogin"></label>
              <label class="admin-field"><span>管理员密码</span><input v-model="loginPassword" type="password" maxlength="128" autocomplete="current-password" placeholder="管理员密码" :disabled="loggingIn" @keyup.enter="submitLogin"></label>
            </div>
            <div v-if="loginError" class="admin-error">{{ loginError }}</div>
            <div class="admin-actions-row">
              <button class="admin-btn primary" :disabled="loggingIn" @click="submitLogin">{{ loggingIn ? '登录中…' : '登录' }}</button>
              <a class="admin-link" href="/#/login" target="_blank" rel="noopener">前往统一登录页（用户 / 管理员切换）</a>
            </div>
            <div class="admin-note">当前是独立管理员账号体系；角色字段已保留，但细粒度 RBAC 权限尚未实现，本轮所有启用的管理员均可访问管理功能。</div>
          </div>
          <div v-else-if="checking" class="admin-gate">
            <h1>正在校验管理员登录态…</h1>
            <p>正在向服务端确认管理员账号状态，请稍候。</p>
          </div>
          <div v-else-if="loginError" class="admin-gate">
            <h1>管理员登录态无效</h1>
            <p>{{ loginError }}</p>
            <div class="admin-actions-row">
              <button class="admin-btn primary" @click="verifySession">重新校验</button>
              <button class="admin-btn ghost" @click="logout">退出并重新登录</button>
            </div>
          </div>
          <component v-else :is="pageComponent" :key="page + '-' + reloadKey"></component>
        </main>
      </div>
      <div class="admin-toast" v-if="toastMsg">{{ toastMsg }}</div>
    </div>`,
  });

  app.config.globalProperties.$fmtTime = AdminUtil.fmtTime;
  app.config.globalProperties.$jsonPretty = AdminUtil.jsonPretty;
  Object.entries(window.AdminComponents || {}).forEach(([name, component]) => app.component(name, component));
  app.mount('#admin-app');
})();
