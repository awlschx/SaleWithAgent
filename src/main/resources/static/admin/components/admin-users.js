/* 管理员控制台：管理员账号管理（仅超级管理员可见）。 */
(function () {
  const components = window.AdminComponents = window.AdminComponents || {};

  components.AdminUsers = {
    data: () => ({
      list: [], total: 0, page: 1, size: 10, keyword: '', role: '', status: '',
      loading: false, error: '',
      createOpen: false, creating: false, form: null,
      actionDlg: null, actionBusy: false, newPassword: '',
    }),
    computed: {
      totalPages() { return Math.max(1, Math.ceil(this.total / this.size)); },
      selfId() { return (this.$root.adminInfo && this.$root.adminInfo.id) || null; },
    },
    mounted() { this.loadList(); },
    methods: {
      async loadList() {
        if (this.loading) return;
        this.loading = true;
        this.error = '';
        try {
          const res = await AdminAPI.adminUsers({
            page: this.page, size: this.size, keyword: this.keyword.trim(),
            role: this.role, status: this.status === '' ? '' : this.status,
          });
          const items = Array.isArray(res) ? res : ((res && res.items) || []);
          this.list = items;
          this.total = Array.isArray(res) ? items.length : Number((res && res.total) || items.length);
        } catch (e) {
          this.list = [];
          this.total = 0;
          this.error = e.message || '管理员账号加载失败';
        } finally {
          this.loading = false;
        }
      },
      search() { this.page = 1; this.loadList(); },
      resetFilter() { this.keyword = ''; this.role = ''; this.status = ''; this.page = 1; this.loadList(); },
      changePage(delta) {
        const next = this.page + delta;
        if (next < 1 || next > this.totalPages) return;
        this.page = next;
        this.loadList();
      },
      openCreate() {
        this.form = { username: '', password: '', nickname: '', role: 'OPERATOR' };
        this.createOpen = true;
      },
      closeCreate() { if (!this.creating) this.createOpen = false; },
      async submitCreate() {
        if (this.creating || !this.form) return;
        const username = (this.form.username || '').trim();
        const password = this.form.password || '';
        if (username.length < 3) return this.$root.toast('管理员账号至少 3 位');
        if (password.length < 8) return this.$root.toast('管理员密码至少 8 位');
        this.creating = true;
        try {
          await AdminAPI.createAdminUser({
            username, password, nickname: (this.form.nickname || '').trim(), role: this.form.role,
          });
          this.createOpen = false;
          this.$root.toast('管理员账号已创建');
          this.page = 1;
          await this.loadList();
        } catch (e) {
          this.$root.toast(e.message || '创建管理员失败');
        } finally {
          this.creating = false;
        }
      },
      askStatus(u) {
        this.actionDlg = {
          kind: 'status', target: u, status: u.status === 1 ? 0 : 1,
          title: u.status === 1 ? '禁用管理员账号' : '启用管理员账号',
          message: u.status === 1
            ? '禁用后该管理员已签发的 token 将在下一次请求被拒绝。确认禁用「' + u.username + '」？'
            : '启用后该管理员可以重新登录后台。确认启用「' + u.username + '」？',
        };
      },
      askReset(u) {
        this.newPassword = '';
        this.actionDlg = {
          kind: 'reset', target: u, title: '重置管理员密码',
          message: '将重置「' + u.username + '」的登录密码；已签发的管理员 token 不会立即失效。',
        };
      },
      closeAction() { if (!this.actionBusy) this.actionDlg = null; },
      async submitAction() {
        if (!this.actionDlg || this.actionBusy) return;
        const dlg = this.actionDlg;
        if (dlg.kind === 'reset') {
          if (!this.newPassword || this.newPassword.length < 8) {
            return this.$root.toast('新密码至少 8 位');
          }
        }
        this.actionBusy = true;
        try {
          if (dlg.kind === 'status') {
            await AdminAPI.updateAdminUserStatus(dlg.target.id, dlg.status);
            this.$root.toast(dlg.status === 1 ? '管理员已启用' : '管理员已禁用');
          } else {
            await AdminAPI.resetAdminUserPassword(dlg.target.id, this.newPassword);
            this.$root.toast('管理员密码已重置');
          }
          this.actionDlg = null;
          this.newPassword = '';
          await this.loadList();
        } catch (e) {
          this.$root.toast(e.message || '操作失败');
        } finally {
          this.actionBusy = false;
        }
      },
    },
    template: `<div class="admin-page">
      <div class="admin-page-head">
        <div><h1>管理员账号</h1><p>仅超级管理员可以管理后台账号和重置密码。</p></div>
        <button class="admin-btn primary" @click="openCreate"><admin-icon name="plus"/>新增管理员</button>
      </div>
      <div class="admin-filter">
        <input type="search" v-model.trim="keyword" placeholder="搜索账号或昵称" aria-label="搜索账号或昵称" @keyup.enter="search">
        <select aria-label="角色" v-model="role" @change="search">
          <option value="">全部角色</option>
          <option value="SUPER_ADMIN">超级管理员</option>
          <option value="OPERATOR">运营</option>
          <option value="AFTER_SALE_REVIEWER">售后审核</option>
          <option value="MONITOR_VIEWER">只读监控</option>
        </select>
        <select aria-label="状态" v-model="status" @change="search"><option value="">全部状态</option><option value="1">启用</option><option value="0">禁用</option></select>
        <button class="admin-btn" :disabled="loading" @click="search"><admin-icon name="search"/>搜索</button>
        <button class="admin-btn ghost" @click="resetFilter">重置</button>
      </div>
      <div v-if="error" class="admin-error" role="alert">{{ error }} <button class="admin-link" @click="loadList">重试</button></div>
      <div v-if="loading && !list.length" class="admin-empty">管理员账号加载中…</div>
      <div v-else-if="!list.length" class="admin-empty">暂无管理员账号</div>
      <div v-else class="table-scroll"><table v-columns class="admin-table">
        <thead><tr><th>ID</th><th>账号</th><th>昵称</th><th>角色</th><th>状态</th><th>最近登录</th><th>创建时间</th><th>操作</th></tr></thead>
        <tbody>
          <tr v-for="u in list" :key="u.id">
            <td>{{ u.id }}</td><td>{{ u.username }}<span v-if="selfId === u.id" class="admin-muted">（当前）</span></td>
            <td>{{ u.nickname || '-' }}</td><td>{{ u.roleName || u.role }}</td>
            <td><span class="admin-badge" :class="u.status === 1 ? 'normal' : 'frozen'">{{ u.status === 1 ? '启用' : '禁用' }}</span></td>
            <td>{{ $fmtTime(u.lastLoginAt) }}</td><td>{{ $fmtTime(u.createdAt) }}</td>
            <td>
              <button class="admin-btn small" :disabled="selfId === u.id" :title="selfId === u.id ? '不能禁用当前账号' : ''" @click="askStatus(u)">{{ u.status === 1 ? '禁用' : '启用' }}</button>
              <button class="admin-btn small" @click="askReset(u)">重置密码</button>
            </td>
          </tr>
        </tbody>
      </table></div>
      <div class="admin-pager" v-if="total > 0"><span>共 {{ total }} 条 · 第 {{ page }} / {{ totalPages }} 页</span>
        <button class="admin-btn small" :disabled="page <= 1 || loading" @click="changePage(-1)">上一页</button>
        <button class="admin-btn small" :disabled="page >= totalPages || loading" @click="changePage(1)">下一页</button>
      </div>

      <div v-if="createOpen" v-layer class="admin-mask" @click.self="closeCreate"><div class="admin-modal" role="dialog">
        <div class="admin-modal-head"><h2>新增管理员</h2><button class="admin-x" :disabled="creating" @click="closeCreate">×</button></div>
        <div class="admin-form-grid">
          <label class="admin-field"><span>管理员账号</span><input v-model.trim="form.username" maxlength="64" placeholder="3~64 位" :disabled="creating"></label>
          <label class="admin-field"><span>初始密码</span><input v-model="form.password" type="password" maxlength="72" placeholder="至少 8 位" :disabled="creating"></label>
          <label class="admin-field"><span>昵称</span><input v-model.trim="form.nickname" maxlength="64" placeholder="选填" :disabled="creating"></label>
          <label class="admin-field"><span>角色</span><select v-model="form.role" :disabled="creating">
            <option value="SUPER_ADMIN">超级管理员</option><option value="OPERATOR">运营</option>
            <option value="AFTER_SALE_REVIEWER">售后审核</option><option value="MONITOR_VIEWER">只读监控</option>
          </select></label>
        </div>
        <div class="admin-note">首次登录不会强制修改密码，请妥善保管初始密码。</div>
        <div class="admin-modal-actions"><button class="admin-btn" :disabled="creating" @click="closeCreate">取消</button><button class="admin-btn primary" :disabled="creating" @click="submitCreate">{{ creating ? '创建中…' : '创建管理员' }}</button></div>
      </div></div>

      <div v-if="actionDlg" v-layer class="admin-mask top" @click.self="closeAction"><div class="admin-modal" role="dialog">
        <div class="admin-modal-head"><h2>{{ actionDlg.title }}</h2><button class="admin-x" :disabled="actionBusy" @click="closeAction">×</button></div>
        <p>{{ actionDlg.message }}</p>
        <label v-if="actionDlg.kind === 'reset'" class="admin-field wide"><span>新密码</span><input v-model="newPassword" type="password" maxlength="72" placeholder="至少 8 位" :disabled="actionBusy"></label>
        <div class="admin-modal-actions"><button class="admin-btn" :disabled="actionBusy" @click="closeAction">取消</button><button class="admin-btn danger" :disabled="actionBusy" @click="submitAction">{{ actionBusy ? '处理中…' : '确认' }}</button></div>
      </div></div>
    </div>`,
  };
})();
