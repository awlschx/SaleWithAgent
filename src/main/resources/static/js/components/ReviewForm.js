/* 评价弹窗：只收集星级和正文；能不能评、能不能重复评由服务端校验。 */
Comps.ReviewForm = {
  data() { return { rating: 5, content: '', busy: false, hover: 0 }; },
  computed: { t() { return Store.rv || {}; } },
  methods: {
    close() { if (!this.busy) Store.rv = null; },
    pick(n) { if (!this.busy) this.rating = n; },
    async submit() {
      if (this.busy) return;
      const content = this.content.trim();
      if (!content) return toast('说说你的使用感受吧');
      if (content.length > 500) return toast('评价最多 500 字');
      this.busy = true;
      try {
        await API.createReview(this.t.orderNo, {
          productId: this.t.productId, spec: this.t.spec,
          rating: this.rating, content,
        });
        /* 本地先标记已评价，避免用户连点；服务端仍会按唯一键兜底 */
        const order = Store.orders.find(o => o.no === this.t.orderNo);
        const item = order && (order.items || []).find(i =>
          String(i.id) === String(this.t.productId) && (i.spec || '') === (this.t.spec || ''));
        if (item) item.reviewed = true;
        toast('评价已提交');
        Store.rv = null;
      } catch (e) {
        toast(e.message || '评价提交失败，请稍后重试');
      } finally {
        this.busy = false;
      }
    },
  },
  template: `<shop-dialog class="shop-review" title="评价商品" :busy="busy" @dismiss="close">
    <div class="pay-product">
      <thumb :p="byId(t.productId)||{n:t.name}"></thumb>
      <div>{{ t.name }}<span v-if="t.spec">{{ t.spec }}</span></div>
    </div>
    <div class="shop-stars" role="group" aria-label="商品评分" @mouseleave="hover=0">
      <button v-for="n in 5" :key="n" type="button" :aria-pressed="rating===n" :aria-label="n+' 星'"
        :class="{lit:n<=(hover||rating)}" :disabled="busy" @mouseenter="hover=n" @click="pick(n)">
        <svg width="29" height="29" viewBox="0 0 24 24" fill="currentColor" stroke="currentColor" stroke-linejoin="round" aria-hidden="true"><path d="M12 2.8 15 9l6.7.9-4.9 4.7L18 21l-6-3.1L6 21l1.2-6.4L2.3 10 9 9Z"/></svg>
      </button>
      <span>{{ ['','很不满意','不满意','一般','满意','很满意'][hover||rating] }}</span>
    </div>
    <label for="review-content">使用感受</label>
    <textarea id="review-content" :disabled="busy" v-model="content" maxlength="500" placeholder="商品用起来怎么样？哪些细节值得分享？"></textarea>
    <small>{{ content.length }} / 500</small>
    <template #footer>
      <button class="shop-primary" type="button" :disabled="busy || !content.trim()" @click="submit">{{ busy ? '提交中…' : '提交评价' }}</button>
    </template>
  </shop-dialog>`,
};
