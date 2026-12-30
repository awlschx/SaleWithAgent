/* 管理员控制台：首页轮播图管理。 */
(function () {
  const components = window.AdminComponents = window.AdminComponents || {};

  components.AdminBanners = {
    data: () => ({
      list: [], loading: false, error: '',
      editOpen: false, editingId: null, saving: false, form: null,
      deleteDlg: null, deleting: false,
    }),
    mounted() { this.loadList(); },
    computed: {
      targetHint() {
        return ({ CATEGORY: '分类名称', PRODUCT: '商品 ID', COUPON: '优惠券 ID', URL: 'https://…' })[this.form.linkType];
      },
    },
    methods: {
      canManage() { return this.$root.can('banners.manage'); },
      inputDateTime(v) { return v ? String(v).slice(0, 16) : ''; },
      async loadList() {
        if (this.loading) return;
        this.loading = true;
        this.error = '';
        try {
          this.list = await AdminAPI.banners();
        } catch (e) { this.list = []; this.error = e.message || '轮播图加载失败'; }
        finally { this.loading = false; }
      },
      openCreate() {
        this.editingId = null;
        this.form = {
          title: '', description: '', buttonText: '', bgColor: '#315bea', linkType: 'CATEGORY',
          linkTarget: '', sort: 0, enabled: 1, startAt: '', endAt: '', image: '',
        };
        this.editOpen = true;
      },
      openEdit(b) {
        this.editingId = b.id;
        this.form = {
          title: b.title || '', description: b.description || '', buttonText: b.buttonText || '',
          bgColor: b.bgColor || '#315bea', linkType: (b.linkType || 'CATEGORY').toUpperCase(), linkTarget: b.linkTarget || '',
          sort: b.sort == null ? 0 : b.sort, enabled: b.enabled == null ? 1 : b.enabled,
          startAt: this.inputDateTime(b.startAt), endAt: this.inputDateTime(b.endAt), image: b.image || '',
        };
        this.editOpen = true;
      },
      closeEdit() { if (!this.saving) this.editOpen = false; },
      async submitEdit() {
        if (this.saving || !this.form) return;
        const f = this.form;
        if (!(f.title || '').trim()) return this.$root.toast('请填写主标题');
        if (!this.targetHint) return this.$root.toast('请重新选择跳转类型');
        if (!(f.linkTarget || '').trim()) return this.$root.toast('请填写跳转目标');
        if (f.startAt && f.endAt && new Date(f.endAt).getTime() <= new Date(f.startAt).getTime()) {
          return this.$root.toast('结束时间必须晚于开始时间');
        }
        const sort = AdminUtil.numberOrNull(f.sort);
        if (!Number.isInteger(sort)) return this.$root.toast('排序必须是整数');
        const payload = {
          title: f.title.trim(), description: (f.description || '').trim() || null,
          buttonText: (f.buttonText || '').trim() || null, bgColor: (f.bgColor || '').trim() || null,
          linkType: f.linkType, linkTarget: f.linkTarget.trim(), sort, enabled: f.enabled,
          startAt: f.startAt ? AdminUtil.toApiDateTime(f.startAt) : null,
          endAt: f.endAt ? AdminUtil.toApiDateTime(f.endAt) : null,
          image: (f.image || '').trim() || null,
        };
        this.saving = true;
        try {
          if (this.editingId) await AdminAPI.updateBanner(this.editingId, payload);
          else await AdminAPI.createBanner(payload);
          this.editOpen = false;
          this.$root.toast(this.editingId ? '轮播图已更新' : '轮播图已创建');
          await this.loadList();
        } catch (e) { this.$root.toast(e.message || '保存失败'); }
        finally { this.saving = false; }
      },
      askDelete(b) {
        this.deleteDlg = { banner: b, title: '删除轮播图', message: '删除后首页将不再展示该轮播。确认删除「' + b.title + '」？' };
      },
      async submitDelete() {
        if (this.deleting || !this.deleteDlg) return;
        this.deleting = true;
        try {
          await AdminAPI.deleteBanner(this.deleteDlg.banner.id);
          this.$root.toast('轮播图已删除');
          this.deleteDlg = null;
          await this.loadList();
        } catch (e) { this.$root.toast(e.message || '删除失败'); }
        finally { this.deleting = false; }
      },
    },
    template: `<div class="admin-page">
      <div class="admin-page-head"><div><h1>轮播图管理</h1><p>启用后按设定时间展示，排序数字越小越靠前。</p></div>
        <button v-if="canManage()" class="admin-btn primary" @click="openCreate"><admin-icon name="plus"/>新增轮播图</button></div>
      <div v-if="error" class="admin-error" role="alert">{{ error }} <button class="admin-link" @click="loadList">重试</button></div>
      <div v-if="loading && !list.length" class="admin-empty">轮播图加载中…</div>
      <div v-else-if="!list.length" class="admin-empty">暂无轮播图</div>
      <div v-else class="table-scroll"><table v-columns class="admin-table">
        <thead><tr><th>ID</th><th>主标题</th><th>跳转</th><th>排序</th><th>状态</th><th>展示时间</th><th>操作</th></tr></thead>
        <tbody><tr v-for="b in list" :key="b.id">
          <td>{{ b.id }}</td><td><i class="banner-color" :style="{backgroundColor:b.bgColor}" aria-hidden="true"></i>{{ b.title }}<div class="admin-muted">{{ b.description || '' }}</div></td>
          <td><code>{{ b.linkType }}</code> → {{ b.linkTarget }}</td><td>{{ b.sort }}</td>
          <td><span class="admin-badge" :class="b.enabled === 1 ? 'normal' : 'frozen'">{{ b.enabled === 1 ? '启用' : '禁用' }}</span></td>
          <td class="time-cell">{{ $fmtTime(b.startAt) }}<br>{{ $fmtTime(b.endAt) }}</td>
          <td><button v-if="canManage()" class="admin-btn small" @click="openEdit(b)">编辑</button>
            <button v-if="canManage()" class="admin-btn small danger" @click="askDelete(b)">删除</button></td>
        </tr></tbody>
      </table></div>

      <div v-if="editOpen" v-layer class="admin-mask" @click.self="closeEdit"><div class="admin-modal wide" role="dialog">
        <div class="admin-modal-head"><h2>{{ editingId ? '编辑轮播图' : '新增轮播图' }}</h2><button class="admin-x" :disabled="saving" @click="closeEdit">×</button></div>
        <div class="admin-form-grid">
          <label class="admin-field wide"><span>主标题</span><input v-model.trim="form.title" maxlength="50" :disabled="saving"></label>
          <label class="admin-field"><span>副标题</span><input v-model.trim="form.description" maxlength="100" :disabled="saving"></label>
          <label class="admin-field"><span>按钮文案</span><input v-model.trim="form.buttonText" maxlength="20" :disabled="saving"></label>
          <label class="admin-field"><span>背景色</span><input v-model.trim="form.bgColor" maxlength="20" placeholder="#315bea" :disabled="saving"></label>
          <label class="admin-field"><span>跳转类型</span><select v-model="form.linkType" :disabled="saving">
            <option v-if="!targetHint" :value="form.linkType" disabled>{{ form.linkType }}（原有配置）</option>
            <option value="CATEGORY">商品分类</option><option value="PRODUCT">指定商品</option>
            <option value="COUPON">优惠券</option><option value="URL">外部链接</option>
          </select></label>
          <div v-if="!targetHint" class="admin-note">当前跳转类型已不支持编辑，保存前请选择新的跳转类型与目标。</div>
          <label class="admin-field"><span>跳转目标</span><input v-model.trim="form.linkTarget" maxlength="100" :placeholder="targetHint" :disabled="saving"></label>
          <label class="admin-field"><span>排序</span><input v-model="form.sort" type="number" step="1" :disabled="saving"></label>
          <label class="admin-field"><span>启用状态</span><select v-model="form.enabled" :disabled="saving"><option :value="1">启用</option><option :value="0">禁用</option></select></label>
          <label class="admin-field"><span>开始时间（可选）</span><input type="datetime-local" v-model="form.startAt" :disabled="saving"></label>
          <label class="admin-field"><span>结束时间（可选）</span><input type="datetime-local" v-model="form.endAt" :disabled="saving"></label>
          <label class="admin-field wide"><span>图片地址</span><input v-model.trim="form.image" maxlength="512" placeholder="可选，https://..." :disabled="saving"></label>
        </div>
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
