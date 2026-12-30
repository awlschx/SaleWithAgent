/* 原生对话框管理焦点和遮罩。购物车、结算、评价与图片预览共用；
   业务提示也在顶层内显示，避免被浏览器的 ::backdrop 挡住。 */
Comps.ShopDialog = {
  props: { title: String, busy: Boolean },
  emits: ['dismiss'],
  mounted() {
    // 新弹窗只显示本次操作的提示，避免上一个页面的浮层遮住确认信息。
    Store.msg = '';
    this.$refs.panel.showModal();
  },
  beforeUnmount() { this.$refs.panel.close(); },
  methods: { dismiss() { if (!this.busy) this.$emit('dismiss'); } },
  template: `<dialog ref="panel" class="shop-dialog" :aria-label="title" @keydown.esc.stop @cancel.prevent="dismiss" @click.self="dismiss">
    <div class="shop-shell">
      <header class="shop-title">
        <h2>{{ title }}</h2>
        <slot name="caption"></slot>
        <button type="button" class="shop-close" :aria-label="'关闭'+title" :disabled="busy" @click="dismiss">
          <s-icon name="close"></s-icon>
        </button>
      </header>
      <div class="shop-scroll"><slot></slot></div>
      <footer class="shop-bottom" v-if="$slots.footer"><slot name="footer"></slot></footer>
      <div class="shop-notice" role="status" v-if="S.msg">{{ S.msg }}</div>
    </div>
  </dialog>`,
};

