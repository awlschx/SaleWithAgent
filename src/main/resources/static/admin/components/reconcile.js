/* 管理员控制台：对账差异查看、人工标记与活动对账触发。 */
(function () {
  const components = window.AdminComponents = window.AdminComponents || {};

  components.AdminReconcile = {
    data: () => ({
      diffs: [], status: 'OPEN', limit: 100, loading: false, error: '',
      activities: [], activityId: '', triggering: false, result: null,
      detailDlg: null, resolveDlg: null, resolveRemark: '', resolving: false,
    }),
    mounted() {
      this.loadActivities();
      this.loadDiffs();
    },
    methods: {
      fmtTime(v) { return AdminUtil.fmtTime(v); },
      async loadActivities() {
        try {
          const res = await AdminAPI.activities({ page: 1, size: 50, status: 'all' });
          this.activities = Array.isArray(res) ? res : ((res && res.items) || []);
        } catch (e) { this.activities = []; }
      },
      async loadDiffs() {
        if (this.loading) return;
        this.loading = true;
        this.error = '';
        try {
          this.diffs = await AdminAPI.diffs(this.status, this.limit);
        } catch (e) {
          this.diffs = [];
          this.error = e.message || '对账差异加载失败';
        } finally {
          this.loading = false;
        }
      },
      async trigger() {
        if (this.triggering) return;
        const id = Number(this.activityId);
        if (!id) return this.$root.toast('请选择要执行对账的活动');
        this.triggering = true;
        this.result = null;
        try {
          this.result = await AdminAPI.reconcile(id);
          this.$root.toast('对账完成，新增差异 ' + this.result.newDiffCount + '，待处理差异 ' + this.result.openDiffCount);
          await this.loadDiffs();
          await this.loadActivities();
        } catch (e) {
          this.$root.toast(e.message || '对账失败');
        } finally {
          this.triggering = false;
        }
      },
      openResolve(diff) {
        this.resolveDlg = diff;
        this.resolveRemark = '';
      },
      closeResolve() { if (!this.resolving) this.resolveDlg = null; },
      async submitResolve() {
        if (this.resolving || !this.resolveDlg) return;
        this.resolving = true;
        try {
          await AdminAPI.resolveDiff(this.resolveDlg.id, {
            requestId: AdminAPI.newRequestId(),
            remark: this.resolveRemark.trim(),
          });
          this.$root.toast('差异已标记为已处理，请到「秒杀活动」解冻');
          this.resolveDlg = null;
          await this.loadDiffs();
        } catch (e) {
          this.$root.toast(e.message || '差异处理失败');
        } finally {
          this.resolving = false;
        }
      },
      goActivities() { location.hash = '#activities'; },
    },
    template: `<div class="admin-page">
      <div class="admin-page-head">
        <div><h1>对账差异</h1><p>对账不修改库存。核对并处理差异后，请到「秒杀活动」手动解冻。</p></div>
        <button class="admin-btn" :disabled="loading" @click="loadDiffs"><admin-icon name="refresh"/>刷新</button>
      </div>
      <div v-if="$root.can('reconcile.manage')" class="admin-panel">
        <div class="admin-panel-head"><h2>活动对账</h2></div>
        <div class="admin-filter">
          <select aria-label="选择活动" v-model="activityId">
            <option value="">选择活动</option>
            <option v-for="a in activities" :key="a.id" :value="a.id">{{ a.id }} · {{ a.name }}（状态 {{ a.status }} / 冻结 {{ a.frozen }}）</option>
          </select>
          <button class="admin-btn primary" :disabled="triggering" @click="trigger">{{ triggering ? '对账中…' : '立即对账' }}</button>
        </div>
        <div v-if="result" class="admin-ok">
          新增差异 {{ result.newDiffCount }}，待处理差异 {{ result.openDiffCount }}，{{ result.frozen ? '活动已冻结，处理差异后可解冻' : '活动未冻结' }}。
        </div>
      </div>
      <div class="admin-filter">
        <select aria-label="状态" v-model="status" @change="loadDiffs">
          <option value="OPEN">待处理</option><option value="FIXED">已处理</option><option value="ALL">全部</option>
        </select>
        <button class="admin-btn" :disabled="loading" @click="loadDiffs">查询</button>
        <button class="admin-btn ghost" @click="goActivities">前往秒杀活动</button>
      </div>
      <div v-if="error" class="admin-error" role="alert">{{ error }} <button class="admin-link" @click="loadDiffs">重试</button></div>
      <div v-if="loading && !diffs.length" class="admin-empty">对账差异加载中…</div>
      <div v-else-if="!diffs.length" class="admin-empty">暂无对账差异</div>
      <div v-else class="table-scroll"><table v-columns class="admin-table">
        <thead><tr><th>ID</th><th>活动</th><th>商品</th><th>差异类型</th><th>状态</th><th>创建时间</th><th>操作</th></tr></thead>
        <tbody>
          <tr v-for="d in diffs" :key="d.id">
            <td>{{ d.id }}</td>
            <td>{{ d.activityId }}</td>
            <td>{{ d.productId }}</td>
            <td><code>{{ d.diffType }}</code></td>
            <td><span class="admin-badge" :class="d.status === 'OPEN' ? 'frozen' : 'normal'">{{ d.status }}</span></td>
            <td>{{ fmtTime(d.createdAt) }}</td>
            <td>
              <button class="admin-btn small" @click="detailDlg = d">查看证据</button>
              <button v-if="d.status === 'OPEN' && $root.can('reconcile.manage')" class="admin-btn small primary" @click="openResolve(d)">标记已处理</button>
            </td>
          </tr>
        </tbody>
      </table></div>

      <div v-if="detailDlg" v-layer class="admin-mask" @click.self="detailDlg = null">
        <div class="admin-modal wide" role="dialog" aria-label="对账差异证据">
          <div class="admin-modal-head"><h2>差异证据 #{{ detailDlg.id }}</h2><button class="admin-x" @click="detailDlg = null">×</button></div>
          <div class="admin-kv">
            <div><span>活动</span><b>{{ detailDlg.activityId }}</b></div>
            <div><span>商品</span><b>{{ detailDlg.productId }}</b></div>
            <div><span>类型</span><b>{{ detailDlg.diffType }}</b></div>
            <div><span>状态</span><b>{{ detailDlg.status }}</b></div>
          </div>
          <div class="admin-json-grid">
            <div><h3>期望值 expected</h3><pre>{{ $jsonPretty(detailDlg.expectedJson) }}</pre></div>
            <div><h3>实际值 actual</h3><pre>{{ $jsonPretty(detailDlg.actualJson) }}</pre></div>
          </div>
          <div class="admin-modal-actions">
            <button class="admin-btn" @click="detailDlg = null">关闭</button>
          </div>
        </div>
      </div>

      <div v-if="resolveDlg" v-layer class="admin-mask top" @click.self="closeResolve">
        <div class="admin-modal" role="dialog" aria-label="处理对账差异">
          <div class="admin-modal-head"><h2>标记差异已处理 #{{ resolveDlg.id }}</h2><button class="admin-x" :disabled="resolving" @click="closeResolve">×</button></div>
          <p>确认差异已经人工核对/修复？该操作只把差异标记为 FIXED，不会自动修复库存，也不会自动解冻活动。</p>
          <label class="admin-field wide"><span>处理备注</span><input v-model.trim="resolveRemark" maxlength="180" placeholder="处理说明（最多 180 字）" :disabled="resolving"></label>
          <div class="admin-modal-actions">
            <button class="admin-btn" :disabled="resolving" @click="closeResolve">取消</button>
            <button class="admin-btn primary" :disabled="resolving" @click="submitResolve">{{ resolving ? '提交中…' : '确认已处理' }}</button>
          </div>
        </div>
      </div>
    </div>`,
  };
})();
