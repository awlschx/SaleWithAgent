/* 运行概览按风险与待办聚合。所有计数、熔断和告警均使用本轮服务端快照。 */
(function () {
  const components = window.AdminComponents = window.AdminComponents || {};
  const alertPages = {
    RECONCILE: 'reconcile', ACTIVITY_FROZEN: 'activities', ORDER_TIMEOUT: 'orders',
    DEAD_LETTER: 'failures', OUTBOX_BACKLOG: 'failures',
  };
  components.AdminDashboard = {
    data: () => ({ overview: null, loading: false, error: '', auto: true, query: '' }),
    mounted() {
      this.load();
      this.timer = setInterval(() => { if (this.auto) this.load(); }, 10000);
    },
    beforeUnmount() { clearInterval(this.timer); },
    computed: {
      metrics() {
        const o = this.overview;
        return [
          { title: '未结束活动', n: o.activeActivities, target: 'activities', sub: '已冻结', count: o.frozenActivities },
          { title: '待支付秒杀订单', n: o.pendingPaymentOrders, target: 'orders', sub: '超时未关闭', count: o.expiredPendingOrders },
          { title: '待处理对账差异', n: o.openReconcileDiffs, target: 'reconcile', warn: o.openReconcileDiffs > 0 },
          { title: '待投递消息', n: o.outboxBacklog, target: 'failures', sub: '未关闭失败事件', count: o.openFailures },
        ];
      },
      alerts() {
        const o = this.overview;
        return o.alertItems?.length ? o.alertItems : (o.alerts || []).map(message => ({ message }));
      },
      counters() {
        const term = this.query.trim().toLowerCase();
        return Object.entries(this.overview.counters || {}).filter(([name]) => name.toLowerCase().includes(term));
      },
    },
    methods: {
      async load() {
        if (this.loading) return;
        this.loading = true;
        try {
          this.overview = await AdminAPI.overview();
          this.error = '';
        } catch (e) {
          this.error = e.message || '运行概览加载失败';
        } finally {
          this.loading = false;
        }
      },
      target(key) { return this.$root.allowedNav.find(n => n.key === key); },
      alertPage(type) { return this.target(alertPages[type]) || this.target('alerts'); },
      value(n) { return n == null || n < 0 ? '未知' : Number(n).toLocaleString('zh-CN', { maximumFractionDigits: 2 }); },
    },
    template: `<div class="admin-page">
      <div class="admin-page-head">
        <div><h1>运行概览</h1>
          <p v-if="overview">最近更新 {{ $fmtTime(overview.generatedAt) }}</p>
        </div>
        <label class="admin-check"><input type="checkbox" v-model="auto"> 每 10 秒刷新</label>
        <button class="admin-btn" :disabled="loading" @click="load"><admin-icon name="refresh"/>刷新</button>
      </div>
      <div v-if="error" class="admin-error" role="alert" role="alert">{{ error }}{{ overview ? '，当前显示上次数据' : '' }} <button class="admin-link" @click="load">重试</button></div>
      <div v-else-if="loading && !overview" class="admin-empty">正在加载运行数据…</div>
      <template v-if="overview">
        <div class="admin-stats monitor-stats">
          <a v-for="m in metrics" :key="m.target" class="admin-stat" :href="target(m.target) ? '#'+m.target : null">
            <span>{{ m.title }}</span>
            <admin-icon :name="m.target"/>
            <b :class="{warn:m.warn}">{{ value(m.n) }}</b>
            <small v-if="m.sub">{{ m.sub }} <strong :class="{warn:m.count > 0}">{{ value(m.count) }}</strong></small>
            <small v-else>{{ m.warn ? '待人工核对' : (m.n === 0 ? '暂无待处理差异' : '暂未获取数据') }}</small>
            <admin-icon v-if="target(m.target)" name="next"/>
          </a>
        </div>
        <div class="monitor-grid">
          <section class="admin-panel">
            <div class="admin-panel-head"><h2>当前告警 <small>{{ alerts.length }}</small></h2>
              <a class="admin-link" href="#alerts">告警历史 <admin-icon name="next"/></a>
            </div>
            <div v-if="!alerts.length" class="monitor-ok"><admin-icon name="check"/>当前没有告警</div>
            <div v-else class="monitor-alerts">
              <div v-for="(item, i) in alerts" :key="item.alertKey || i" class="monitor-alert">
                <admin-icon name="warning" :class="{critical:item.severity==='CRITICAL'}"/>
                <span>{{ item.message }}</span>
                <a class="admin-link" :href="'#'+alertPage(item.alertType).key">{{ alertPage(item.alertType).label }}</a>
              </div>
            </div>
          </section>
          <section class="admin-panel circuit">
            <div class="admin-panel-head"><h2>秒杀受理</h2>
              <span v-if="overview.seckillCircuitOpen == null" class="admin-badge">状态未知</span>
              <span v-else class="admin-badge" :class="overview.seckillCircuitOpen ? 'frozen':'normal'">{{ overview.seckillCircuitOpen ? '熔断中' : '未熔断' }}</span>
            </div>
            <div>Kafka 消费积压 <b>{{ value(overview.seckillCircuitKafkaLag) }}</b></div>
            <div>Stream 待确认 <b>{{ value(overview.seckillCircuitStreamPending) }}</b></div>
            <p v-if="overview.seckillCircuitOpen && overview.seckillCircuitReason" class="admin-note">{{ overview.seckillCircuitReason }}</p>
          </section>
        </div>
        <section class="admin-panel">
          <div class="admin-panel-head">
            <h2>进程计数器</h2>
            <div class="admin-actions-row">
              <input type="search" v-model="query" placeholder="搜索指标名称" aria-label="搜索指标名称">
              <a class="admin-link" href="/actuator/metrics" target="_blank" rel="noopener">全部指标 <admin-icon name="external"/></a>
            </div>
          </div>
          <div v-if="!counters.length" class="admin-empty">{{ query.trim() ? '没有匹配的指标' : '暂无计数器数据' }}</div>
          <div v-else class="table-scroll"><table class="admin-table counter-table">
            <thead><tr><th>指标名称</th><th>累计值</th></tr></thead>
            <tbody><tr v-for="[name, val] in counters" :key="name"><td><code>{{ name }}</code></td><td>{{ value(val) }}</td></tr></tbody>
          </table></div>
        </section>
      </template>
    </div>`,
  };
})();
