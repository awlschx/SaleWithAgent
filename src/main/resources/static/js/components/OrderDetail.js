/* 订单详情：待支付秒杀单展示支付截止倒计时；超时后温和轮询服务端关单结果。 */
Comps.OrderDetail = {
  props: { orderNo: { type: String, required: true } },
  data: () => ({
    d: null, loading: false, error: '', busy: false,
    now: Date.now(), lastPoll: 0, pollAttempts: 0, refreshing: false, seq: 0,
    afterSales: [], applyOpen: false, applyPreset: null,
  }),
  computed: {
    pending() { return !!this.d && this.d.st === '待支付'; },
    hasExpiry() { return !!this.d && this.d.exp > 0; },
    expired() { return this.pending && this.hasExpiry && this.d.exp <= this.now; },
    urgent() { return this.pending && this.hasExpiry && this.d.exp - this.now <= 60000; },
    canCancel() {
      return !!this.d && (this.d.st === '待支付' || (this.d.st === '待发货' && this.d.ot !== 1));
    },
    hasActiveAfterSale() {
      if (this.d && this.d.afterSaleActive) return true;
      return this.afterSales.some(t => ['PENDING_REVIEW', 'APPROVED', 'RETURNING'].includes(t.status));
    },
    canApplyAfterSale() {
      const d = this.d;
      if (!d || this.hasActiveAfterSale) return false;
      if (d.ot === 1 && !d.paidAt) return false;
      if (d.st === '待发货' || d.st === '待收货') return true;
      if (d.st === '已完成') return !!(d.receiveT && this.now <= d.receiveT + 7 * 24 * 3600 * 1000);
      return false;
    },
    canReceive() {
      return !!this.d && this.d.st === '待收货' && !this.hasActiveAfterSale;
    },
    canReorder() {
      return !!this.d && (this.d.st === '已完成' || this.d.st === '已取消');
    },
    /* 仅用于展示当前服务端返回的进度节点，不自行推导任何状态变更 */
    stepIndex() {
      const st = this.d?.st;
      return { '待支付': 1, '待发货': 2, '待收货': 3, '已完成': 4 }[st] || 0;
    },
    steps() {
      const d = this.d || {};
      return [
        { k: 1, t: '提交订单', at: d.t ? fmtTime(d.t) : '' },
        { k: 2, t: '付款确认', at: d.paidAt ? fmtTime(d.paidAt) : '' },
        { k: 3, t: '商家发货', at: d.shipT ? fmtTime(d.shipT) : '' },
        { k: 4, t: '确认收货', at: d.receiveT ? fmtTime(d.receiveT) : '' },
      ];
    },
  },
  watch: {
    orderNo: {
      immediate: true,
      handler(no) {
        this.d = null;
        this.error = '';
        this.pollAttempts = 0;
        this.lastPoll = 0;
        this.applyOpen = false;
        this.applyPreset = null;
        this.afterSales = [];
        this.load(no, true);
      },
    },
  },
  mounted() { this.timer = setInterval(() => this.tick(), 1000); },
  beforeUnmount() { clearInterval(this.timer); },
  methods: {
    syncStore(order) {
      const list = Store.orders;
      const index = list.findIndex(o => o.no === order.no);
      if (index >= 0) list[index] = { ...list[index], ...order };
    },
    async load(no = this.orderNo, resetPoll = false) {
      if (!no) return;
      const seq = ++this.seq;
      if (resetPoll) this.pollAttempts = 0;
      if (!this.d) this.loading = true;
      this.error = '';
      try {
        const res = await API.getOrderDetail(no);
        if (seq !== this.seq || no !== this.orderNo) return;
        this.d = res;
        this.syncStore(res);
        this.loadAfterSales(no);
        this.consumeUiPreset();
        if (resetPoll || res.st !== '待支付' || !(res.exp > 0) || res.exp > Date.now()) {
          this.pollAttempts = 0;
        }
      } catch (e) {
        if (seq === this.seq && no === this.orderNo) {
          this.error = e.message || '订单详情加载失败';
        }
      } finally {
        if (seq === this.seq && no === this.orderNo) this.loading = false;
      }
    },
    tick() {
      this.now = Date.now();
      if (!this.pending || !this.expired) return;
      if (this.refreshing || this.pollAttempts >= 8 || this.now - this.lastPoll < 2000) return;
      this.lastPoll = this.now;
      this.pollAttempts++;
      this.refreshing = true;
      this.load(this.orderNo, false).finally(() => { this.refreshing = false; });
    },
    async refresh() {
      if (this.refreshing) return;
      this.refreshing = true;
      try { await this.load(this.orderNo, true); }
      finally { this.refreshing = false; }
    },
    async cancel() {
      if (!this.d || this.busy) return;
      this.busy = true;
      try {
        const updated = await Orders.cancel({ no: this.d.no });
        if (updated) {
          this.d = updated;
          this.syncStore(updated);
          this.pollAttempts = 0;
        }
        toast('订单已取消');
      } catch (e) {
        errorMessage('取消订单', e);
      } finally {
        this.busy = false;
      }
    },
    async pay() {
      if (!this.d || this.busy) return;
      this.busy = true;
      try {
        const result = await Orders.pay({ no: this.d.no });
        if (result && result.accepted === false) toast(result.message || '订单已关闭，无法支付');
        else toast('支付成功');
        await this.load(this.orderNo, true);
      } catch (e) {
        errorMessage('支付', e);
      } finally {
        this.busy = false;
      }
    },
    consumeUiPreset() {
      const p = Store.uiPreset;
      if (!p || !this.d || p.orderNo !== this.d.no) return;
      if (p.kind === 'after_sale_apply') {
        Store.uiPreset = null;
        this.applyPreset = {
          afterSaleType: p.afterSaleType || '',
          items: Array.isArray(p.items) ? p.items : [],
        };
        this.applyOpen = true;
        return;
      }
      if (p.kind === 'order_review') {
        Store.uiPreset = null;
        const rows = (this.d.items || []).filter(i => !i.reviewed
          && (p.productId == null || String(i.id) === String(p.productId))
          && (!p.spec || String(i.spec || '') === String(p.spec)));
        if (rows.length === 1) this.openReview(rows[0]);
      }
    },
    openReview(i) {
      if (!this.d || this.busy || !i || i.reviewed || !Auth.require()) return;
      Store.rv = {
        orderNo: this.d.no, productId: i.id, spec: i.spec,
        name: i.n || byId(i.id)?.n || ('商品 ' + i.id),
      };
    },
    async receive() {
      if (!this.d || this.busy) return;
      this.busy = true;
      try {
        await Orders.receive(this.d);
        toast('已确认收货');
        await this.load(this.orderNo, true);
      } catch (e) {
        errorMessage('确认收货', e);
      } finally {
        this.busy = false;
      }
    },
    async again() {
      if (!this.d || this.busy) return;
      this.busy = true;
      try {
        await Orders.reorder(this.d);
        Store.cartOpen = true;
      } catch (e) {
        errorMessage('再次购买', e);
      } finally {
        this.busy = false;
      }
    },
    closeApply() {
      this.applyOpen = false;
      this.applyPreset = null;
    },
    async loadAfterSales(no = this.orderNo) {
      if (!no) { this.afterSales = []; return; }
      try {
        const res = await API.getAfterSales({ orderNo: no, page: 1, size: 50 });
        if (no !== this.orderNo) return;
        this.afterSales = res.items || [];
      } catch (e) {
        if (no === this.orderNo) this.afterSales = [];
      }
    },
    async afterApplied() {
      this.applyOpen = false;
      this.applyPreset = null;
      await this.load(this.orderNo, false);
    },
    back() { go('#/me/orders'); },
  },
  template: `<div class="od-detail">
    <div class="od-bar">
      <a href="#/me/orders">← 返回订单列表</a>
      <button class="od-refresh" type="button" :disabled="refreshing" @click="refresh">{{ refreshing ? '同步中…' : '刷新状态' }}</button>
    </div>

    <div v-if="loading && !d" aria-label="订单详情加载中">
      <div class="skel-card" style="padding:20px;margin-bottom:14px"><span class="skel skel-line lg" style="width:28%"></span><span class="skel skel-line sm" style="width:52%"></span></div>
      <div class="skel-row"><span class="skel" style="width:64px;height:64px;border-radius:12px"></span><div style="display:grid;gap:8px"><span class="skel skel-line" style="width:60%"></span><span class="skel skel-line sm" style="width:35%"></span></div><span class="skel skel-line" style="width:60%"></span></div>
    </div>
    <div class="state-box" v-else-if="error && !d">
      <span class="state-ico err"><svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><circle cx="12" cy="12" r="9"/><path d="M12 8v5M12 16h.01" stroke-linecap="round"/></svg></span>
      <div class="state-title">订单详情加载失败</div>
      <div class="state-sub">{{ error }}</div>
      <button class="state-btn" type="button" @click="refresh">重新加载</button>
    </div>
    <template v-else-if="d">
      <div class="od-hero">
        <div>
          <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap">
            <span class="otag" style="margin-left:0" v-if="d.ot===1">秒杀订单</span>
            <span v-if="d.afterSaleStatusText" class="as-tag" :class="'ast-'+d.afterSaleStatus">{{ d.afterSaleStatusText }}</span>
          </div>
          <h3 class="od-title" :class="'st-'+d.st">{{ d.st }}</h3>
          <div class="sp">订单号 <b>{{ d.no }}</b> · 下单时间 {{ fmtTime(d.t) }}</div>
          <div class="paybox" v-if="d.st==='待支付' && d.exp" :class="{urgent:urgent,expired:expired}">
            <template v-if="!expired"><span>剩余支付时间</span><b>{{ fmtCountdown(d.exp - now) }}</b></template>
            <template v-else><span class="pay-expired">支付已超时</span><b>{{ pollAttempts >= 8 ? '请稍后刷新状态' : '正在确认关单结果…' }}</b></template>
            <div class="sp">请在 {{ fmtTime(d.exp) }} 前完成支付，超时后订单将自动关闭。</div>
          </div>
          <div class="sp" v-if="error">状态刷新失败：{{ error }}，可点击右上角刷新重试。</div>
        </div>
        <div class="od-actions">
          <order-action v-if="d.st==='待支付'" class="pri" :disabled="busy" action="pay" :order="d" :key="d.no+'-pay'" @confirm="pay"></order-action>
          <order-action v-if="canCancel" :disabled="busy || hasActiveAfterSale" :title="hasActiveAfterSale ? '存在进行中的售后，暂不能取消订单' : ''" action="cancel" :order="d" :key="d.no+'-cancel'" @confirm="cancel"></order-action>
          <order-action v-if="canReceive" class="pri" :disabled="busy" action="receive" :order="d" :key="d.no+'-receive'" @confirm="receive"></order-action>
          <button type="button" v-if="canReorder" :disabled="busy" @click="again">再次购买</button>
          <button type="button" v-if="canApplyAfterSale" class="pri" :disabled="busy || applyOpen" @click="applyOpen=true">申请售后</button>
        </div>
      </div>

      <div class="od-steps" v-if="stepIndex > 0" aria-label="订单进度">
        <div class="od-step" v-for="s in steps" :key="s.k" :class="{done: stepIndex >= s.k, cur: stepIndex === s.k}">
          <span class="od-step-dot">{{ stepIndex > s.k ? '✓' : s.k }}</span>
          <div class="od-step-tx"><b>{{ s.t }}</b><small>{{ s.at || (stepIndex === s.k ? '当前阶段' : '待推进') }}</small></div>
        </div>
      </div>

      <div class="od-section">
        <h4>商品清单</h4>
        <div class="oi" tabindex="0" @keydown.enter.self="go('#/item/'+i.id)" v-for="i in d.items" :key="i.orderItemId || (i.id+i.spec)" @click="go('#/item/'+i.id)">
          <thumb :p="byId(i.id)||i"></thumb>
          <div>
            <div style="font-weight:600">{{ i.n || byId(i.id)?.n || '商品 '+i.id }}</div>
            <div class="sp">{{ i.spec || '默认规格' }}<button v-if="d.st==='已完成' && !i.reviewed" class="rvlink" style="margin-left:10px" @click.stop="openReview(i)">撰写评价 ›</button></div>
          </div>
          <div><b>¥{{ i.price }}</b><br><span class="sp">× {{ i.qty }}</span></div>
        </div>
      </div>

      <div class="od-section">
        <h4>收货人信息</h4>
        <div style="font-weight:600">{{ d.addr.name }} <span class="sp">{{ d.addr.phone }}</span></div>
        <div class="sp" style="margin-top:3px">{{ d.addr.region }} {{ d.addr.detail }}</div>
      </div>

      <div class="od-section">
        <h4>结算明细</h4>
        <div class="sm t"><span>商品总额</span><b>¥{{ d.sub }}</b></div>
        <div class="sm t"><span>运费</span><b>{{ d.ship > 0 ? '¥' + d.ship : '包邮' }}</b></div>
        <div class="sm t" v-if="d.off > 0"><span>优惠抵扣</span><b>-¥{{ d.off }}</b></div>
        <div class="sm t"><span>{{ d.st==='待支付'?'应付金额':d.st==='已取消'?'订单金额':'实付金额' }}</span><b>¥{{ d.pay }}</b></div>
      </div>

      <div class="od-section" v-if="afterSales.length">
        <h4>关联售后记录</h4>
        <div class="as-mini" v-for="t in afterSales" :key="t.ticketNo">
          <div class="as-hd"><span>{{ t.typeText }} · {{ fmtTime(t.createdAt) }}</span><b :class="'ast-'+t.status">{{ t.statusText }}</b></div>
          <div class="sp" style="margin-top:6px">{{ t.items.map(i => i.name + (i.spec ? ' · ' + i.spec : '') + ' ×' + i.qty).join('、') }}</div>
          <div class="sp">申请金额 ¥{{ t.applyAmount }}<template v-if="t.refundAmount != null"> · 退款金额 ¥{{ t.refundAmount }}</template></div>
          <div class="sp" v-if="t.reviewRemark">审核备注：{{ t.reviewRemark }}</div>
        </div>
        <a class="rvlink" style="margin-top:8px" href="#/me/aftersales">查看全部售后记录 / 填写退货物流 ›</a>
      </div>

      <div class="od-times">
        <span v-if="d.t">下单 {{ fmtTime(d.t) }}</span>
        <span v-if="d.paidAt">支付 {{ fmtTime(d.paidAt) }}</span>
        <span v-if="d.shipT">发货 {{ fmtTime(d.shipT) }}</span>
        <span v-if="d.receiveT">收货 {{ fmtTime(d.receiveT) }}</span>
      </div>
      <after-sale-form v-if="applyOpen" :order="d" :preset="applyPreset" @close="closeApply" @done="afterApplied"></after-sale-form>
    </template>
  </div>`,
};
