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
    tick() {
      this.now = Date.now();
      if (this.detailNo) return;
      if (!this.hasExpiredPending) { this.expiryAttempts = 0; return; }
      if (this.refreshing || this.expiryAttempts >= 8 || this.now - this.lastExpiryRefresh < 3000) return;
      this.refreshing = true;
      this.lastExpiryRefresh = this.now;
      this.expiryAttempts++;
      /* 超时后后台关单任务有扫描间隔，前端只在倒计时归零后温和重试，最多 8 次避免长轮询 */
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
    /* 秒杀单已支付进入待发货后不支持普通取消，避免展示必然失败的按钮；
       存在进行中的售后单时也不能取消（服务端同样会拒绝 40017） */
    canCancelOrder(o) {
      return !o.afterSaleActive && (o.st === '待支付' || (o.st === '待发货' && o.ot !== 1));
    },
    /* 例：待发货订单存在进行中的售后时，不能确认收货（服务端同样受保护） */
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
    /* 模拟支付：点击确认后由后端按支付成功入账（不接真实支付渠道） */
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
    /* 打开评价弹窗：一个订单项对应一条评价
       spec 必须原样带回（不要兜底成“默认”），否则数据库里 spec 为 NULL/空串的订单项会定位不到 */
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
      <div class="chips"><a v-for="s in ['全部','待支付','待发货','待收货','已完成','已取消']" :key="s" :class="{on:f===s}" @click="f=s">{{ s }}</a></div>
      <div class="empty" v-if="!list.length">暂无订单，<a @click="go('#/')">去逛逛</a></div>
      <div class="od" v-for="o in list" :key="o.no">
        <div class="oh"><span>{{ fmtTime(o.t) }}　订单号 {{ o.no }}<span class="otag" v-if="o.ot===1">秒杀</span></span><span class="oh-r"><span v-if="o.st==='待支付' && o.exp" class="pcount" :class="{urgent:isUrgent(o)}">{{ countdownText(o) }}</span><span v-if="o.afterSaleStatusText" class="as-tag" :class="'ast-'+o.afterSaleStatus">{{ o.afterSaleStatusText }}</span><b :class="'st-'+o.st">{{ o.st }}</b></span></div>
        <div class="oi" v-for="i in o.items" :key="i.id+i.spec" @click="go('#/item/'+i.id)"><thumb :p="byId(i.id)||{h:0,c:'商品'}"></thumb><div><div>{{ i.n || byId(i.id)?.n || '商品 '+i.id }}</div><div class="sp">{{ i.spec }}</div><a v-if="o.st==='已完成'" class="rvlink" :class="{off:i.reviewed}" @click.stop="openReview(o,i)">{{ i.reviewed ? '已评价' : '评价' }}</a></div><div>¥{{ i.price }}<br><span class="sp">× {{ i.qty }}</span></div></div>
        <div class="of"><span>{{ o.addr.name }} {{ o.addr.phone }} {{ o.addr.region }}{{ o.addr.detail }}</span><span>运费 ¥{{ o.ship }} · 优惠 ¥{{ o.off }}　实付 <b>¥{{ o.pay }}</b></span></div>
        <div class="ob"><button :disabled="!!busy" @click="openDetail(o)">查看详情</button>
          <button :disabled="!!busy" v-if="o.st==='待支付'" class="pri" @click="pay(o)">确认支付</button>
          <button :disabled="!!busy" v-if="canCancelOrder(o)" @click="cancel(o)">取消订单</button>
          <button :disabled="refreshing" v-if="isExpired(o)" @click="refreshOrders">刷新状态</button>
          <button :disabled="!!busy" v-if="canReceiveOrder(o)" class="pri" @click="receive(o)">确认收货</button><button :disabled="!!busy" v-if="o.st==='已完成'||o.st==='已取消'" @click="again(o)">再次购买</button></div></div>
    </div>
  </div>`,
};
