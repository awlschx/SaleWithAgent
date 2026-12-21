/* 管理员控制台：指标与告警概览。 */
(function () {
  const components = window.AdminComponents = window.AdminComponents || {};

  components.AdminDashboard = {
    data: () => ({ overview: null, loading: false, error: '', auto: true }),
    mounted() {
      this.load();
      this.timer = setInterval(() => { if (this.auto) this.load(true); }, 10000);
    },
    beforeUnmount() { clearInterval(this.timer); },
    methods: {
      async load(silent = false) {
        if (this.loading) return;
        this.loading = true;
        if (!silent) this.error = '';
        try {
          this.overview = await AdminAPI.overview();
        } catch (e) {
          this.error = e.message || '监控概览加载失败';
        } finally {
          this.loading = false;
        }
      },
      value(v) {
        return v == null || Number(v) < 0 ? '未知' : v;
      },
      counters() {
        return Object.entries((this.overview && this.overview.counters) || {});
      },
      counterValue(v) {
        const n = Number(v);
        if (!Number.isFinite(n)) return '-';
        return Number.isInteger(n) ? n : n.toFixed(2);
      },
    },
    template: `<div class="admin-page">
      <div class="admin-page-head">
        <div><h1>运行概览</h1><p>指标来自数据库瞬时计数与当前进程 Micrometer 计数器；告警每 10 秒刷新。</p></div>
        <label class="admin-check"><input type="checkbox" v-model="auto"> 自动刷新</label>
        <button class="admin-btn" :disabled="loading" @click="load()">{{ loading ? '加载中…' : '刷新' }}</button>
      </div>
      <div v-if="error" class="admin-error">{{ error }} <button class="admin-link" @click="load()">重试</button></div>
      <template v-if="overview">
        <div class="admin-stats">
          <div class="admin-stat"><span>未结束活动</span><b>{{ value(overview.activeActivities) }}</b></div>
          <div class="admin-stat"><span>被冻结活动</span><b class="warn">{{ value(overview.frozenActivities) }}</b></div>
          <div class="admin-stat"><span>待支付秒杀订单</span><b>{{ value(overview.pendingPaymentOrders) }}</b></div>
          <div class="admin-stat"><span>超时未关闭订单</span><b class="warn">{{ value(overview.expiredPendingOrders) }}</b></div>
          <div class="admin-stat"><span>OPEN 对账差异</span><b class="warn">{{ value(overview.openReconcileDiffs) }}</b></div>
          <div class="admin-stat"><span>Outbox 待投递</span><b>{{ value(overview.outboxBacklog) }}</b></div>
        </div>
        <div class="admin-panel">
          <div class="admin-panel-head"><h2>告警</h2><span class="admin-muted">生成时间 {{ $fmtTime(overview.generatedAt) }}</span></div>
          <div v-if="!overview.alerts || !overview.alerts.length" class="admin-ok">当前无告警</div>
          <div v-for="(a, i) in (overview.alerts || [])" :key="i" class="admin-alert">{{ a }}</div>
        </div>
        <div class="admin-panel">
          <div class="admin-panel-head"><h2>计数器累计值</h2><a class="admin-link" href="/actuator/metrics" target="_blank" rel="noopener">打开 /actuator/metrics</a></div>
          <div v-if="!counters().length" class="admin-muted">暂无计数器数据</div>
          <table v-else class="admin-table"><thead><tr><th>指标</th><th>累计值</th></tr></thead>
            <tbody><tr v-for="[name, val] in counters()" :key="name"><td>{{ name }}</td><td>{{ counterValue(val) }}</td></tr></tbody></table>
        </div>
      </template>
    </div>`,
  };
})();
