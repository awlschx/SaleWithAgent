/* 管理员控制台：秒杀活动列表、创建、详情、冻结/解冻、库存调整、对账触发。 */
(function () {
  const components = window.AdminComponents = window.AdminComponents || {};

  components.AdminActivities = {
    data: () => ({
      list: [], total: 0, page: 1, size: 10, status: 'all', keyword: '',
      loading: false, error: '',
      products: [], productsLoading: false, productsLoaded: false,
      createOpen: false, creating: false, form: null,
      detailOpen: false, detailId: null, detail: null, detailLoading: false, detailError: '', detailBusy: '',
      reconcileResult: null,
      adjustOpen: false, adjustTarget: null, adjustForm: { delta: 1, remark: '' }, adjusting: false,
      confirmDlg: null, confirmBusy: false,
    }),
    computed: {
      totalPages() { return Math.max(1, Math.ceil(this.total / this.size)); },
      submittingDetail() { return !!this.detailBusy; },
    },
    mounted() { this.loadList(); },
    methods: {
      fmtTime(v) { return AdminUtil.fmtTime(v); },
      statusText(a) { return { 0: '未开始', 1: '进行中', 2: '已结束' }[a.status] || ('状态 ' + a.status); },
      frozenText(a) { return a.frozen === 1 ? '已冻结' : '正常'; },
      async loadList() {
        if (this.loading) return;
        this.loading = true;
        this.error = '';
        try {
          const res = await AdminAPI.activities({
            page: this.page, size: this.size,
            status: this.status === 'all' ? '' : this.status,
            keyword: this.keyword.trim(),
          });
          const items = Array.isArray(res) ? res : ((res && res.items) || []);
          this.list = items;
          this.total = Array.isArray(res) ? items.length : Number((res && res.total) || items.length);
        } catch (e) {
          this.list = [];
          this.total = 0;
          this.error = e.message || '活动列表加载失败';
        } finally {
          this.loading = false;
        }
      },
      search() { this.page = 1; this.loadList(); },
      resetFilter() { this.status = 'all'; this.keyword = ''; this.page = 1; this.loadList(); },
      changePage(delta) {
        const next = this.page + delta;
        if (next < 1 || next > this.totalPages) return;
        this.page = next;
        this.loadList();
      },
      async ensureProducts() {
        if (this.productsLoaded || this.productsLoading) return;
        this.productsLoading = true;
        try {
          const res = await AdminAPI.products({ page: 1, size: 200 });
          this.products = Array.isArray(res) ? res : ((res && res.items) || []);
          this.productsLoaded = true;
        } catch (e) {
          this.products = [];
        } finally {
          this.productsLoading = false;
        }
      },
      newForm() { return { name: '', startAt: '', endAt: '', products: [] }; },
      openCreate() {
        this.createOpen = true;
        this.form = this.newForm();
        this.addProductRow();
        this.ensureProducts();
      },
      closeCreate() { if (!this.creating) this.createOpen = false; },
      addProductRow() {
        if (!this.form) return;
        if (this.form.products.length >= 100) return this.$root.toast('活动商品最多 100 个');
        this.form.products.push({ productId: '', seckillPrice: '', stock: 1, perUserLimit: 1 });
      },
      removeProductRow(index) { if (!this.creating) this.form.products.splice(index, 1); },
      isSelected(productId, index) {
        return !!this.form && this.form.products.some((row, i) =>
          i !== index && String(row.productId) === String(productId));
      },
      productById(id) { return this.products.find(p => String(p.id) === String(id)); },
      onProductChange(row) {
        const p = this.productById(row.productId);
        if (p && (row.seckillPrice === '' || row.seckillPrice == null)) row.seckillPrice = p.price;
      },
      buildCreatePayload() {
        const f = this.form;
        if (!f) throw new Error('表单未初始化');
        const name = (f.name || '').trim();
        if (!name) throw new Error('请填写活动名称');
        if (name.length > 64) throw new Error('活动名称不能超过 64 字');
        if (!f.startAt || !f.endAt) throw new Error('请选择活动开始/结束时间');
        if (new Date(f.endAt).getTime() <= new Date(f.startAt).getTime()) throw new Error('结束时间必须晚于开始时间');
        if (!f.products.length) throw new Error('至少添加一个活动商品');
        const seen = new Set();
        const products = f.products.map((row, index) => {
          const productId = AdminUtil.numberOrNull(row.productId);
          const seckillPrice = AdminUtil.numberOrNull(row.seckillPrice);
          const stock = AdminUtil.numberOrNull(row.stock);
          const perUserLimit = AdminUtil.numberOrNull(row.perUserLimit);
          if (!productId || productId <= 0) throw new Error('第 ' + (index + 1) + ' 行商品未选择');
          if (seen.has(productId)) throw new Error('商品 #' + productId + ' 重复添加');
          seen.add(productId);
          if (seckillPrice == null || seckillPrice < 0) throw new Error('第 ' + (index + 1) + ' 行秒杀价不合法');
          if (!Number.isInteger(stock) || stock <= 0) throw new Error('第 ' + (index + 1) + ' 行活动库存必须为正整数');
          if (!Number.isInteger(perUserLimit) || perUserLimit <= 0) throw new Error('第 ' + (index + 1) + ' 行限购数必须为正整数');
          return { productId, seckillPrice, stock, perUserLimit };
        });
        return {
          requestId: AdminAPI.newRequestId(),
          name,
          startAt: AdminUtil.toApiDateTime(f.startAt),
          endAt: AdminUtil.toApiDateTime(f.endAt),
          products,
        };
      },
      async submitCreate() {
        if (this.creating) return;
        let payload;
        try { payload = this.buildCreatePayload(); }
        catch (e) { return this.$root.toast(e.message); }
        this.creating = true;
        try {
          const created = await AdminAPI.createActivity(payload);
          this.createOpen = false;
          this.$root.toast('活动已创建并预热');
          this.page = 1;
          await this.loadList();
          if (created && created.id) this.openDetail({ id: created.id });
        } catch (e) {
          this.$root.toast(e.message || '活动创建失败');
        } finally {
          this.creating = false;
        }
      },
      openDetail(a) {
        this.detailOpen = true;
        this.detailId = a.id;
        this.detail = null;
        this.detailError = '';
        this.reconcileResult = null;
        this.loadDetail(a.id);
      },
      async loadDetail(id) {
        this.detailLoading = true;
        this.detailError = '';
        try {
          this.detail = await AdminAPI.activity(id);
        } catch (e) {
          this.detailError = e.message || '活动详情加载失败';
        } finally {
          this.detailLoading = false;
        }
      },
      closeDetail() { if (!this.detailBusy) this.detailOpen = false; },
      askFreeze(freeze) {
        if (!this.detail) return;
        if (!freeze && this.detail.openDiffCount > 0) {
          this.$root.toast('存在 未处理对账差异，必须先处理并 resolve 后才能解冻');
          return;
        }
        const action = freeze ? '冻结' : '解冻';
        this.confirmDlg = {
          kind: 'freeze', freeze, activityId: this.detail.id,
          title: action + '活动',
          message: freeze
            ? '冻结后只阻止新提交，已在途/订单/支付/释放任务继续运行。确认冻结「' + this.detail.name + '」？'
            : '解冻后活动恢复新提交，但必须确认 未处理对账差异已经处理。确认解冻「' + this.detail.name + '」？',
        };
      },
      askEnd() {
        if (!this.detail) return;
        this.confirmDlg = {
          kind: 'end', activityId: this.detail.id,
          title: '提前结束活动',
          message: '提前结束会立即回收 Redis 活动池剩余库存、退回商品库存、关闭全部待支付订单并写入台账，活动状态变为已结束且不可恢复。确认提前结束「' + this.detail.name + '」？',
        };
      },
      askAdjust(product) {
        if (!this.detail) return;
        this.adjustTarget = product;
        this.adjustForm = { delta: 1, remark: '' };
        this.adjustOpen = true;
      },
      closeAdjust() { if (!this.adjusting) this.adjustOpen = false; },
      async submitAdjust() {
        if (this.adjusting || !this.detail || !this.adjustTarget) return;
        const delta = AdminUtil.numberOrNull(this.adjustForm.delta);
        if (!Number.isInteger(delta) || delta === 0) return this.$root.toast('调整量必须是非零整数');
        this.adjusting = true;
        try {
          const updated = await AdminAPI.adjustStock(this.detail.id, this.adjustTarget.productId, {
            requestId: AdminAPI.newRequestId(),
            delta,
            remark: (this.adjustForm.remark || '').trim(),
          });
          this.detail = updated;
          this.adjustOpen = false;
          this.adjustTarget = null;
          this.$root.toast('库存调整成功');
          await this.loadList();
        } catch (e) {
          this.$root.toast(e.message || '库存调整失败');
        } finally {
          this.adjusting = false;
        }
      },
      async reconcile() {
        if (!this.detail || this.detailBusy) return;
        this.detailBusy = 'reconcile';
        this.reconcileResult = null;
        try {
          const result = await AdminAPI.reconcile(this.detail.id);
          this.reconcileResult = result;
          this.$root.toast('对账完成，新增差异 ' + result.newDiffCount + '，未处理差异 ' + result.openDiffCount);
          this.detail = await AdminAPI.activity(this.detail.id);
          await this.loadList();
        } catch (e) {
          this.$root.toast(e.message || '对账失败');
        } finally {
          this.detailBusy = '';
        }
      },
      confirmExecute() {
        if (!this.confirmDlg || this.confirmBusy) return;
        this.confirmBusy = true;
        const dlg = this.confirmDlg;
        const run = async () => {
          this.detailBusy = dlg.kind === 'end' ? 'end' : 'freeze';
          try {
            let updated;
            if (dlg.kind === 'end') {
              updated = await AdminAPI.endActivity(dlg.activityId, AdminAPI.newRequestId());
            } else {
              updated = dlg.freeze
                ? await AdminAPI.freezeActivity(dlg.activityId, AdminAPI.newRequestId())
                : await AdminAPI.unfreezeActivity(dlg.activityId, AdminAPI.newRequestId());
            }
            if (this.detail && this.detail.id === dlg.activityId) this.detail = updated;
            this.$root.toast(dlg.kind === 'end' ? '活动已提前结束' : (dlg.freeze ? '活动已冻结' : '活动已解冻'));
            await this.loadList();
          } finally {
            this.detailBusy = '';
          }
        };
        run().catch(e => this.$root.toast(e.message || '操作失败'))
          .finally(() => { this.confirmBusy = false; this.confirmDlg = null; });
      },
      productTitle(product) {
        const name = product.productName || ('商品 #' + product.productId);
        return product.productSpec ? name + ' · ' + product.productSpec : name;
      },
    },
    template: `<div class="admin-page">
      <div class="admin-page-head">
        <div><h1>秒杀活动</h1><p>创建活动会占用商品库存，解冻前请先核对差异。</p></div>
        <button v-if="$root.can('activities.manage')" class="admin-btn primary" @click="openCreate"><admin-icon name="plus"/>创建活动</button>
      </div>
      <div class="admin-filter">
        <select aria-label="状态" v-model="status" @change="search">
          <option value="all">全部状态</option><option value="0">未开始</option><option value="1">进行中</option><option value="2">已结束</option>
        </select>
        <input type="search" v-model.trim="keyword" placeholder="搜索活动名称" aria-label="搜索活动名称" @keyup.enter="search">
        <button class="admin-btn" :disabled="loading" @click="search"><admin-icon name="search"/>搜索</button>
        <button class="admin-btn ghost" @click="resetFilter">重置</button>
      </div>
      <div v-if="error" class="admin-error" role="alert">{{ error }} <button class="admin-link" @click="loadList">重试</button></div>
      <div v-if="loading && !list.length" class="admin-empty">活动加载中…</div>
      <div v-else-if="!list.length" class="admin-empty">暂无秒杀活动</div>
      <div v-else class="table-scroll"><table v-columns class="admin-table">
        <thead><tr><th>ID</th><th>活动名称</th><th>时间窗口</th><th>状态</th><th>冻结</th><th>商品数</th><th>操作</th></tr></thead>
        <tbody>
          <tr v-for="a in list" :key="a.id">
            <td>{{ a.id }}</td>
            <td>{{ a.name }}</td>
            <td class="time-cell">{{ fmtTime(a.startAt) }}<br>至 {{ fmtTime(a.endAt) }}</td>
            <td><span class="admin-badge" :class="'st-' + a.status">{{ statusText(a) }}</span></td>
            <td><span class="admin-badge" :class="a.frozen === 1 ? 'frozen' : 'normal'">{{ frozenText(a) }}</span></td>
            <td>{{ (a.products || []).length }}</td>
            <td><button class="admin-btn small" @click="openDetail(a)">详情</button></td>
          </tr>
        </tbody>
      </table></div>
      <div class="admin-pager" v-if="total > 0">
        <span>共 {{ total }} 条 · 第 {{ page }} / {{ totalPages }} 页</span>
        <button class="admin-btn small" :disabled="page <= 1 || loading" @click="changePage(-1)">上一页</button>
        <button class="admin-btn small" :disabled="page >= totalPages || loading" @click="changePage(1)">下一页</button>
      </div>

      <div v-if="createOpen" v-layer class="admin-mask" @click.self="closeCreate">
        <div class="admin-modal wide" role="dialog" aria-label="创建秒杀活动">
          <div class="admin-modal-head"><h2>创建秒杀活动</h2><button class="admin-x" :disabled="creating" @click="closeCreate">×</button></div>
          <div class="admin-form-grid">
            <label class="admin-field wide"><span>活动名称</span><input v-model.trim="form.name" maxlength="64" placeholder="例如 双十二限时秒杀" :disabled="creating"></label>
            <label class="admin-field"><span>开始时间</span><input type="datetime-local" v-model="form.startAt" :disabled="creating"></label>
            <label class="admin-field"><span>结束时间</span><input type="datetime-local" v-model="form.endAt" :disabled="creating"></label>
          </div>
          <div class="admin-panel-head" style="margin-top:14px">
            <h3>活动商品</h3>
            <button class="admin-btn small" :disabled="creating" @click="addProductRow">添加商品</button>
          </div>
          <div v-if="productsLoading" class="admin-muted">正在加载商品列表…</div>
          <div v-if="!productsLoaded && !productsLoading" class="admin-muted">商品列表未加载成功，可直接使用下方商品 ID 输入框。</div>
          <div class="activity-line" v-for="(row,index) in (form.products || [])" :key="index">
            <label class="admin-field">
              <span>商品 {{ index+1 }}</span>
              <select v-if="products.length" v-model="row.productId" :disabled="creating" @change="onProductChange(row)">
                <option value="">请选择商品</option>
                <option v-for="p in products" :key="p.id" :value="p.id" :disabled="isSelected(p.id,index)">{{ p.name }}（库存 {{ p.stock }}，¥{{ p.price }}）</option>
              </select>
              <input v-else v-model="row.productId" type="number" min="1" placeholder="商品 ID" :disabled="creating">
            </label>
            <label class="admin-field"><span>秒杀价</span><input v-model="row.seckillPrice" type="number" min="0" step="0.01" placeholder="秒杀价" :disabled="creating"></label>
            <label class="admin-field"><span>活动库存</span><input v-model="row.stock" type="number" min="1" step="1" :disabled="creating"></label>
            <label class="admin-field"><span>每人限购</span><input v-model="row.perUserLimit" type="number" min="1" step="1" :disabled="creating"></label>
            <button class="admin-btn danger" :disabled="creating" @click="removeProductRow(index)">删除</button>
          </div>
          <div class="admin-muted" style="margin-top:8px">创建后，活动商品将从普通库存中划出相应数量。</div>
          <div class="admin-modal-actions">
            <button class="admin-btn" :disabled="creating" @click="closeCreate">取消</button>
            <button class="admin-btn primary" :disabled="creating" @click="submitCreate">{{ creating ? '创建中…' : '创建并预热' }}</button>
          </div>
        </div>
      </div>

      <div v-if="detailOpen" v-layer class="admin-mask" @click.self="closeDetail">
        <div class="admin-modal wide" role="dialog" aria-label="活动详情">
          <div class="admin-modal-head"><h2>活动详情</h2><button class="admin-x" :disabled="!!detailBusy" @click="closeDetail">×</button></div>
          <div v-if="detailLoading" class="admin-empty">活动详情加载中…</div>
          <div v-else-if="detailError" class="admin-error" role="alert">{{ detailError }} <button class="admin-link" @click="loadDetail(detailId)">重试</button></div>
          <template v-else-if="detail">
            <div class="admin-kv">
              <div><span>活动 ID</span><b>{{ detail.id }}</b></div>
              <div><span>活动名称</span><b>{{ detail.name }}</b></div>
              <div><span>状态</span><b>{{ statusText(detail) }} / {{ frozenText(detail) }}</b></div>
              <div><span>开始时间</span><b>{{ fmtTime(detail.startAt) }}</b></div>
              <div><span>结束时间</span><b>{{ fmtTime(detail.endAt) }}</b></div>
              <div><span>未处理对账差异</span><b>{{ detail.openDiffCount || 0 }}</b></div>
            </div>
            <div class="admin-actions-row">
              <button class="admin-btn small" :disabled="!!detailBusy" @click="loadDetail(detail.id)"><admin-icon name="refresh"/>刷新</button>
              <button v-if="$root.can('activities.manage')" class="admin-btn small danger" :disabled="!!detailBusy || detail.frozen === 1" @click="askFreeze(true)">冻结活动</button>
              <button v-if="$root.can('activities.manage')" class="admin-btn small" :disabled="!!detailBusy || detail.frozen !== 1 || detail.openDiffCount > 0" :title="detail.openDiffCount > 0 ? '存在 未处理对账差异，先处理差异后才能解冻' : ''" @click="askFreeze(false)">解冻活动</button>
              <button v-if="$root.can('reconcile.manage')" class="admin-btn small" :disabled="!!detailBusy" @click="reconcile">{{ detailBusy === 'reconcile' ? '对账中…' : '立即对账' }}</button>
              <button v-if="$root.can('activities.manage')" class="admin-btn small danger" :disabled="!!detailBusy || detail.status === 2" @click="askEnd">提前结束活动</button>
            </div>
            <div v-if="detail.openDiffCount > 0" class="admin-note">请先到「对账差异」处理 {{ detail.openDiffCount }} 条差异，再解冻活动。</div>
            <div v-if="reconcileResult" class="admin-panel" style="margin-top:10px">
              <div class="admin-panel-head"><h3>本次对账结果</h3></div>
              <div class="admin-kv">
                <div><span>新增差异</span><b>{{ reconcileResult.newDiffCount }}</b></div>
                <div><span>未处理差异</span><b>{{ reconcileResult.openDiffCount }}</b></div>
                <div><span>活动冻结</span><b>{{ reconcileResult.frozen ? '是' : '否' }}</b></div>
              </div>
            </div>
            <div class="admin-panel-head" style="margin-top:14px"><h3>活动商品</h3></div>
            <div class="table-scroll"><table class="admin-table compact">
              <thead><tr><th>商品</th><th>秒杀价</th><th>划出净额</th><th>Redis 活动池</th><th>商品库存</th><th>限购</th><th>操作</th></tr></thead>
              <tbody>
                <tr v-for="p in (detail.products || [])" :key="p.productId">
                  <td>{{ productTitle(p) }}<div class="admin-muted">#{{ p.productId }}</div></td>
                  <td>¥{{ p.seckillPrice }}</td>
                  <td>{{ p.carveStock }}</td>
                  <td>{{ p.redisPoolStock == null ? '未读取/不可用' : p.redisPoolStock }}</td>
                  <td>{{ p.productStock == null ? '-' : p.productStock }}</td>
                  <td>{{ p.perUserLimit }}</td>
                  <td><button v-if="$root.can('activities.manage')" class="admin-btn small" :disabled="!!detailBusy" @click="askAdjust(p)">调整库存</button></td>
                </tr>
              </tbody>
            </table></div>
            <div class="admin-muted" style="margin-top:8px">若活动池库存与划出净额不一致，请先对账再调整库存。</div>
          </template>
        </div>
      </div>

      <div v-if="adjustOpen && detail && adjustTarget" v-layer class="admin-mask top" @click.self="closeAdjust">
        <div class="admin-modal" role="dialog" aria-label="调整活动库存">
          <div class="admin-modal-head"><h2>调整活动库存</h2><button class="admin-x" :disabled="adjusting" @click="closeAdjust">×</button></div>
          <div class="admin-kv">
            <div><span>商品</span><b>{{ productTitle(adjustTarget) }}</b></div>
            <div><span>划出净额</span><b>{{ adjustTarget.carveStock }}</b></div>
            <div><span>Redis 活动池</span><b>{{ adjustTarget.redisPoolStock == null ? '未读取' : adjustTarget.redisPoolStock }}</b></div>
          </div>
          <div class="admin-form-grid" style="margin-top:12px">
            <label class="admin-field"><span>调整量（正数调入，负数退回）</span><input v-model="adjustForm.delta" type="number" step="1" :disabled="adjusting"></label>
            <label class="admin-field wide"><span>备注</span><input v-model.trim="adjustForm.remark" maxlength="180" placeholder="调整原因（最多 180 字）" :disabled="adjusting"></label>
          </div>
          <div class="admin-note">填正数会从商品库存划入活动池，填负数会从活动池退回可抢库存。活动结束后不能调整。</div>
          <div class="admin-modal-actions">
            <button class="admin-btn" :disabled="adjusting" @click="closeAdjust">取消</button>
            <button class="admin-btn primary" :disabled="adjusting" @click="submitAdjust">{{ adjusting ? '调整中…' : '确认调整' }}</button>
          </div>
        </div>
      </div>

      <div v-if="confirmDlg" v-layer class="admin-mask top" @click.self="confirmDlg = null">
        <div class="admin-modal" role="dialog">
          <div class="admin-modal-head"><h2>{{ confirmDlg.title }}</h2><button class="admin-x" :disabled="confirmBusy" @click="confirmDlg = null">×</button></div>
          <p>{{ confirmDlg.message }}</p>
          <div class="admin-modal-actions">
            <button class="admin-btn" :disabled="confirmBusy" @click="confirmDlg = null">取消</button>
            <button class="admin-btn danger" :disabled="confirmBusy" @click="confirmExecute">{{ confirmBusy ? '处理中…' : '确认' }}</button>
          </div>
        </div>
      </div>
    </div>`,
  };
})();
