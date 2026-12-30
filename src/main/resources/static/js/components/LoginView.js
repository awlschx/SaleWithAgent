/* 登录 / 注册页：用户与管理员入口分离；管理员账号独立，不共用 users 表。 */
Comps.LoginView = {
  data: () => ({
    role: 'user', mode: 'login', phone: '', username: '',
    password: '', nickname: '', showPwd: false, busy: false, err: '',
  }),
  methods: {
    switchRole(role) {
      if (this.busy || this.role === role) return;
      this.role = role;
      this.password = '';
      this.showPwd = false;
      this.err = '';
      this.mode = 'login';
    },
    switchMode(m) {
      this.mode = m;
      this.password = '';
      this.showPwd = false;
      this.err = '';
    },
    async submit() {
      if (this.busy) return;
      this.err = '';
      if (this.role === 'admin') {
        const username = (this.username || '').trim();
        if (!username) { this.err = '请输入管理员账号'; return; }
        if (!this.password) { this.err = '请输入管理员密码'; return; }
        this.busy = true;
        try {
          await Auth.adminLogin(username, this.password);
          this.password = '';
          toast('管理员登录成功，正在进入管理后台');
          window.location.href = '/admin/index.html';
        } catch (e) {
          this.err = e.message || '管理员登录失败';
        } finally {
          this.busy = false;
        }
        return;
      }
      if (!/^1\d{10}$/.test(this.phone)) { this.err = '请输入正确的 11 位手机号'; return; }
      if (this.password.length < 6) { this.err = '密码至少 6 位'; return; }
      this.busy = true;
      try {
        if (this.mode === 'login') {
          await Auth.login(this.phone, this.password);
          this.password = '';
          toast('登录成功');
          /* 只恢复已知站内浏览位置，下单、加购等仍需用户主动操作。 */
          const target = location.hash.match(/^#\/login\/(support|messages|seckill|me\/(?:orders|address|aftersales|coupons)|favorites\/(?:goods|shops)|item\/[1-9]\d*)$/);
          go(target ? '#/' + target[1] : '#/');
        } else {
          await Auth.register(this.phone, this.password, this.nickname);
          this.switchMode('login');
          toast('注册成功，请使用手机号和密码登录');
        }
      } catch (e) {
        this.err = e.message || '操作失败，请稍后重试';
      } finally {
        this.busy = false;
      }
    },
  },
  template: `<section class="w sign-page">
    <div class="sign-picture" aria-hidden="true"></div>
    <div class="sign-panel">
      <h1>{{ role==='admin' ? '管理员登录' : mode==='login' ? '欢迎回来' : '创建账号' }}</h1>
      <p v-if="role==='admin'">使用管理员账号进入深星空管理后台</p>
      <p v-else-if="S.user">已登录 {{ S.user.nickname || S.user.phone }} <button type="button" :disabled="busy" @click="Auth.logout()">退出登录</button></p>
      <p v-else>{{ mode==='login' ? '还没有深星空账号？' : '已有深星空账号？' }}
        <button type="button" :disabled="busy" @click="switchMode(mode==='login'?'register':'login')">{{ mode==='login' ? '立即注册' : '返回登录' }}</button>
      </p>
      <form :key="role+mode" @submit.prevent="submit">
        <label v-if="role==='admin'">管理员账号
          <input type="text" v-model.trim="username" :disabled="busy" maxlength="64" placeholder="请输入管理员账号" autocomplete="username">
        </label>
        <label v-else>手机号
          <input type="tel" inputmode="numeric" v-model.trim="phone" :disabled="busy" maxlength="11" placeholder="请输入 11 位手机号" autocomplete="username">
        </label>
        <div>
          <label for="sign-password">密码</label>
          <div class="sign-secret">
            <input id="sign-password" :type="showPwd?'text':'password'" v-model="password" :disabled="busy"
              :maxlength="role==='admin'?128:32" :placeholder="role==='admin'?'请输入管理员密码':mode==='login'?'请输入密码':'设置至少 6 位密码'"
              :autocomplete="mode==='register'?'new-password':'current-password'">
            <button type="button" :aria-label="showPwd?'隐藏密码':'显示密码'" :aria-pressed="showPwd" @click="showPwd=!showPwd">
              <svg width="19" height="19" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                <path d="M2 12s3.4-7 10-7 10 7 10 7-3.4 7-10 7S2 12 2 12Z"/><circle cx="12" cy="12" r="3"/><path v-if="showPwd" d="M3 3l18 18"/>
              </svg>
            </button>
          </div>
        </div>
        <label v-if="mode==='register'">昵称 <small>选填</small>
          <input type="text" v-model.trim="nickname" :disabled="busy" maxlength="20" placeholder="你希望我们怎么称呼你？" autocomplete="nickname">
        </label>
        <div v-if="err" role="alert" class="sign-error">{{ err }}</div>
        <button class="shop-primary" type="submit" :disabled="busy">
          {{ busy ? '请稍候…' : role==='admin' ? '进入管理后台' : mode==='login' ? '登录' : '创建账号' }}
        </button>
      </form>
      <button class="sign-role" type="button" :disabled="busy" @click="switchRole(role==='admin'?'user':'admin')">
        <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" aria-hidden="true"><path d="M12 2 4 5v6c0 5 4 9 8 11 4-2 8-6 8-11V5zM8 12l3 3 5-6"/></svg>
        {{ role==='admin' ? '返回用户登录' : '管理员登录' }}
      </button>
    </div>
  </section>`,
};
