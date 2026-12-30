/* 订单类操作由用户核对单号和金额后触发。列表状态变化时随按钮卸载。 */
Comps.OrderAction = {
  inheritAttrs: false,
  props: { action: String, order: Object, disabled: Boolean },
  emits: ['confirm'],
  data: () => ({ open: false }),
  computed: {
    label() { return { pay: '确认支付', cancel: '取消订单', receive: '确认收货' }[this.action]; },
    prompt() {
      if (this.action === 'receive') return '请在收到并检查商品后确认收货。';
      if (this.action === 'cancel') return '取消后，如需购买请重新下单。';
      return '请核对订单和应付金额。';
    },
  },
  template: `<button v-bind="$attrs" type="button" :disabled="disabled" @click="open=true">{{label}}</button>
    <teleport to="body">
      <shop-dialog v-if="open" class="order-confirm" :title="label+'？'" @dismiss="open=false">
        <p>{{prompt}}</p>
        <p class="sp">订单号 {{order.no}}</p>
        <strong v-if="action==='pay'">应付 ¥{{order.pay}}</strong>
        <template #footer>
          <button class="shop-secondary" @click="open=false">返回</button>
          <button class="shop-primary" :disabled="disabled" @click="open=false; $emit('confirm')">{{label}}</button>
        </template>
      </shop-dialog>
    </teleport>`,
};

