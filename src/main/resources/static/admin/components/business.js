/* 管理员控制台：业务经营看板（成交/退款/订单结构/商品 Top/售后/运营快照 + GMV 趋势图）。 */
(function () {
  const components = window.AdminComponents = window.AdminComponents || {};

  const toNumber = value => {
    const n = Number(value == null ? 0 : value);
    return Number.isFinite(n) ? n : 0;
  };

  const shortDate = value => String(value || '').slice(5);

  /* 坐标轴金额：按量级压缩为 ¥1.2万 / ¥1.2亿，避免长数字挤占 Y 轴。 */
  const axisMoney = value => {
    const n = toNumber(value);
    if (n === 0) return '¥0';
    if (n >= 100000000) return '¥' + (n / 100000000).toFixed(1).replace(/\.0$/, '') + '亿';
    if (n >= 10000) return '¥' + (n / 10000).toFixed(n >= 100000 ? 0 : 1).replace(/\.0$/, '') + '万';
    if (n >= 1000) return '¥' + n.toLocaleString('zh-CN', { maximumFractionDigits: 0 });
    return '¥' + n.toFixed(2).replace(/\.?0+$/, '');
  };

  /* 生成 4 段整数感刻度，保证 Y 轴最大值始终 >= 数据最大值，不截断折线/面积。 */
  const niceScale = (max, intervals = 4) => {
    const target = toNumber(max);
    if (target <= 0) return { max: 100, step: 25 };
    const rough = target / intervals;
    const magnitude = Math.pow(10, Math.floor(Math.log10(rough)));
    const normalized = rough / magnitude;
    const nice = normalized <= 1 ? 1 : normalized <= 2 ? 2 : normalized <= 2.5 ? 2.5 : normalized <= 5 ? 5 : 10;
    const step = nice * magnitude;
    return { max: step * intervals, step };
  };

  components.AdminBusiness = {
    directives: {
      chartWidth: {
        mounted(el, binding) {
          el.observer = new ResizeObserver(([entry]) => { binding.value(entry.contentRect.width); });
          el.observer.observe(el);
        },
        unmounted(el) { el.observer.disconnect(); },
      },
    },
    data: () => ({ width: 1000, days: 7, overview: null, loading: false, error: '', activeIndex: -1 }),
    computed: {
      maxDailyGmv() {
        const daily = (this.overview && this.overview.daily) || [];
        return daily.reduce((max, d) => Math.max(max, toNumber(d.gmv)), 0);
      },
      chartData() {
        const rows = (this.overview && this.overview.daily) || [];
        const plot = { left: 68, top: 20, width: this.width - 84, height: this.width < 640 ? 188 : 266 };
        plot.right = plot.left + plot.width;
        plot.bottom = plot.top + plot.height;
        if (!rows.length) {
          return { points: [], linePath: '', areaPath: '', yTicks: [], xTicks: [], plot, hasData: false, active: null };
        }
        const source = rows.map(d => ({
          date: d.date,
          gmvNum: toNumber(d.gmv),
          refundNum: toNumber(d.refundAmount),
          netGmv: toNumber(d.gmv) - toNumber(d.refundAmount),
          paidOrders: toNumber(d.paidOrders),
          totalOrders: toNumber(d.totalOrders),
        }));
        const maxGmv = source.reduce((max, d) => Math.max(max, d.gmvNum), 0);
        const scale = niceScale(maxGmv);
        const count = source.length;
        const xOf = index => count === 1
          ? plot.left + plot.width / 2
          : plot.left + (index * plot.width / (count - 1));
        const yOf = value => plot.top + plot.height - (Math.max(0, value) / scale.max) * plot.height;
        const points = source.map((d, index) => ({
          ...d,
          x: xOf(index),
          y: yOf(d.gmvNum),
        }));
        const linePath = points.map((p, index) => `${index === 0 ? 'M' : 'L'} ${p.x.toFixed(2)} ${p.y.toFixed(2)}`).join(' ');
        const areaPath = points.length > 1
          ? `${linePath} L ${points[points.length - 1].x.toFixed(2)} ${plot.bottom.toFixed(2)} L ${points[0].x.toFixed(2)} ${plot.bottom.toFixed(2)} Z`
          : '';
        const yTicks = Array.from({ length: 5 }, (_, i) => {
          const value = scale.step * i;
          return { value, y: plot.top + plot.height - (value / scale.max) * plot.height, label: axisMoney(value) };
        });
        const labels = Math.min(count, 7, Math.max(2, Math.floor(plot.width / 60)));
        const tickIndexes = Array.from({ length: labels }, (_, i) => Math.round(i * (count - 1) / Math.max(1, labels - 1)));
        const xTicks = tickIndexes.map(index => ({
          index,
          x: points[index].x,
          label: shortDate(points[index].date),
        }));
        const hasData = points.some(p => p.gmvNum > 0);
        const active = hasData && this.activeIndex >= 0 && this.activeIndex < points.length
          ? points[this.activeIndex]
          : null;
        return {
          points, linePath, areaPath, yTicks, xTicks, plot,
          hasData,
          active,
        };
      },
      chartSummary() {
        const points = this.chartData.points;
        if (!points.length) return null;
        const total = points.reduce((sum, p) => sum + p.gmvNum, 0);
        let peak = points[0];
        points.forEach(p => { if (p.gmvNum > peak.gmvNum) peak = p; });
        return {
          total,
          average: total / points.length,
          peakDate: peak.date,
          peakGmv: peak.gmvNum,
        };
      },
      tooltipStyle() {
        const active = this.chartData.active;
        if (!active) return {};
        return { left: Math.min(this.width - 124, Math.max(124, active.x)) + 'px' };
      },
      chartAriaLabel() {
        const points = this.chartData.points;
        const summary = this.chartSummary;
        if (!points.length || !summary) return 'GMV 趋势图，暂无数据';
        return 'GMV 趋势图，共 ' + points.length + ' 天，期间 GMV ¥' + this.money(summary.total)
          + '，峰值 ' + summary.peakDate + ' ¥' + this.money(summary.peakGmv)
          + '。可使用左右方向键查看每日明细。';
      },
    },
    watch: {
      days() { this.activeIndex = -1; },
    },
    mounted() { this.load(); },
    methods: {
      async load() {
        if (this.loading) return;
        this.loading = true;
        this.error = '';
        try {
          this.overview = await AdminAPI.businessOverview(this.days);
          this.activeIndex = -1;
        } catch (e) {
          this.error = e.message || '经营看板加载失败';
        } finally {
          this.loading = false;
        }
      },
      clearActive() { this.activeIndex = -1; },
      onChartFocus() {
        if (this.activeIndex < 0 && this.chartData.points.length) {
          this.activeIndex = this.chartData.points.length - 1;
        }
      },
      onChartKey(event) {
        const points = this.chartData.points;
        if (!points.length) return;
        if (event.key === 'ArrowLeft') {
          event.preventDefault();
          this.activeIndex = Math.max(0, (this.activeIndex < 0 ? points.length : this.activeIndex) - 1);
        } else if (event.key === 'ArrowRight') {
          event.preventDefault();
          this.activeIndex = Math.min(points.length - 1, this.activeIndex < 0 ? 0 : this.activeIndex + 1);
        } else if (event.key === 'Home') {
          event.preventDefault();
          this.activeIndex = 0;
        } else if (event.key === 'End') {
          event.preventDefault();
          this.activeIndex = points.length - 1;
        } else if (event.key === 'Escape') {
          this.activeIndex = -1;
        }
      },
      onChartPointer(event) {
        const points = this.chartData.points;
        if (!points.length || !event.currentTarget) return;
        const rect = event.currentTarget.getBoundingClientRect();
        if (!rect.width) return;
        const touch = event.touches && event.touches[0];
        const clientX = touch ? touch.clientX : event.clientX;
        if (clientX == null) return;
        const x = (clientX - rect.left) * this.width / rect.width;
        let nearest = 0;
        let best = Infinity;
        points.forEach((p, index) => {
          const distance = Math.abs(p.x - x);
          if (distance < best) { best = distance; nearest = index; }
        });
        this.activeIndex = nearest;
      },
      money(v) {
        const n = toNumber(v);
        return n.toFixed(2);
      },
      num(v) { return toNumber(v); },
      typeRate(row) {
        const total = Number(row && row.totalOrders || 0);
        const paid = Number(row && row.paidOrders || 0);
        if (!total) return '0.00%';
        return (paid * 100 / total).toFixed(2) + '%';
      },
      barWidth(v) {
        const max = this.maxDailyGmv;
        const n = toNumber(v);
        if (!max || n <= 0) return '0%';
        return Math.min(100, Math.max(0, n * 100 / max)).toFixed(1) + '%';
      },
    },
    template: `<div class="admin-page">
      <div class="admin-page-head">
        <div><h1>经营看板</h1><p>查看成交、退款及订单趋势。运营快照显示当前数据。</p></div>
        <div class="admin-alert-actions">
          <select aria-label="时间范围" v-model.number="days" @change="load()" :disabled="loading">
            <option :value="1">今天</option><option :value="7">近 7 天</option><option :value="30">近 30 天</option><option :value="90">近 90 天</option>
          </select>
          <button class="admin-btn" :disabled="loading" @click="load()">{{ loading ? '加载中…' : '刷新' }}</button>
        </div>
      </div>
      <div v-if="error" class="admin-error" role="alert">{{ error }} <button class="admin-link" @click="load()">重试</button></div>
      <div v-if="!overview && loading" class="admin-empty">经营数据加载中…</div>
      <template v-if="overview">
        <details class="biz-range">
          <summary>{{ overview.fromDate }} 至 {{ overview.toDate }} · {{ overview.days }} 天 <span>统计口径</span></summary>
          <p>成交额统计期间内创建且已支付的订单，净收入扣除期间内已完成的退款。支付率为同期下单后已支付的订单占比。</p>
        </details>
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
          <div class="admin-panel-head biz-chart-panel-head">
            <div>
              <h2>GMV 趋势</h2>
              <span class="admin-muted">按订单创建日汇总。悬停、点按或使用左右方向键查看明细。</span>
            </div>
            <div class="biz-chart-legend"><i></i>每日 GMV（已支付）</div>
          </div>
          <div class="biz-chart-summary" v-if="chartSummary && chartData.hasData">
            <span>期间 GMV <b>¥{{ money(chartSummary.total) }}</b></span>
            <span>日均 GMV <b>¥{{ money(chartSummary.average) }}</b></span>
            <span>峰值 <b>{{ chartSummary.peakDate }}</b> · <b>¥{{ money(chartSummary.peakGmv) }}</b></span>
          </div>
          <div class="biz-chart-wrap" v-chart-width="w => width = Math.max(230,Math.floor(w))">
            <div class="biz-chart-inner" v-if="chartData.points.length">
              <svg class="biz-chart-svg" :viewBox="'0 0 '+width+' '+(chartData.plot.bottom+40)" role="group" tabindex="0" :aria-label="chartAriaLabel"
                   @mousemove="onChartPointer" @mouseleave="clearActive" @click="onChartPointer"
                   @focus="onChartFocus" @blur="clearActive" @keydown="onChartKey"
                   @touchstart.passive="onChartPointer" @touchmove.passive="onChartPointer">
                <defs>
                  <linearGradient id="bizGmvArea" x1="0" y1="0" x2="0" y2="1">
                    <stop offset="0%" stop-color="#315bea" stop-opacity=".28"></stop>
                    <stop offset="100%" stop-color="#315bea" stop-opacity=".02"></stop>
                  </linearGradient>
                </defs>

                <g class="biz-chart-grid">
                  <line v-for="t in chartData.yTicks" :key="'grid-' + t.value"
                        :x1="chartData.plot.left" :x2="chartData.plot.right" :y1="t.y" :y2="t.y"
                        class="biz-chart-grid-line"></line>
                  <line class="biz-chart-base" :x1="chartData.plot.left" :x2="chartData.plot.right"
                        :y1="chartData.plot.bottom" :y2="chartData.plot.bottom"></line>
                </g>

                <g class="biz-chart-yaxis">
                  <text v-for="t in chartData.yTicks" :key="'y-' + t.value"
                        :x="chartData.plot.left - 12" :y="t.y + 4" text-anchor="end">{{ t.label }}</text>
                </g>

                <path v-if="chartData.areaPath" class="biz-chart-area" :d="chartData.areaPath"></path>
                <path v-if="chartData.linePath" class="biz-chart-line" :d="chartData.linePath"></path>

                <g class="biz-chart-points" v-if="chartData.points.length <= 31">
                  <circle v-for="p in chartData.points" :key="'pt-' + p.date"
                          class="biz-chart-point" :cx="p.x" :cy="p.y" r="3"></circle>
                </g>

                <g class="biz-chart-xaxis">
                  <text v-for="t in chartData.xTicks" :key="'x-' + t.index"
                        :x="t.x" :y="chartData.plot.bottom + 26"
                        :text-anchor="chartData.points.length === 1 ? 'middle' : (t.index === 0 ? 'start' : (t.index === chartData.points.length - 1 ? 'end' : 'middle'))">{{ t.label }}</text>
                </g>

                <g v-if="chartData.active">
                  <line class="biz-chart-guide" :x1="chartData.active.x" :x2="chartData.active.x"
                        :y1="chartData.plot.top" :y2="chartData.plot.bottom"></line>
                  <circle class="biz-chart-active-ring" :cx="chartData.active.x" :cy="chartData.active.y" r="9"></circle>
                  <circle class="biz-chart-active-point" :cx="chartData.active.x" :cy="chartData.active.y" r="4.5"></circle>
                </g>
              </svg>
              <div class="biz-chart-empty" v-if="!chartData.hasData">所选区间暂无已支付 GMV</div>
              <div class="biz-chart-tip" role="status" v-if="chartData.active" :style="tooltipStyle">
                <strong>{{ chartData.active.date }}</strong>
                <div class="biz-tip-row"><span>GMV</span><b>¥{{ money(chartData.active.gmvNum) }}</b></div>
                <div class="biz-tip-row"><span>净收入</span><b>¥{{ money(chartData.active.netGmv) }}</b></div>
                <div class="biz-tip-row"><span>退款</span><b>¥{{ money(chartData.active.refundNum) }}</b></div>
                <div class="biz-tip-row"><span>支付订单</span><b>{{ chartData.active.paidOrders }}</b></div>
                <div class="biz-tip-row"><span>下单总数</span><b>{{ chartData.active.totalOrders }}</b></div>
              </div>
            </div>
            <div v-else class="admin-empty">暂无趋势数据</div>
          </div>
        </div>

        <div class="admin-panel">
          <div class="admin-panel-head"><h2>订单结构</h2><span class="admin-muted">按期间创建订单统计</span></div>
          <div class="table-scroll"><table class="admin-table compact">
            <thead><tr><th>类型</th><th>下单数</th><th>支付订单</th><th>支付率</th><th>GMV</th></tr></thead>
            <tbody>
              <tr v-for="t in (overview.orderTypes || [])" :key="t.orderType">
                <td>{{ t.label }}</td><td>{{ t.totalOrders }}</td><td>{{ t.paidOrders }}</td><td>{{ typeRate(t) }}</td><td>¥{{ money(t.gmv) }}</td>
              </tr>
            </tbody>
          </table></div>
        </div>

        <div class="admin-panel">
          <div class="admin-panel-head"><h2>每日趋势</h2><span class="admin-muted">订单按创建日统计，退款按完成日统计</span></div>
          <div class="table-scroll"><table class="admin-table compact">
            <thead><tr><th>日期</th><th>下单数</th><th>支付订单</th><th>GMV</th><th>退款</th><th>GMV 趋势</th></tr></thead>
            <tbody>
              <tr v-for="d in (overview.daily || [])" :key="d.date">
                <td class="time-cell">{{ d.date }}</td><td>{{ d.totalOrders }}</td><td>{{ d.paidOrders }}</td>
                <td>¥{{ money(d.gmv) }}</td><td>¥{{ money(d.refundAmount) }}</td>
                <td><div class="biz-bar" :title="'GMV ¥' + money(d.gmv)"><i :style="{ width: barWidth(d.gmv) }"></i></div></td>
              </tr>
            </tbody>
          </table></div>
        </div>

        <div class="admin-panel">
          <div class="admin-panel-head"><h2>支付商品销量 Top 5</h2><span class="admin-muted">未扣退款，按期间创建且已支付订单</span></div>
          <div v-if="!(overview.topProducts || []).length" class="admin-empty">暂无已支付商品数据</div>
          <div v-else class="table-scroll"><table class="admin-table compact">
            <thead><tr><th>排名</th><th>商品</th><th>销量</th><th>销售额</th></tr></thead>
            <tbody>
              <tr v-for="(p, i) in overview.topProducts" :key="p.productId">
                <td>{{ i + 1 }}</td><td>{{ p.productName }} <span class="admin-muted">#{{ p.productId }}</span></td>
                <td>{{ p.quantity }}</td><td>¥{{ money(p.gmv) }}</td>
              </tr>
            </tbody>
          </table></div>
        </div>

        <div class="admin-panel">
          <div class="admin-panel-head"><h2>售后单状态分布</h2><span class="admin-muted">期间创建的售后单</span></div>
          <div class="table-scroll"><table class="admin-table compact">
            <thead><tr><th>状态</th><th>数量</th></tr></thead>
            <tbody><tr v-for="a in (overview.afterSaleDistribution || [])" :key="a.status"><td>{{ a.label }} <span class="admin-muted">{{ a.status }}</span></td><td>{{ a.count }}</td></tr></tbody>
          </table></div>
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
            <div class="admin-stat"><span>未处理对账差异</span><b class="warn">{{ overview.openReconcileDiffs }}</b></div>
            <div class="admin-stat"><span>Outbox 待投递</span><b>{{ overview.outboxBacklog == null || overview.outboxBacklog < 0 ? '未知' : overview.outboxBacklog }}</b></div>
            <div class="admin-stat"><span>售后待审核</span><b>{{ overview.pendingAfterSales }}</b></div>
          </div>
        </div>
      </template>
    </div>`,
  };
})();
