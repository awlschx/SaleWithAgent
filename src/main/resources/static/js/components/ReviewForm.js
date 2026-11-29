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
  template: `<div class="mask" @click.self="close"><div class="dlg co" role="dialog"><button class="x" :disabled="busy" @click="close" aria-label="关闭">×</button>
    <h2 style="font-size:18px">评价商品</h2>
    <div class="sp" style="margin-top:6px">{{ t.name }}<template v-if="t.spec"> · {{ t.spec }}</template></div>
    <h4>评分</h4>
    <div class="starpick" @mouseleave="hover=0"><span v-for="n in 5" :key="n" :class="{on:n<=(hover||rating)}" @mouseenter="hover=n" @click="pick(n)">★</span></div>
    <h4>评价内容</h4>
    <textarea class="rvta" v-model="content" maxlength="500" placeholder="说说使用感受，你的评价能帮到更多人"></textarea>
    <div class="sp" style="margin-top:6px;text-align:right">{{ content.length }}/500</div>
    <button class="go" style="margin-top:14px;width:100%" :disabled="busy" @click="submit">{{ busy ? '正在提交…' : '提交评价' }}</button></div></div>`,
};
