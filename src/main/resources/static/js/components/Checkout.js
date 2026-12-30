/* 结算弹窗：只收集提交参数；价格、运费、优惠和库存均由服务端核验。 */
Comps.Checkout = {
  data() {
    const address = Store.addrs.find(a => a.def) || Store.addrs[0];
    return {
      aid: address?.id, cid: '', adding: !address, busy: false,
      previewError: '', preview: null, previewing: false, previewSeq: 0,
    };
  },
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
    couponLabel(c) {
      const terms = '满' + c.min + '减' + c.off;
      if (!c.t) return terms;
      return c.t.replace(/[¥￥元\s]/g, '').includes(terms) ? c.t : c.t + '（' + terms + '）';
    },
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
      const seq = ++this.previewSeq;
      this.preview = null;
      this.previewError = '';
      if (!payload || this.busy) { this.previewing = false; return; }
      this.previewing = true;
      try {
        const result = await Orders.preview(payload);
        if (seq === this.previewSeq) this.preview = result;
      } catch (e) {
        if (seq === this.previewSeq) this.previewError = e.message || '金额计算失败';
      } finally {
        if (seq === this.previewSeq) this.previewing = false;
      }
    },
    addNew() {
      this.adding = true;
      this.$nextTick(() => this.$refs.addressForm?.querySelector('input')?.focus());
    },
    async addAddr(a) {
      const id = await Addr.save(a);
      if (id != null) { this.aid = id; this.adding = false; }
    },
    async submit() {
      if (this.busy || this.adding || !this.preview || !Auth.require()) return;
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
  template: `<shop-dialog class="pay-sheet" title="确认订单" :busy="busy || S.pending.address" @dismiss="close">
    <div class="pay-columns">
      <div class="pay-main">
        <section>
          <div class="pay-heading"><h3>收货地址</h3>
            <button type="button" v-if="!adding" :disabled="busy" @click="addNew">＋ 新增地址</button>
          </div>
          <div v-if="adding" ref="addressForm" class="pay-form">
            <addr-form @save="addAddr" @cancel="adding=false"></addr-form>
          </div>
          <div class="pay-addresses" v-else-if="S.addrs.length">
            <label v-for="a in S.addrs" :key="a.id" :class="{chosen:String(aid)===String(a.id)}">
              <input type="radio" name="shipping" :value="a.id" v-model="aid" :disabled="busy">
              <span><strong>{{ a.name }}</strong> {{ a.phone }} <small v-if="a.def">默认</small>
                <span>{{ a.region }} {{ a.detail }}</span>
              </span>
            </label>
          </div>
          <p v-else>请先添加收货地址</p>
        </section>
        <section>
          <div class="pay-heading"><h3>商品清单</h3><span>共 {{ items.reduce((n,i)=>n+i.qty,0) }} 件</span></div>
          <div class="pay-product" v-for="i in items" :key="i.id+'|'+i.spec">
            <thumb :p="byId(i.id)||i"></thumb>
            <div>{{ i.n || byId(i.id)?.n || '商品 '+i.id }}<span>{{ i.spec || '默认规格' }}</span></div>
            <span>× {{ i.qty }}</span>
          </div>
        </section>
      </div>
      <section class="pay-tally">
        <h3><label for="pay-coupon">优惠券</label></h3>
        <select id="pay-coupon" v-model="cid" :disabled="busy || !coupons.length">
          <option value="">{{ coupons.length ? '不使用优惠券' : '暂无优惠券' }}</option>
          <option v-for="c in coupons" :key="c.uid" :value="c.uid">{{ couponLabel(c) }}</option>
        </select>
        <p class="pay-message" role="status" v-if="preview && cp && !preview.cu">{{ preview.couponMessage || '此券未抵扣，请核对使用条件' }}</p>
        <h3>费用明细</h3>
        <dl :aria-busy="previewing">
          <div><dt>商品总额</dt><dd>{{ preview ? '¥' + preview.sub : '—' }}</dd></div>
          <div><dt>运费</dt><dd>{{ preview ? (preview.ship > 0 ? '¥' + preview.ship : '免运费') : '—' }}</dd></div>
          <div v-if="preview && preview.off>0" class="pay-savings"><dt>优惠券抵扣</dt><dd>− ¥{{ preview.off }}</dd></div>
        </dl>
      </section>
    </div>
    <template #footer>
      <div v-if="previewError" role="alert" class="pay-error">{{ previewError }} <button type="button" @click="refreshPreview">重新计算</button></div>
      <div class="pay-submit">
        <span aria-live="polite">应付 <b>{{ previewing ? '计算中…' : (preview ? '¥' + preview.pay : '—') }}</b></span>
        <button class="shop-primary" type="button" :disabled="busy || adding || !aid || !preview" @click="submit">{{ busy ? '提交中…' : '提交订单' }}</button>
      </div>
    </template>
  </shop-dialog>`,
};
