/* 手机端底部导航（≤640px 显示）：涵盖首页、秒杀、智能客服、购物车与个人中心 */
Comps.BottomNav = {
  methods: {
    cls(k) {
      const r = Store.route.name;
      if (Store.cartOpen) return { on: k === 'cart' };
      return { on: r === k };
    },
  },
  template: `<nav class="bn" aria-label="移动端主导航">
    <a :class="cls('home')" @click="S.cartOpen=false;go('#/')"><span class="bi"><svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="m3 11 9-8 9 8"></path><path d="M5 10v10h14V10M9 20v-6h6v6"></path></svg></span>首页</a>
    <a :class="cls('seckill')" @click="S.cartOpen=false;Auth.go('#/seckill')"><span class="bi"><svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="M13 2 4 14h7l-1 8 9-12h-7l1-8z" stroke-linejoin="round"/></svg></span>秒杀</a>
    <a :class="cls('support')" @click="S.cartOpen=false;go('#/support')"><span class="bi"><svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="M21 11.5a8.4 8.4 0 0 1-9 8.5 9.7 9.7 0 0 1-4-.9L3 21l1.8-4.4A8.3 8.3 0 0 1 3 11.5a8.4 8.4 0 0 1 9-8.5 8.4 8.4 0 0 1 9 8.5Z"></path></svg></span>客服</a>
    <a :class="cls('cart')" @click="S.cartOpen=true"><span class="bi"><svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="M3 3h2l2.2 11.2a2 2 0 0 0 2 1.6h7.9a2 2 0 0 0 2-1.6L20.5 7H6"></path><circle cx="10" cy="20" r="1"></circle><circle cx="18" cy="20" r="1"></circle></svg><i v-if="Cart.count()">{{ Cart.count() }}</i></span>购物车</a>
    <a :class="cls('me')" @click="S.cartOpen=false;Auth.go('#/me/orders')"><span class="bi"><svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><circle cx="12" cy="8" r="4"></circle><path d="M4 21a8 8 0 0 1 16 0"></path></svg></span>我的</a>
  </nav>`,
};