Comps.CartDrawer = {
  data: () => ({ focusKey: '', removing: null }),
  computed: {
    allOn() { return Store.cart.length > 0 && Store.cart.every(i => i.on); },
    selCount() { return Cart.sel().reduce((a, i) => a + i.qty, 0); },
    total() { return Store.cartSelectedAmount; },
    isOpen() { return Store.cartOpen; },
    presetToken() { return Store.uiPreset; },
  },
  watch: {
    isOpen(v) {
      this.removing = null;
      this.focusKey = '';
      if (v) this.$nextTick(() => this.consumeUiPreset());
    },
    presetToken() { if (Store.cartOpen) this.$nextTick(() => this.consumeUiPreset()); },
  },
  methods: {
    consumeUiPreset() {
      const p = Store.uiPreset;
      if (!p || p.kind !== 'cart_manage' || !Store.cartOpen) return;
      Store.uiPreset = null;
      const target = (p.productId != null || p.spec)
        ? Store.cart.find(it => (p.productId == null || String(it.id) === String(p.productId))
          && (!p.spec || String(it.spec || '') === String(p.spec)))
        : null;
      this.focusKey = target ? target.k : '';
      if (p.productId != null && !target) toast('购物车中未找到该商品');
      if (target) {
        this.$nextTick(() => {
          const el = Array.from(document.querySelectorAll('.dw .ci'))
            .find(node => node.dataset.cartKey === target.k);
          el?.scrollIntoView({ block: 'center' });
        });
      }
    },
    async remove() {
      if (!this.removing || Store.pending.cart) return;
      const ok = this.removing === 'selected' ? await Cart.deleteSelected() : await Cart.remove(this.removing);
      if (ok) this.removing = null;
    },
    /* 服务端返回前保持原选中态，避免请求失败后勾选状态与合计不符。 */
    select(event, item) {
      const checked = event.target.checked;
      event.target.checked = item ? item.on : this.allOn;
      if (!item) event.target.indeterminate = !this.allOn && this.selCount > 0;
      return item ? Cart.update(item, { selected: checked }) : Cart.selectAll(checked);
    },
    checkout() {
      if (!Auth.require()) return;
      const items = Cart.sel().map(({ id, spec, qty, n }) => ({ id, spec, qty, n }));
      if (!items.length) return;
      Store.cartOpen = false;
      Store.co = { items, fromCart: true, key: idempotencyKey(), submitting: false };
    },
  },
  template: `<shop-dialog v-if="S.cartOpen" class="dw" title="购物车" @dismiss="S.cartOpen=false">
    <template #caption><span v-if="Cart.count()">{{ Cart.count() }} 件</span></template>
    <div class="state-box bag-empty" v-if="!S.cart.length">
      <span class="state-ico"><s-icon name="bag" size="30"></s-icon></span>
      <div class="state-title">{{ S.user ? '购物车还是空的' : '登录查看购物车' }}</div>
      <div class="state-sub">{{ S.user ? '逛逛商城，把喜欢的商品加进来吧' : '在不同设备上继续挑选和结算' }}</div>
      <button class="state-btn" type="button" @click="S.cartOpen=false;go(S.user?'#/':'#/login')">{{ S.user ? '去逛逛' : '登录 / 注册' }}</button>
    </div>
    <template v-else>
      <div class="bag-choices">
        <label><input type="checkbox" :checked="allOn" :indeterminate.prop="!allOn && selCount>0" :disabled="S.pending.cart" @change="select($event)">全选</label>
        <button type="button" :disabled="S.pending.cart || !selCount" @click="removing='selected'">移除选中</button>
      </div>
      <article class="ci" :class="{focus: focusKey===it.k}" :data-cart-key="it.k" v-for="it in S.cart" :key="it.rid">
        <input type="checkbox" :checked="it.on" :disabled="S.pending.cart" :aria-label="'选择 '+(it.n||'商品')" @change="select($event,it)">
        <a :href="'#/item/'+it.id" @click="S.cartOpen=false" :aria-label="it.n || '查看商品'">
          <thumb :p="byId(it.id)||it"></thumb>
        </a>
        <div class="bag-item">
          <a :href="'#/item/'+it.id" @click="S.cartOpen=false">{{ it.n || byId(it.id)?.n || '商品 '+it.id }}</a>
          <button type="button" class="bag-trash" :disabled="S.pending.cart" :aria-label="'移除 '+it.n" @click="removing=it">
            <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M3 6h18M9 6V3h6v3M5 6l1 15h12l1-15M10 10v7m4-7v7"/></svg>
          </button>
          <small>{{ it.spec || '默认规格' }} <span v-if="it.stock!=null && it.stock<it.qty"> · 库存不足</span></small>
          <div class="bag-row">
            <b>{{ it.price==null ? '—' : '¥'+it.price }}</b>
            <div class="shop-stepper">
              <button type="button" :disabled="S.pending.cart||it.qty<=1" aria-label="减少数量" @click="Cart.update(it,{quantity:it.qty-1})">−</button>
              <span>{{ it.qty }}</span>
              <button type="button" :disabled="S.pending.cart||(it.stock!=null&&it.qty>=it.stock)" aria-label="增加数量" @click="Cart.update(it,{quantity:it.qty+1})">+</button>
            </div>
          </div>
        </div>
      </article>
    </template>
    <template v-if="S.cart.length" #footer>
      <div class="bag-row" aria-live="polite"><span>已选 {{ selCount }} 件</span><span>合计 <b>¥{{ total }}</b></span></div>
      <button class="shop-primary" type="button" :disabled="!selCount||S.pending.cart" @click="checkout">去结算 <s-icon name="arrow"></s-icon></button>
    </template>
    <shop-dialog class="bag-confirm" v-if="removing" title="移除商品" :busy="S.pending.cart" @dismiss="removing=null">
      <p>{{ removing==='selected' ? '从购物车移除选中的 '+selCount+' 件商品？' : '从购物车移除「'+(removing.n || '该商品')+'」？' }}</p>
      <template #footer>
        <button class="shop-secondary" type="button" :disabled="S.pending.cart" @click="removing=null">取消</button>
        <button class="shop-primary" type="button" :disabled="S.pending.cart" @click="remove">确认移除</button>
      </template>
    </shop-dialog>
  </shop-dialog>`,
};
