/* 管理员控制台：优惠券模板管理（领取/核销规则仍由用户侧原有逻辑执行）。 */
(function () {
  const components = window.AdminComponents = window.AdminComponents || {};

  components.AdminCoupons = {
    data: () => ({
      list: [], total: 0, page: 1, size: 10, keyword: '', statusFilter: '',
      loading: false, error: '',
      editOpen: false, editingId: null, saving: false, form: null,
      deleteDlg: null, deleting: false,
    }),
    computed: { totalPages() { return Math.max(1, Math.ceil(this.total / this.size)); } },
    mounted() { this.loadList(); },
    methods: {
      canManage() { return this.$root.can('coupons.manage'); },
      async loadList() {
        if (this.loading) return;
        this.loading = true;
        this.error = '';
        try {
          const res = await AdminAPI.coupons({
            page: this.page, size: this.size, keyword: this.keyword.trim(),
            status: this.statusFilter === '' ? '' : this.statusFilter,
          });
          const items = Array.isArray(res) ? res : ((res && res.items) || []);
          this.list = items;
          this.total = Array.isArray(res) ? items.length : Number((res && res.total) || items.length);
        } catch (e) { this.list = []; this.total = 0; this.error = e.message || '优惠券加载失败'; }
        finally { this.loading = false; }
      },
      search() { this.page = 1; this.loadList(); },
      resetFilter() { this.keyword = ''; this.statusFilter = ''; this.page = 1; this.loadList(); },
      changePage(delta) {
        const next = this.page + delta;
        if (next < 1 || next > this.totalPages) return;
        this.page = next;
        this.loadList();
      },
      openCreate() {
        this.editingId = null;
        this.form = { title: '', minAmount: 0, offAmount: '', category: '', validDays: 7, totalStock: 100, status: 1 };
        this.editOpen = true;
      },
      openEdit(c) {
        this.editingId = c.id;
        this.form = {
          title: c.title || '', minAmount: c.minAmount, offAmount: c.offAmount,
          category: c.category || '', validDays: c.validDays, totalStock: c.totalStock, status: c.status,
        };
        this.editOpen = true;
      },
      closeEdit() { if (!this.saving) this.editOpen = false; },
      async submitEdit() {
        if (this.saving || !this.form) return;
        const f = this.form;
        const title = (f.title || '').trim();
        if (!title) return this.$root.toast('请填写优惠券名称');
        const minAmount = AdminUtil.numberOrNull(f.minAmount);
        const offAmount = AdminUtil.numberOrNull(f.offAmount);
        const validDays = AdminUtil.numberOrNull(f.validDays);
        const totalStock = AdminUtil.numberOrNull(f.totalStock);
        if (minAmount == null || minAmount < 0) return this.$root.toast('使用门槛不能为负数');
        if (offAmount == null || offAmount <= 0) return this.$root.toast('优惠金额必须大于 0');
        if (minAmount > 0 && offAmount > minAmount) return this.$root.toast('优惠金额不能大于使用门槛');
        if (!Number.isInteger(validDays) || validDays < 1) return this.$root.toast('有效天数必须是正整数');
        if (!Number.isInteger(totalStock) || totalStock < 0) return this.$root.toast('发放总量必须是非负整数');
        const payload = {
          title, minAmount, offAmount, category: (f.category || '').trim() || null,
          validDays, totalStock, status: f.status,
        };
        this.saving = true;
        try {
          if (this.editingId) await AdminAPI.updateCoupon(this.editingId, payload);
          else await AdminAPI.createCoupon(payload);
          this.editOpen = false;
          this.$root.toast(this.editingId ? '优惠券已更新' : '优惠券已创建');
          await this.loadList();
        } catch (e) { this.$root.toast(e.message || '保存失败'); }
        finally { this.saving = false; }
      },
      askDelete(c) {
        this.deleteDlg = { coupon: c, title: '删除优惠券模板', message: '已被用户领取的优惠券不能删除，只能下架。确认删除「' + c.title + '」？' };
      },
      async submitDelete() {
        if (this.deleting || !this.deleteDlg) return;
        this.deleting = true;
        try {
          await AdminAPI.deleteCoupon(this.deleteDlg.coupon.id);
          this.$root.toast('优惠券模板已删除');
          this.deleteDlg = null;
          await this.loadList();
        } catch (e) { this.$root.toast(e.message || '删除失败'); }
        finally { this.deleting = false; }
      },
    },
    template: `<div class="admin-page">
      <div class="admin-page-head"><div><h1>优惠券管理</h1><p>下架后顾客无法再领取。已有领取记录的优惠券不能删除。</p></div>
        <button v-if="canManage()" class="admin-btn primary" @click="openCreate"><admin-icon name="plus"/>新增优惠券</button></div>
      <div class="admin-filter">
        <input type="search" v-model.trim="keyword" placeholder="搜索券名称/品类" aria-label="搜索券名称/品类" @keyup.enter="search">
        <select aria-label="上下架状态" v-model="statusFilter" @change="search"><option value="">全部状态</option><option value="1">上架</option><option value="0">下架</option></select>
        <button class="admin-btn" :disabled="loading" @click="search"><admin-icon name="search"/>搜索</button><button class="admin-btn ghost" @click="resetFilter">重置</button>
      </div>
      <div v-if="error" class="admin-error" role="alert">{{ error }} <button class="admin-link" @click="loadList">重试</button></div>
      <div v-if="loading && !list.length" class="admin-empty">优惠券加载中…</div>
      <div v-else-if="!list.length" class="admin-empty">暂无优惠券模板</div>
      <div v-else class="table-scroll"><table v-columns class="admin-table">
        <thead><tr><th>ID</th><th>名称</th><th>门槛</th><th>优惠</th><th>限定品类</th><th>有效天数</th><th>领取/总量</th><th>状态</th><th>操作</th></tr></thead>
        <tbody><tr v-for="c in list" :key="c.id">
          <td>{{ c.id }}</td><td>{{ c.title }}</td><td>¥{{ c.minAmount }}</td><td>¥{{ c.offAmount }}</td>
          <td>{{ c.category || '全场通用' }}</td><td>{{ c.validDays }}</td><td>{{ c.claimedCount }} / {{ c.totalStock }}<progress v-if="c.totalStock > 0" :value="c.claimedCount" :max="c.totalStock" aria-label="领取进度"></progress></td>
          <td><span class="admin-badge" :class="c.status === 1 ? 'normal' : 'frozen'">{{ c.status === 1 ? '上架' : '下架' }}</span></td>
          <td><button v-if="canManage()" class="admin-btn small" @click="openEdit(c)">编辑</button>
            <button v-if="canManage()" class="admin-btn small danger" @click="askDelete(c)">删除</button></td>
        </tr></tbody>
      </table></div>
      <div class="admin-pager" v-if="total > 0"><span>共 {{ total }} 条 · 第 {{ page }} / {{ totalPages }} 页</span>
        <button class="admin-btn small" :disabled="page <= 1 || loading" @click="changePage(-1)">上一页</button>
        <button class="admin-btn small" :disabled="page >= totalPages || loading" @click="changePage(1)">下一页</button>
      </div>

      <div v-if="editOpen" v-layer class="admin-mask" @click.self="closeEdit"><div class="admin-modal wide" role="dialog">
        <div class="admin-modal-head"><h2>{{ editingId ? '编辑优惠券' : '新增优惠券' }}</h2><button class="admin-x" :disabled="saving" @click="closeEdit">×</button></div>
        <div class="admin-form-grid">
          <label class="admin-field wide"><span>优惠券名称</span><input v-model.trim="form.title" maxlength="64" :disabled="saving"></label>
          <label class="admin-field"><span>使用门槛（0 为无门槛）</span><input v-model="form.minAmount" type="number" min="0" step="0.01" :disabled="saving"></label>
          <label class="admin-field"><span>优惠金额</span><input v-model="form.offAmount" type="number" min="0" step="0.01" :disabled="saving"></label>
          <label class="admin-field"><span>限定品类（空为全场）</span><input v-model.trim="form.category" maxlength="32" :disabled="saving"></label>
          <label class="admin-field"><span>领取后有效天数</span><input v-model="form.validDays" type="number" min="1" max="3650" step="1" :disabled="saving"></label>
          <label class="admin-field"><span>发放总量</span><input v-model="form.totalStock" type="number" min="0" step="1" :disabled="saving"></label>
          <label class="admin-field"><span>状态</span><select v-model="form.status" :disabled="saving"><option :value="1">上架</option><option :value="0">下架</option></select></label>
        </div>
        <div class="admin-note">发放总量不能小于已领取数量。</div>
        <div class="admin-modal-actions"><button class="admin-btn" :disabled="saving" @click="closeEdit">取消</button><button class="admin-btn primary" :disabled="saving" @click="submitEdit">{{ saving ? '保存中…' : '保存' }}</button></div>
      </div></div>

      <div v-if="deleteDlg" v-layer class="admin-mask top" @click.self="deleteDlg = null"><div class="admin-modal" role="dialog">
        <div class="admin-modal-head"><h2>{{ deleteDlg.title }}</h2><button class="admin-x" :disabled="deleting" @click="deleteDlg = null">×</button></div>
        <p>{{ deleteDlg.message }}</p>
        <div class="admin-modal-actions"><button class="admin-btn" :disabled="deleting" @click="deleteDlg = null">取消</button><button class="admin-btn danger" :disabled="deleting" @click="submitDelete">{{ deleting ? '删除中…' : '确认删除' }}</button></div>
      </div></div>
    </div>`,
  };
})();
