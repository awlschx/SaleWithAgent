/* 管理员控制台：失败事件（Outbox FAILED / Kafka DLT）查询、一致性校验、人工重放与审计。 */
(function () {
  const components = window.AdminComponents = window.AdminComponents || {};

  components.AdminFailures = {
    data: () => ({
      list: [], total: 0, page: 1, size: 20, status: 'OPEN', source: '',
      loading: false, error: '', auto: true,
    }),
    computed: {
      totalPages() { return Math.max(1, Math.ceil(this.total / this.size)); },
    },
    mounted() {
      this.loadList();
      this.timer = setInterval(() => {
        if (this.auto && !this.loading) this.loadList(true);
      }, 15000);
    },
    beforeUnmount() { clearInterval(this.timer); },
    methods: {
      canManage() { return this.$root.can('alerts.manage'); },
      async loadList(silent = false) {
        if (this.loading) return;
        this.loading = true;
        if (!silent) this.error = '';
        try {
          const res = await AdminAPI.failures({
            status: this.status || 'ALL',
            source: this.source || undefined,
            page: this.page, size: this.size,
          });
          const items = Array.isArray(res) ? res : ((res && res.items) || []);
          this.list = items;
          this.total = Array.isArray(res) ? items.length : Number((res && res.total) || items.length);
        } catch (e) {
          if (!silent) this.error = e.message || '失败事件加载失败';
        } finally {
          this.loading = false;
        }
      },
      search() { this.page = 1; this.loadList(); },
      resetFilter() { this.status = 'OPEN'; this.source = ''; this.page = 1; this.loadList(); },
      changePage(delta) {
        const next = this.page + delta;
        if (next < 1 || next > this.totalPages) return;
        this.page = next;
        this.loadList();
      },
      sourceText(s) { return s === 'OUTBOX' ? 'Outbox FAILED' : (s === 'KAFKA_DLT' ? 'Kafka DLT' : s); },
      statusText(s) {
        return ({ OPEN: '待处理', REPLAYED: '已重放', RESOLVED: '已闭环', IGNORED: '已忽略' })[s] || s;
      },
      async check(row) {
        if (row._checking) return;
        row._checking = true;
        try {
          const res = await AdminAPI.failureConsistency(row.id);
          row.consistencyStatus = res.consistencyStatus;
          row.consistencyDetail = res.consistencyDetail || {};
          this.$root.toast('一致性校验完成：' + (res.consistencyStatus || 'UNKNOWN'));
        } catch (e) { this.$root.toast(e.message || '一致性校验失败'); }
        finally { row._checking = false; }
      },
      async replay(row) {
        if (!this.canManage() || row._replaying) return;
        if (!['OPEN', 'REPLAYED'].includes(row.status)) return this.$root.toast('当前状态不可重放');
        row._replaying = true;
        try {
          await AdminAPI.replayFailure(row.id, AdminAPI.newRequestId());
          this.$root.toast('重放请求已受理，结果以失败事件状态/审计为准');
          await this.loadList();
        } catch (e) { this.$root.toast(e.message || '重放失败'); }
        finally { row._replaying = false; }
      },
    },
    template: `<div class="admin-page">
      <div class="admin-page-head">
        <div><h1>故障恢复</h1><p>检查 Outbox 与 Kafka 投递失败事件，人工重放前请先校验数据一致性。</p></div>
        <label class="admin-check"><input type="checkbox" v-model="auto"> 自动刷新</label>
        <button class="admin-btn" :disabled="loading" @click="loadList()">{{ loading ? '加载中…' : '刷新' }}</button>
      </div>
      <div class="admin-filter">
        <select aria-label="状态" v-model="status" @change="search">
          <option value="ALL">全部状态</option><option value="OPEN">待处理</option>
          <option value="REPLAYED">已重放</option><option value="RESOLVED">已闭环</option>
        </select>
        <select v-model="source" @change="search">
          <option value="">全部来源</option><option value="OUTBOX">Outbox FAILED</option>
          <option value="KAFKA_DLT">Kafka DLT</option>
        </select>
        <button class="admin-btn" :disabled="loading" @click="search"><admin-icon name="search"/>查询</button>
        <button class="admin-btn ghost" @click="resetFilter">重置</button>
      </div>
      <div v-if="error" class="admin-error" role="alert">{{ error }} <button class="admin-link" @click="loadList()">重试</button></div>
      <div v-if="loading && !list.length" class="admin-empty">失败事件加载中…</div>
      <div v-else-if="!list.length" class="admin-empty">当前没有符合条件的失败事件</div>
      <div v-else class="table-scroll"><table v-columns class="admin-table">
        <thead><tr><th>ID</th><th>来源</th><th>事件</th><th>错误</th><th>状态 / 重放</th><th>一致性</th><th>操作</th></tr></thead>
        <tbody>
          <tr v-for="row in list" :key="row.id">
            <td>{{ row.id }}</td>
            <td><span class="admin-badge">{{ sourceText(row.sourceType) }}</span><div v-if="row.topic" class="admin-muted">{{ row.topic }}</div></td>
            <td>
              <div><code>{{ row.eventId || '无 event_id' }}</code></div>
              <div class="admin-muted">{{ row.eventType || row.aggregateId || '-' }}</div>
              <div v-if="row.payload" class="admin-muted">{{ row.payload.length > 120 ? row.payload.slice(0, 120) + '…' : row.payload }}</div>
            </td>
            <td><div>{{ row.errorMessage || '-' }}</div><div class="admin-muted">{{ $fmtTime(row.createdAt) }}</div></td>
            <td>
              <span class="admin-badge" :class="row.status === 'OPEN' ? 'frozen' : 'normal'">{{ statusText(row.status) }}</span>
              <div class="admin-muted">重放 {{ row.replayCount || 0 }} 次</div>
              <div v-if="row.lastReplayResult" class="admin-muted">{{ row.lastReplayResult }}</div>
            </td>
            <td>
              <template v-if="row.consistencyStatus">
                <span class="admin-badge" :class="row.consistencyStatus === 'CONSISTENT' ? 'normal' : 'frozen'">{{ row.consistencyStatus }}</span>
                <div class="admin-muted" v-if="row.consistencyDetail && row.consistencyDetail.reason">{{ row.consistencyDetail.reason }}</div>
              </template>
              <span v-else class="admin-muted">未校验</span>
            </td>
            <td>
              <div class="admin-alert-actions">
                <button class="admin-btn small" :disabled="row._checking" @click="check(row)">{{ row._checking ? '校验中…' : '校验' }}</button>
                <button v-if="canManage()" class="admin-btn small primary" :disabled="row._replaying || !['OPEN','REPLAYED'].includes(row.status)" @click="replay(row)">{{ row._replaying ? '重放中…' : '重放' }}</button>
              </div>
            </td>
          </tr>
        </tbody>
      </table></div>
      <div class="admin-pager" v-if="total > 0">
        <span>共 {{ total }} 条 · 第 {{ page }} / {{ totalPages }} 页</span>
        <button class="admin-btn small" :disabled="page <= 1 || loading" @click="changePage(-1)">上一页</button>
        <button class="admin-btn small" :disabled="page >= totalPages || loading" @click="changePage(1)">下一页</button>
      </div>
    </div>`,
  };
})();
