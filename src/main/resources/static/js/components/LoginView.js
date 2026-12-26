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
      if (role === 'user') this.mode = 'login';
    },
    switchMode(m) { this.mode = m; this.err = ''; },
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
          go('#/');
        } else {
          await Auth.register(this.phone, this.password, this.nickname);
          this.mode = 'login';
          this.password = '';
          this.err = '';
          go('#/login');
          toast('注册成功，请使用手机号和密码登录');
        }
      } catch (e) {
        this.err = e.message || '操作失败，请稍后重试';
      } finally {
        this.busy = false;
      }
    },
  },
  template: `<div class="w pg"><div class="box login-box">
    <div class="login-brand">
      <span>深<b>星空</b></span>
      <p>{{ role === 'admin' ? '运营与风控管理后台认证' : '登录以同步购物车、秒杀资格与智能客服会话' }}</p>
    </div>
    <div class="tabs role-tabs"><a :class="{on:role==='user'}" @click="switchRole('user')">消费者入口</a><a :class="{on:role==='admin'}" @click="switchRole('admin')">管理员入口</a></div>
    <template v-if="role === 'admin'">
      <div class="login-welcome">管理员账号采用 RBAC 独立鉴权，登录后进入商城管理后台。</div>
      <form class="fm" @submit.prevent="submit">
        <input type="text" v-model.trim="username" maxlength="64" placeholder="管理员账号" autocomplete="username">
        <div class="pwd-wrap">
          <input :type="showPwd ? 'text' : 'password'" v-model="password" maxlength="128" placeholder="管理员密码" autocomplete="current-password">
          <button type="button" class="pwd-toggle" :aria-label="showPwd ? '隐藏密码' : '显示密码'" @click="showPwd=!showPwd">{{ showPwd ? '隐藏' : '显示' }}</button>
        </div>
        <div class="login-err" v-if="err">{{ err }}</div>
        <button class="b2 login-btn" type="submit" :disabled="busy">{{ busy ? '正在验证…' : '进入管理后台' }}</button>
        <small class="login-tip">管理员账号由超级管理员在后台统一分配管理。</small>
      </form>
    </template>
    <template v-else>
      <div class="tabs"><a :class="{on:mode==='login'}" @click="switchMode('login')">账号登录</a><a :class="{on:mode==='register'}" @click="switchMode('register')">新用户注册</a></div>
      <div class="login-welcome" v-if="S.user">当前已登录：<b>{{ S.user.nickname || S.user.phone }}</b><a @click="Auth.logout()">退出登录</a></div>
      <form class="fm" @submit.prevent="submit">
        <input type="text" v-model.trim="phone" maxlength="11" placeholder="11 位手机号码" autocomplete="username">
        <div class="pwd-wrap">
          <input :type="showPwd ? 'text' : 'password'" v-model="password" maxlength="32" placeholder="密码（至少 6 位）" :autocomplete="mode==='register'?'new-password':'current-password'">
          <button type="button" class="pwd-toggle" :aria-label="showPwd ? '隐藏密码' : '显示密码'" @click="showPwd=!showPwd">{{ showPwd ? '隐藏' : '显示' }}</button>
        </div>
        <input v-if="mode==='register'" type="text" v-model.trim="nickname" maxlength="20" placeholder="个人昵称（选填）">
        <div class="login-err" v-if="err">{{ err }}</div>
        <button class="b2 login-btn" type="submit" :disabled="busy">{{ busy ? '请稍候…' : (mode === 'login' ? '立即登录' : '创建账号') }}</button>
        <small class="login-tip">{{ mode === 'login' ? '还没有账号？' : '已有账号？' }} <a @click="switchMode(mode === 'login' ? 'register' : 'login')">{{ mode === 'login' ? '免费注册' : '返回登录' }}</a></small>
      </form>
    </template>
  </div></div>`,
};
