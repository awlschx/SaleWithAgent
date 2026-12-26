Comps.CartDrawer = {
  data: () => ({ focusKey: '' }),
  computed: {
    allOn: { get() { return Store.cart.length > 0 && Store.cart.every(i => i.on); }, set(v) { Cart.selectAll(v); } },
    selCount() { return Cart.sel().reduce((a, i) => a + i.qty, 0); },
    total() { return Store.cartSelectedAmount; },
    isOpen() { return Store.cartOpen; },
    presetToken() { return Store.uiPreset; },
  },
  watch: {
    isOpen(v) { if (v) this.$nextTick(() => this.consumeUiPreset()); },
    presetToken() { if (Store.cartOpen) this.$nextTick(() => this.consumeUiPreset()); },
  },
  methods: {
    consumeUiPreset() {
      const p = Store.uiPreset;
      if (!p || p.kind !== 'cart_manage' || !Store.cartOpen) return;
      Store.uiPreset = null;
      const items = Store.cart || [];
      const target = (p.productId != null || p.spec)
        ? items.find(it => (p.productId == null || String(it.id) === String(p.productId))
          && (!p.spec || String(it.spec || '') === String(p.spec)))
        : null;
      this.focusKey = target ? target.k : '';
      if (p.productId != null && !target) toast('购物车中未找到该商品');
      if (target) {
        this.$nextTick(() => {
          const el = Array.from(document.querySelectorAll('.dw .ci'))
            .find(node => node.dataset && node.dataset.cartKey === target.k);
          if (el && el.scrollIntoView) el.scrollIntoView({ behavior: 'smooth', block: 'center' });
        });
      }
    },
    del(item) { return Cart.remove(item); },
    delSel() { return Cart.deleteSelected(); },
    change(item, patch) { return Cart.update(item, patch); },
    checkout() {
      if (!Auth.require()) return;
      const items = Cart.sel().map(({ id, spec, qty, n }) => ({ id, spec, qty, n }));
      if (!items.length) return;
      Store.cartOpen = false;
      Store.co = { items, fromCart: true, key: idempotencyKey(), submitting: false };
    },
  },
  template: `<div><div class="ov" v-if="S.cartOpen" @click="S.cartOpen=false"></div>
  <aside class="dw" :class="{on:S.cartOpen}" aria-label="我的购物车">
    <div class="dh">
      <span class="dh-title">我的购物车<span class="dh-badge" v-if="Cart.count()">{{ Cart.count() }}</span></span>
      <button type="button" @click="S.cartOpen=false" aria-label="关闭购物车">×</button>
    </div>
    <div class="dl">
      <div class="state-box" v-if="!S.cart.length" style="min-height:320px">
        <span class="state-ico"><svg width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7"><path d="M6 7h12l-1 12H7L6 7z" stroke-linejoin="round"/><path d="M9 7V5a3 3 0 0 1 6 0v2"/></svg></span>
        <div class="state-title">购物车还是空的</div>
        <div class="state-sub">挑选心仪好物加入购物车，结算时可自动核验满减优惠券</div>
        <button class="state-btn" type="button" @click="S.cartOpen=false;go('#/')">去逛逛好物</button>
      </div>
      <div class="ci" :class="{focus: focusKey===it.k}" :data-cart-key="it.k" v-for="it in S.cart" :key="it.rid">
        <input type="checkbox" :checked="it.on" :disabled="S.pending.cart" :aria-label="'选择 '+(it.n||'商品')" @change="change(it,{selected:$event.target.checked})">
        <thumb :p="byId(it.id)||{h:0,c:'商品'}"></thumb>
        <div>
          <div class="nm" @click="S.cartOpen=false;go('#/item/'+it.id)">{{ it.n || byId(it.id)?.n || '商品 '+it.id }}</div>
          <div class="sp">{{ it.spec || '默认规格' }}</div>
          <div class="ln">
            <b class="ci-price">¥{{ it.price }}</b>
            <div class="stp">
              <button type="button" :disabled="S.pending.cart||it.qty<=1" aria-label="减少数量" @click="change(it,{quantity:it.qty-1})">−</button>
              <span>{{ it.qty }}</span>
              <button type="button" :disabled="S.pending.cart||(it.stock!=null&&it.qty>=it.stock)" aria-label="增加数量" @click="change(it,{quantity:it.qty+1})">+</button>
            </div>
            <button class="rm" type="button" :disabled="S.pending.cart" @click="del(it)">移除</button>
          </div>
        </div>
      </div>
    </div>
    <div class="df" v-if="S.cart.length">
      <label><input type="checkbox" v-model="allOn" :disabled="S.pending.cart">全选</label>
      <button class="rm" type="button" :disabled="S.pending.cart || !selCount" @click="delSel" style="color:var(--mu)">删除选中</button>
      <div class="tt"><div style="font-size:11.5px;color:var(--mu)">已选 {{ selCount }} 件</div>合计 <b>¥{{ total }}</b></div>
      <button class="go" type="button" :disabled="!selCount||S.pending.cart" @click="checkout">去结算<template v-if="selCount"> ({{ selCount }})</template></button>
    </div>
  </aside></div>`,
};
