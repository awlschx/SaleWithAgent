/* 管理员控制台：商城商品管理（商品主数据/库存/价格）。 */
(function () {
  const components = window.AdminComponents = window.AdminComponents || {};

  components.AdminProducts = {
    data: () => ({
      list: [], total: 0, page: 1, size: 10, keyword: '', category: '',
      loading: false, error: '', reindexing: false,
      editOpen: false, editingId: null, saving: false, form: null,
      deleteDlg: null, deleting: false,
    }),
    computed: { totalPages() { return Math.max(1, Math.ceil(this.total / this.size)); } },
    mounted() { this.loadList(); },
    methods: {
      canManage() { return this.$root.can('products.manage'); },
      async loadList() {
        if (this.loading) return;
        this.loading = true;
        this.error = '';
        try {
          const res = await AdminAPI.mallProducts({
            page: this.page, size: this.size, keyword: this.keyword.trim(), category: this.category.trim(),
          });
          const items = Array.isArray(res) ? res : ((res && res.items) || []);
          this.list = items;
          this.total = Array.isArray(res) ? items.length : Number((res && res.total) || items.length);
        } catch (e) {
          this.list = [];
          this.total = 0;
          this.error = e.message || '商品列表加载失败';
        } finally { this.loading = false; }
      },
      search() { this.page = 1; this.loadList(); },
      resetFilter() { this.keyword = ''; this.category = ''; this.page = 1; this.loadList(); },
      changePage(delta) {
        const next = this.page + delta;
        if (next < 1 || next > this.totalPages) return;
        this.page = next;
        this.loadList();
      },
      emptyForm() {
        return { name: '', spec: '默认', category: '', description: '', detail: '', price: '', originalPrice: '', stock: 0, hue: 0, avatar: '' };
      },
      openCreate() { this.editingId = null; this.form = this.emptyForm(); this.editOpen = true; },
      openEdit(p) {
        this.editingId = p.id;
        this.form = {
          name: p.name || '', spec: p.spec || '默认', category: p.category || '',
          description: p.description || '', detail: p.detail || '',
          price: p.price, originalPrice: p.originalPrice, stock: p.stock,
          hue: p.hue == null ? 0 : p.hue, avatar: p.avatar || '',
        };
        this.editOpen = true;
      },
      closeEdit() { if (!this.saving) this.editOpen = false; },
      async submitEdit() {
        if (this.saving || !this.form) return;
        const f = this.form;
        const name = (f.name || '').trim();
        const category = (f.category || '').trim();
        if (!name) return this.$root.toast('请填写商品名称');
        if (!category) return this.$root.toast('请填写商品分类');
        const price = AdminUtil.numberOrNull(f.price);
        const stock = AdminUtil.numberOrNull(f.stock);
        const originalPrice = AdminUtil.numberOrNull(f.originalPrice);
        const hue = AdminUtil.numberOrNull(f.hue);
        if (price == null || price <= 0) return this.$root.toast('价格必须大于 0');
        if (!Number.isInteger(stock) || stock < 0) return this.$root.toast('库存必须是非负整数');
        if (hue == null || !Number.isInteger(hue) || hue < 0 || hue > 360) return this.$root.toast('色相必须是 0~360 的整数');
        const payload = {
          name, spec: (f.spec || '默认').trim() || '默认', category,
          description: (f.description || '').trim() || null,
          detail: (f.detail || '').trim() || null,
          price,
          originalPrice: originalPrice == null || originalPrice === '' ? null : originalPrice,
          stock, hue, avatar: (f.avatar || '').trim() || null,
        };
        this.saving = true;
        try {
          if (this.editingId) await AdminAPI.updateMallProduct(this.editingId, payload);
          else await AdminAPI.createMallProduct(payload);
          this.editOpen = false;
          this.$root.toast(this.editingId ? '商品已更新' : '商品已创建');
          await this.loadList();
        } catch (e) { this.$root.toast(e.message || '保存失败'); }
        finally { this.saving = false; }
      },
      askDelete(p) {
        this.deleteDlg = { product: p, title: '删除商品', message: '删除后不可恢复；如果商品已被订单、购物车、秒杀活动、评价或收藏引用，服务端会拒绝删除。确认删除「' + p.name + '」？' };
      },
      async reindexSearch() {
        if (this.reindexing) return;
        this.reindexing = true;
        try {
          const count = await AdminAPI.reindexProducts();
          this.$root.toast('搜索索引重建完成，共 ' + Number(count || 0) + ' 个商品');
        } catch (e) {
          this.$root.toast(e.message || '搜索索引重建失败');
        } finally {
          this.reindexing = false;
        }
      },
      async submitDelete() {
        if (this.deleting || !this.deleteDlg) return;
        this.deleting = true;
        try {
          await AdminAPI.deleteMallProduct(this.deleteDlg.product.id);
          this.$root.toast('商品已删除');
          this.deleteDlg = null;
          await this.loadList();
        } catch (e) { this.$root.toast(e.message || '删除失败'); }
        finally { this.deleting = false; }
      },
    },
    template: `<div class="admin-page">
      <div class="admin-page-head"><div><h1>商品管理</h1><p>管理在售商品、定价与库存。调价不影响已有订单。</p></div>
        <div class="admin-alert-actions" v-if="canManage()">
          <button class="admin-btn" :disabled="reindexing" @click="reindexSearch">{{ reindexing ? '重建中…' : '重建搜索索引' }}</button>
          <button class="admin-btn primary" @click="openCreate"><admin-icon name="plus"/>新增商品</button>
        </div></div>
      <div class="admin-filter">
        <input type="search" v-model.trim="keyword" placeholder="搜索商品名/规格/分类" aria-label="搜索商品名/规格/分类" @keyup.enter="search">
        <input v-model.trim="category" placeholder="分类筛选" aria-label="分类筛选" @keyup.enter="search">
        <button class="admin-btn" :disabled="loading" @click="search"><admin-icon name="search"/>搜索</button><button class="admin-btn ghost" @click="resetFilter">重置</button>
      </div>
      <div v-if="error" class="admin-error" role="alert">{{ error }} <button class="admin-link" @click="loadList">重试</button></div>
      <div v-if="loading && !list.length" class="admin-empty">商品加载中…</div>
      <div v-else-if="!list.length" class="admin-empty">暂无商品</div>
      <div v-else class="table-scroll"><table v-columns class="admin-table">
        <thead><tr><th>商品</th><th>分类与规格</th><th>售价 / 原价</th><th>库存</th><th>销量</th><th>更新时间</th><th>操作</th></tr></thead>
        <tbody><tr v-for="p in list" :key="p.id">
          <td><div class="product-name">
            <span class="product-image"><admin-icon name="products"/>
              <img v-if="p.avatar" :key="p.avatar" :src="p.avatar" alt="" loading="lazy" referrerpolicy="no-referrer" @error="$event.target.hidden=true">
            </span>
            <div>{{ p.name }}<div class="admin-muted">#{{ p.id }}</div></div>
          </div></td>
          <td>{{ p.category }}<div class="admin-muted">{{ p.spec }}</div></td>
          <td><strong>¥{{ p.price }}</strong><div class="admin-muted">{{ p.originalPrice == null ? '—' : '¥' + p.originalPrice }}</div></td>
          <td><span :class="{'admin-badge frozen': p.stock === 0}">{{ p.stock === 0 ? '售罄' : p.stock }}</span></td><td>{{ p.sales }}</td><td class="time-cell">{{ $fmtTime(p.updatedAt) }}</td>
          <td><button v-if="canManage()" class="admin-btn small" @click="openEdit(p)">编辑</button>
            <button v-if="canManage()" class="admin-btn small danger" @click="askDelete(p)">删除</button></td>
        </tr></tbody>
      </table></div>
      <div class="admin-pager" v-if="total > 0"><span>共 {{ total }} 条 · 第 {{ page }} / {{ totalPages }} 页</span>
        <button class="admin-btn small" :disabled="page <= 1 || loading" @click="changePage(-1)">上一页</button>
        <button class="admin-btn small" :disabled="page >= totalPages || loading" @click="changePage(1)">下一页</button>
      </div>

      <div v-if="editOpen" v-layer class="admin-mask" @click.self="closeEdit"><div class="admin-modal wide" role="dialog">
        <div class="admin-modal-head"><h2>{{ editingId ? '编辑商品' : '新增商品' }}</h2><button class="admin-x" :disabled="saving" @click="closeEdit">×</button></div>
        <h3 class="fieldset-title">基本信息</h3>
        <div class="admin-form-grid">
          <label class="admin-field wide"><span>商品名称</span><input v-model.trim="form.name" maxlength="100" :disabled="saving"></label>
          <label class="admin-field"><span>规格</span><input v-model.trim="form.spec" maxlength="50" :disabled="saving"></label>
          <label class="admin-field"><span>分类</span><input v-model.trim="form.category" maxlength="20" :disabled="saving"></label>
          <h3 class="fieldset-title">定价与库存</h3>
          <label class="admin-field"><span>售价（元）</span><input v-model="form.price" type="number" min="0" step="0.01" :disabled="saving"></label>
          <label class="admin-field"><span>原价（元，可选）</span><input v-model="form.originalPrice" type="number" min="0" step="0.01" :disabled="saving"></label>
          <label class="admin-field"><span>库存</span><input v-model="form.stock" type="number" min="0" step="1" :disabled="saving"></label>
          <label class="admin-field"><span>占位色相（0~360）</span><input v-model="form.hue" type="number" min="0" max="360" step="1" :disabled="saving"></label>
          <h3 class="fieldset-title">图文介绍</h3>
          <label class="admin-field wide"><span>图片地址</span><input v-model.trim="form.avatar" maxlength="255" placeholder="可选，https://..." :disabled="saving"></label>
          <label class="admin-field wide"><span>商品描述 <small>{{ form.description.length }} / 1000</small></span><textarea v-model="form.description" maxlength="1000" rows="3" placeholder="面向顾客的简短描述，例如核心卖点、适用场景" :disabled="saving"></textarea></label>
          <label class="admin-field wide"><span>商品详情 <small>{{ form.detail.length }} / 10000</small></span><textarea v-model="form.detail" maxlength="10000" rows="5" placeholder="商品详情、参数或使用说明" :disabled="saving"></textarea></label>
        </div>
        <div class="admin-note">库存调整会影响新订单。秒杀库存请前往「秒杀活动」调整。</div>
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