/* 消费者订单列表。订单状态只能由服务端动作接口推进。 */
Comps.OrderPanel = {
  data: () => ({ f: '全部', busy: '', now: Date.now(), lastExpiryRefresh: 0, expiryAttempts: 0, refreshing: false }),
  computed: {
    list() { return Store.orders.filter(o => this.f === '全部' || o.st === this.f); },
    detailNo() {
      return Store.route.name === 'me' && Store.route.tab === 'orders' && Store.route.orderNo
        ? Store.route.orderNo : '';
    },
    hasExpiredPending() {
      return Store.orders.some(o => o.st === '待支付' && o.exp > 0 && o.exp <= this.now);
    },
  },
  watch: {
    detailNo(v) {
      if (v) return;
      this.expiryAttempts = 0;
      Orders.load().catch(() => {});
    },
  },
  mounted() { this.timer = setInterval(() => this.tick(), 1000); },
  beforeUnmount() { clearInterval(this.timer); },
  methods: {
    countBy(status) {
      if (status === '全部') return Store.orders.length;
      return Store.orders.filter(o => o.st === status).length;
    },
    tick() {
      this.now = Date.now();
      if (this.detailNo) return;
      if (!this.hasExpiredPending) { this.expiryAttempts = 0; return; }
      if (this.refreshing || this.expiryAttempts >= 8 || this.now - this.lastExpiryRefresh < 3000) return;
      this.refreshing = true;
      this.lastExpiryRefresh = this.now;
      this.expiryAttempts++;
      Orders.load().catch(() => {}).finally(() => { this.refreshing = false; });
    },
    async refreshOrders() {
      if (this.refreshing) return;
      this.refreshing = true;
      this.expiryAttempts = 0;
      try { await Orders.load(); }
      catch (e) { errorMessage('刷新订单', e); }
      finally { this.refreshing = false; }
    },
    isExpired(o) { return o.st === '待支付' && o.exp > 0 && o.exp <= this.now; },
    isUrgent(o) { return o.st === '待支付' && o.exp > 0 && o.exp - this.now <= 60000; },
    canCancelOrder(o) {
      return !o.afterSaleActive && (o.st === '待支付' || (o.st === '待发货' && o.ot !== 1));
    },
    canReceiveOrder(o) { return o.st === '待收货' && !o.afterSaleActive; },
    countdownText(o) {
      if (o.st !== '待支付' || !o.exp) return '';
      return this.isExpired(o) ? '已超时，正在关闭…' : '支付剩余 ' + fmtCountdown(o.exp - this.now);
    },
    openDetail(o) {
      if (this.busy) return;
      go('#/me/orders/' + encodeURIComponent(o.no));
    },
    async receive(o) {
      if (this.busy) return;
      this.busy = o.no;
      try { await Orders.receive(o); toast('已确认收货'); }
      catch (e) { errorMessage('确认收货', e); }
      finally { this.busy = ''; }
    },
    async cancel(o) {
      if (this.busy) return;
      this.busy = o.no;
      try { await Orders.cancel(o); toast('订单已取消'); }
      catch (e) { errorMessage('取消订单', e); }
      finally { this.busy = ''; }
    },
    async pay(o) {
      if (this.busy) return;
      this.busy = o.no;
      try {
        const result = await Orders.pay(o);
        if (result && result.accepted === false) {
          toast(result.message || '订单已关闭，无法支付');
          await Orders.load().catch(() => {});
        } else {
          toast('支付成功');
        }
      } catch (e) { errorMessage('支付', e); }
      finally { this.busy = ''; }
    },
    async again(o) {
      if (this.busy) return;
      this.busy = o.no;
      try { await Orders.reorder(o); Store.cartOpen = true; }
      catch (e) { errorMessage('再次购买', e); }
      finally { this.busy = ''; }
    },
    openReview(o, i) {
      if (this.busy || i.reviewed) return;
      if (!Auth.require()) return;
      Store.rv = {
        orderNo: o.no,
        productId: i.id,
        spec: i.spec,
        name: i.n || byId(i.id)?.n || ('商品 ' + i.id),
      };
    },
  },
  template: `<div>
    <order-detail v-if="detailNo" :order-no="detailNo"></order-detail>
    <div v-else>
      <div class="chips od-filter-bar">
        <button class="filter-option" v-for="s in ['全部','待支付','待发货','待收货','已完成','已取消']" :key="s" :class="{on:f===s}" @click="f=s">
          {{ s }}<em class="chip-cnt" v-if="s!=='全部' && countBy(s)">{{ countBy(s) }}</em>
        </button>
        <button type="button" class="od-refresh" style="margin-left:auto" :disabled="refreshing" @click="refreshOrders">{{ refreshing ? '同步中…' : '刷新列表' }}</button>
      </div>

      <div class="state-box" v-if="!list.length">
        <span class="state-ico"><svg width="25" height="25" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7"><path d="M21 8.5v7a2 2 0 0 1-1 1.73l-6 3.5a2 2 0 0 1-2 0l-6-3.5A2 2 0 0 1 5 15.5v-7a2 2 0 0 1 1-1.73l6-3.5a2 2 0 0 1 2 0l6 3.5a2 2 0 0 1 1 1.73z" stroke-linejoin="round"/><path d="M5.3 7.3 12 11.2l6.7-3.9M12 22V11.2"/></svg></span>
        <div class="state-title">{{ f === '全部' ? '您还没有任何订单' : '暂无「' + f + '」状态的订单' }}</div>
        <div class="state-sub">{{ f === '全部' ? '下单后，可以在这里查看物流和售后进度' : '您可以切换其他状态筛选，或前往首页继续选购' }}</div>
        <button class="state-btn" type="button" @click="f==='全部' ? go('#/') : (f='全部')">{{ f === '全部' ? '去逛逛' : '查看全部订单' }}</button>
      </div>

      <div class="od" v-for="o in list" :key="o.no">
        <div class="oh">
          <span>{{ fmtTime(o.t) }}　订单号 <b>{{ o.no }}</b><span class="otag" v-if="o.ot===1">秒杀</span></span>
          <span class="oh-r">
            <span v-if="o.st==='待支付' && o.exp" class="pcount" :class="{urgent:isUrgent(o)}">{{ countdownText(o) }}</span>
            <span v-if="o.afterSaleStatusText" class="as-tag" :class="'ast-'+o.afterSaleStatus">{{ o.afterSaleStatusText }}</span>
            <b class="st-pill" :class="'st-'+o.st">{{ o.st }}</b>
          </span>
        </div>
        <div class="oi" tabindex="0" @keydown.enter.self="go('#/item/'+i.id)" v-for="i in o.items" :key="i.id+i.spec" @click="go('#/item/'+i.id)">
          <thumb :p="byId(i.id)||i"></thumb>
          <div>
            <div style="font-weight:600">{{ i.n || byId(i.id)?.n || '商品 '+i.id }}</div>
            <div class="sp">{{ i.spec || '默认规格' }}</div>
            <button v-if="o.st==='已完成'" :disabled="i.reviewed" class="rvlink" :class="{off:i.reviewed}" @click.stop="openReview(o,i)">{{ i.reviewed ? '已评价' : '撰写评价 ›' }}</button>
          </div>
          <div><b>¥{{ i.price }}</b><br><span class="sp">× {{ i.qty }}</span></div>
        </div>
        <div class="of">
          <span>{{ o.addr.name }} {{ o.addr.phone }} · {{ o.addr.region }}{{ o.addr.detail }}</span>
          <span>运费 ¥{{ o.ship }} · 优惠 ¥{{ o.off }}　{{o.st==='待支付'?'待付':o.st==='已取消'?'订单金额':'实付'}} <b>¥{{ o.pay }}</b></span>
        </div>
        <div class="ob">
          <button type="button" :disabled="!!busy" @click="openDetail(o)">订单详情</button>
          <order-action :disabled="!!busy" v-if="o.st==='待支付'" class="pri" action="pay" :order="o" :key="o.no+'-pay'" @confirm="pay(o)"></order-action>
          <order-action :disabled="!!busy" v-if="canCancelOrder(o)" action="cancel" :order="o" :key="o.no+'-cancel'" @confirm="cancel(o)"></order-action>
          <button type="button" :disabled="refreshing" v-if="isExpired(o)" @click="refreshOrders">刷新状态</button>
          <order-action :disabled="!!busy" v-if="canReceiveOrder(o)" class="pri" action="receive" :order="o" :key="o.no+'-receive'" @confirm="receive(o)"></order-action>
          <button type="button" :disabled="!!busy" v-if="o.st==='已完成'||o.st==='已取消'" @click="again(o)">再次购买</button>
        </div>
      </div>
    </div>
  </div>`,
};
