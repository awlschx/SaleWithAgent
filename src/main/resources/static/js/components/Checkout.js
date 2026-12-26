/* 结算弹窗：只收集提交参数；价格、运费、优惠和库存均由服务端核验。 */
Comps.Checkout = {
  data() { return { aid: (Store.addrs.find(a => a.def) || Store.addrs[0] || {}).id, cid: '', adding: false, busy: false, preview: null, previewing: false, previewSeq: 0 }; },
  computed: {
    items() { return (Store.co && Store.co.items) || []; },
    coupons() { return Store.coupons.filter(c => !c.used && c.exp > Date.now()); },
    cp() { return this.coupons.find(c => String(c.uid) === String(this.cid)) || null; },
  },
  watch: {
    aid() { this.refreshPreview(); },
    cid() { this.refreshPreview(); },
  },
  mounted() { this.refreshPreview(); },
  methods: {
    close() { if (!this.busy) Store.co = null; },
    /* 预结算和下单共用同一份参数，避免两边拼得不一样 */
    payload() {
      const context = Store.co;
      const address = Store.addrs.find(x => String(x.id) === String(this.aid));
      if (!address || !context) return null;
      return {
        addressId: address.id,
        couponId: this.cp ? this.cp.uid : null,
        items: this.items.map(i => ({ productId: i.id, spec: i.spec, quantity: i.qty })),
        source: context.fromCart ? 'cart' : 'buyNow',
      };
    },
    /* 金额只认服务端：进弹窗、换地址、换优惠券各算一次 */
    async refreshPreview() {
      const payload = this.payload();
      if (!payload || this.busy) { this.preview = null; return; }
      const seq = ++this.previewSeq;
      this.previewing = true;
      try {
        const result = await Orders.preview(payload);
        if (seq === this.previewSeq) this.preview = result;
      } catch (e) {
        if (seq === this.previewSeq) this.preview = null;
      } finally {
        if (seq === this.previewSeq) this.previewing = false;
      }
    },
    async addAddr(a) {
      const id = await Addr.save(a);
      if (id != null) { this.aid = id; this.adding = false; }
    },
    async submit() {
      if (this.busy || !Auth.require()) return;
      if (!this.items.length) return toast('结算商品为空');
      const payload = this.payload();
      if (!payload) return toast('请先选择收货地址');
      const context = Store.co;
      this.busy = true;
      context.submitting = true;
      try {
        const order = await Orders.create(payload, context.key);
        if (context.fromCart) Cart.removeLocal(context.items);
        await Promise.allSettled([Coupons.loadMine()]);
        if (Store.co === context) Store.co = null;
        toast('订单已提交，应付 ¥' + order.pay);
        go('#/me/orders');
      } catch (e) {
        errorMessage('提交订单', e);
      } finally {
        context.submitting = false;
        this.busy = false;
      }
    },
  },
  template: `<div class="mask" @click.self="close"><div class="dlg co" role="dialog" aria-label="确认订单"><button class="x" type="button" :disabled="busy" @click="close" aria-label="关闭">×</button>
    <h2>确认订单</h2>
    <div class="sp">订单金额、优惠券适用性与实时库存均由服务端核验计算</div>

    <h4>1 · 选择收货地址</h4>
    <div class="ai" :class="{on:String(aid)===String(a.id)}" v-for="a in S.addrs" :key="a.id" @click="aid=a.id">
      <input type="radio" :checked="String(aid)===String(a.id)" aria-label="选择该地址">
      <div style="min-width:0;flex:1">
        <div><b>{{ a.name }}</b> <span class="sp">{{ a.phone }}</span><em class="co-def-tag" v-if="a.def">默认</em></div>
        <div class="sp">{{ a.region }} {{ a.detail }}</div>
      </div>
    </div>
    <addr-form v-if="adding||!S.addrs.length" @save="addAddr" @cancel="adding=false"></addr-form>
    <a v-else class="rvlink" @click="adding=true">+ 新增收货地址</a>

    <h4>2 · 商品清单（共 {{ items.reduce((n,i)=>n+i.qty,0) }} 件）</h4>
    <div class="co-items">
      <div class="co-item" v-for="i in items" :key="i.id+i.spec">
        <thumb :p="byId(i.id)||{h:0,c:'商品'}"></thumb>
        <div class="co-item-main">
          <div class="co-item-name">{{ i.n || byId(i.id)?.n || '商品 '+i.id }}</div>
          <div class="sp">{{ i.spec || '默认规格' }}</div>
        </div>
        <span class="co-item-qty">× {{ i.qty }}</span>
      </div>
    </div>

    <h4>3 · 优惠券抵扣</h4>
    <div class="fm" style="margin:0">
      <select v-model="cid" aria-label="选择优惠券">
        <option value="">不使用优惠券{{ coupons.length ? '（当前有 ' + coupons.length + ' 张可用券）' : '' }}</option>
        <option v-for="c in coupons" :key="c.uid" :value="c.uid">{{ c.t }}（满 ¥{{ c.min }} 减 ¥{{ c.off }}）</option>
      </select>
    </div>
    <div class="sp" style="margin-top:6px" v-if="preview && preview.couponMessage">{{ preview.couponMessage }}</div>
    <div class="sp" style="margin-top:6px" v-else>选择地址或优惠券后将自动向服务端请求试算金额</div>

    <div class="co-receipt" :class="{loading: previewing}">
      <div class="sm"><span>商品总价</span><b>{{ preview ? '¥' + preview.sub : '—' }}</b></div>
      <div class="sm"><span>配送运费</span><b>{{ preview ? (preview.ship > 0 ? '¥' + preview.ship : '免运费') : '—' }}</b></div>
      <div class="sm discount" v-if="preview && preview.off > 0"><span>优惠券抵扣</span><b>-¥{{ preview.off }}</b></div>
      <div class="sm t"><span>实付金额</span><b>{{ previewing ? '试算中…' : (preview ? '¥' + preview.pay : '提交时由服务端核算') }}</b></div>
    </div>
    <button class="go" type="button" style="margin-top:16px;width:100%;min-height:46px" :disabled="busy||!aid" @click="submit">{{ busy ? '正在提交订单…' : (preview ? '提交订单 · ¥' + preview.pay : '提交订单') }}</button>
  </div></div>`,
};
