Comps.Me = {
  data: () => ({
    tabs: [
      ['orders', '我的订单'],
      ['aftersales', '我的售后'],
      ['address', '收货地址'],
      ['coupons', '优惠券'],
    ],
    map: {
      orders: 'OrderPanel',
      aftersales: 'AfterSalePanel',
      address: 'AddressPanel',
      coupons: 'CouponPanel',
    },
  }),
  computed: {
    userName() {
      return Store.user?.nickname || Store.user?.phone || '深星空会员';
    },
    avatarChar() {
      return String(this.userName).trim().slice(0, 1).toUpperCase() || '星';
    },
    usableCoupons() {
      return (Store.coupons || []).filter(c => !c.used && c.exp > Date.now()).length;
    },
    pendingOrders() {
      return (Store.orders || []).filter(o => o.st === '待支付' || o.st === '待收货').length;
    },
  },
  template: `<div class="w pg me-page">
    <section class="me-hero">
      <div class="me-user">
        <div class="av me-av">{{ avatarChar }}</div>
        <div class="me-user-info">
          <h2>{{ userName }}</h2>
          <p v-if="S.user?.phone">绑定手机：{{ S.user.phone }}</p>
          <p v-else>深星空精选会员 · 账户与订单实时同步</p>
        </div>
      </div>
      <div class="me-stats">
        <a :class="{on:S.route.tab==='orders'}" @click="go('#/me/orders')"><b>{{ S.orders.length }}</b><span>全部订单<em v-if="pendingOrders">{{ pendingOrders }} 待处理</em></span></a>
        <a :class="{on:S.route.tab==='coupons'}" @click="go('#/me/coupons')"><b>{{ usableCoupons }}</b><span>可用优惠券</span></a>
        <a @click="go('#/favorites/goods')"><b>{{ S.favs.length }}</b><span>商品收藏</span></a>
        <a :class="{on:S.route.tab==='address'}" @click="go('#/me/address')"><b>{{ S.addrs.length }}</b><span>收货地址</span></a>
      </div>
      <div class="me-quick">
        <button type="button" class="od-refresh" @click="go('#/support')">官方智能客服</button>
        <button type="button" class="od-refresh" @click="go('#/messages')">消息中心</button>
      </div>
    </section>

    <div class="box">
      <div class="tabs">
        <a v-for="t in tabs" :key="t[0]" :class="{on:S.route.tab===t[0]}" @click="go('#/me/'+t[0])">{{ t[1] }}</a>
      </div>
      <component :is="map[S.route.tab]"></component>
    </div>
  </div>`,
};
