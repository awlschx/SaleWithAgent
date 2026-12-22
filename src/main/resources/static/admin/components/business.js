/* 管理员控制台：业务经营看板（成交/退款/订单结构/商品 Top/售后/运营快照）。 */
(function () {
  const components = window.AdminComponents = window.AdminComponents || {};

  components.AdminBusiness = {
    data: () => ({ days: 7, overview: null, loading: false, error: '' }),
    computed: {
      maxDailyGmv() {
        const daily = (this.overview && this.overview.daily) || [];
        return daily.reduce((max, d) => Math.max(max, Number(d.gmv || 0)), 0);
      },
    },
    mounted() { this.load(); },
    methods: {
      async load() {
        if (this.loading) return;
        this.loading = true;
        this.error = '';
        try {
          this.overview = await AdminAPI.businessOverview(this.days);
        } catch (e) {
          this.error = e.message || '经营看板加载失败';
        } finally {
          this.loading = false;
        }
      },
      money(v) {
        const n = Number(v == null ? 0 : v);
        return Number.isFinite(n) ? n.toFixed(2) : '0.00';
      },
      num(v) {
        const n = Number(v == null ? 0 : v);
        return Number.isFinite(n) ? n : 0;
      },
      typeRate(row) {
        const total = Number(row && row.totalOrders || 0);
        const paid = Number(row && row.paidOrders || 0);
        if (!total) return '0.00%';
        return (paid * 100 / total).toFixed(2) + '%';
      },
      barWidth(v) {
        const max = this.maxDailyGmv;
        const n = Number(v || 0);
        if (!max || !Number.isFinite(n) || n <= 0) return '0%';
        return Math.min(100, Math.max(0, n * 100 / max)).toFixed(1) + '%';
      },
    },
    template: `<div class="admin-page">
      <div class="admin-page-head">
        <div><h1>经营看板</h1><p>按订单创建时间统计成交与订单结构，退款按退款完成时间统计；库存/活动/差异/售后待办为当前快照。</p></div>
        <div class="admin-alert-actions">
          <select v-model.number="days" @change="load()" :disabled="loading">
            <option :value="1">今天</option><option :value="7">近 7 天</option><option :value="30">近 30 天</option><option :value="90">近 90 天</option>
          </select>
          <button class="admin-btn" :disabled="loading" @click="load()">{{ loading ? '加载中…' : '刷新' }}</button>
        </div>
      </div>
      <div v-if="error" class="admin-error">{{ error }} <button class="admin-link" @click="load()">重试</button></div>
      <div v-if="!overview && loading" class="admin-empty">经营数据加载中…</div>
      <template v-if="overview">
        <div class="admin-note">
          统计区间：{{ overview.fromDate }} ~ {{ overview.toDate }}（{{ overview.days }} 天）。
          成交口径：期间创建且已支付（paid_at 非空）的订单 GMV，未扣除退款；净收入 = GMV - 期间内已完成退款金额；
          支付率 = 期间创建订单中已支付订单数 / 期间创建订单数。
        </div>
        <div class="admin-stats">
          <div class="admin-stat"><span>GMV（已支付）</span><b>¥{{ money(overview.gmv) }}</b></div>
          <div class="admin-stat"><span>退款金额</span><b class="warn">¥{{ money(overview.refundAmount) }}</b></div>
          <div class="admin-stat"><span>净收入</span><b>¥{{ money(overview.netGmv) }}</b></div>
          <div class="admin-stat"><span>支付订单数</span><b>{{ overview.paidOrders }}</b></div>
          <div class="admin-stat"><span>客单价</span><b>¥{{ money(overview.avgOrderValue) }}</b></div>
          <div class="admin-stat"><span>下单支付率</span><b>{{ money(overview.payRate) }}%</b></div>
          <div class="admin-stat"><span>下单总数</span><b>{{ overview.totalOrders }}</b></div>
          <div class="admin-stat"><span>已取消 / 待支付</span><b>{{ overview.canceledOrders }} / {{ overview.pendingPaymentOrders }}</b></div>
        </div>

        <div class="admin-panel">
          <div class="admin-panel-head"><h2>订单结构</h2><span class="admin-muted">按期间创建订单统计</span></div>
          <table class="admin-table compact">
            <thead><tr><th>类型</th><th>下单数</th><th>支付订单</th><th>支付率</th><th>GMV</th></tr></thead>
            <tbody>
              <tr v-for="t in (overview.orderTypes || [])" :key="t.orderType">
                <td>{{ t.label }}</td><td>{{ t.totalOrders }}</td><td>{{ t.paidOrders }}</td><td>{{ typeRate(t) }}</td><td>¥{{ money(t.gmv) }}</td>
              </tr>
            </tbody>
          </table>
        </div>

        <div class="admin-panel">
          <div class="admin-panel-head"><h2>每日趋势</h2><span class="admin-muted">按订单创建日；退款按退款完成日</span></div>
          <table class="admin-table compact">
            <thead><tr><th>日期</th><th>下单数</th><th>支付订单</th><th>GMV</th><th>退款</th><th>GMV 趋势</th></tr></thead>
            <tbody>
              <tr v-for="d in (overview.daily || [])" :key="d.date">
                <td class="time-cell">{{ d.date }}</td><td>{{ d.totalOrders }}</td><td>{{ d.paidOrders }}</td>
                <td>¥{{ money(d.gmv) }}</td><td>¥{{ money(d.refundAmount) }}</td>
                <td><div class="biz-bar" :title="'GMV ¥' + money(d.gmv)"><i :style="{ width: barWidth(d.gmv) }"></i></div></td>
              </tr>
            </tbody>
          </table>
        </div>

        <div class="admin-panel">
          <div class="admin-panel-head"><h2>支付商品销量 Top 5</h2><span class="admin-muted">未扣退款，按期间创建且已支付订单</span></div>
          <div v-if="!(overview.topProducts || []).length" class="admin-empty">暂无已支付商品数据</div>
          <table v-else class="admin-table compact">
            <thead><tr><th>排名</th><th>商品</th><th>销量</th><th>销售额</th></tr></thead>
            <tbody>
              <tr v-for="(p, i) in overview.topProducts" :key="p.productId">
                <td>{{ i + 1 }}</td><td>{{ p.productName }} <span class="admin-muted">#{{ p.productId }}</span></td>
                <td>{{ p.quantity }}</td><td>¥{{ money(p.gmv) }}</td>
              </tr>
            </tbody>
          </table>
        </div>

        <div class="admin-panel">
          <div class="admin-panel-head"><h2>售后单状态分布</h2><span class="admin-muted">期间创建的售后单</span></div>
          <table class="admin-table compact">
            <thead><tr><th>状态</th><th>数量</th></tr></thead>
            <tbody><tr v-for="a in (overview.afterSaleDistribution || [])" :key="a.status"><td>{{ a.label }} <span class="admin-muted">{{ a.status }}</span></td><td>{{ a.count }}</td></tr></tbody>
          </table>
        </div>

        <div class="admin-panel">
          <div class="admin-panel-head"><h2>当前运营快照</h2><span class="admin-muted">不随统计区间变化</span></div>
          <div class="admin-stats">
            <div class="admin-stat"><span>用户数</span><b>{{ overview.userCount }}</b></div>
            <div class="admin-stat"><span>商品数</span><b>{{ overview.productCount }}</b></div>
            <div class="admin-stat"><span>低库存商品（≤{{ overview.lowStockThreshold }}）</span><b class="warn">{{ overview.lowStockProducts }}</b></div>
            <div class="admin-stat"><span>上架优惠券</span><b>{{ overview.activeCoupons }}</b></div>
            <div class="admin-stat"><span>启用轮播图</span><b>{{ overview.enabledBanners }}</b></div>
            <div class="admin-stat"><span>未结束活动 / 冻结</span><b>{{ overview.activeActivities }} / {{ overview.frozenActivities }}</b></div>
            <div class="admin-stat"><span>OPEN 对账差异</span><b class="warn">{{ overview.openReconcileDiffs }}</b></div>
            <div class="admin-stat"><span>Outbox 待投递</span><b>{{ overview.outboxBacklog == null || overview.outboxBacklog < 0 ? '未知' : overview.outboxBacklog }}</b></div>
            <div class="admin-stat"><span>售后待审核</span><b>{{ overview.pendingAfterSales }}</b></div>
          </div>
        </div>
      </template>
    </div>`,
  };
})();
