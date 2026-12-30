/* 账户导航在桌面侧栏与移动标签之间切换，订单详情仍沿用独立哈希地址。 */
Comps.Me = {
  data: () => ({
    sections: [
      { key: 'orders', icon: 'box', title: '我的订单', view: 'OrderPanel' },
      { key: 'aftersales', icon: 'support', title: '我的售后', view: 'AfterSalePanel' },
      { key: 'address', icon: 'pin', title: '收货地址', view: 'AddressPanel' },
      { key: 'coupons', icon: 'ticket', title: '优惠券', view: 'CouponPanel' },
    ],
  }),
  computed: {
    current() { return this.sections.find(s => s.key === Store.route.tab) || this.sections[0]; },
    phone() { return (Store.user?.phone || '').replace(/^(\d{3})\d{4}(\d{4})$/, '$1****$2'); },
    userName() { return Store.user?.nickname || this.phone || '我的账户'; },
    counts() {
      return {
        orders: Store.orders.length, address: Store.addrs.length,
        coupons: Store.coupons.filter(c => !c.used && c.exp > Date.now()).length,
      };
    },
  },
  template: `<div class="w me-page">
    <aside class="me-side">
      <div class="me-id">
        <span>{{userName[0]}}</span>
        <div><strong>{{userName}}</strong><small v-if="S.user?.nickname">{{phone}}</small></div>
        <a href="#/messages" aria-label="消息中心"><s-icon name="message"></s-icon></a>
      </div>
      <nav aria-label="个人中心">
        <a v-for="t in sections" :key="t.key" :href="'#/me/'+t.key" :aria-current="current.key===t.key?'page':null">
          <s-icon :name="t.icon"></s-icon>{{t.title}}<small v-if="counts[t.key]">{{counts[t.key]}}</small>
        </a>
      </nav>
      <nav class="me-links" aria-label="收藏与服务">
        <a href="#/favorites/goods"><s-icon name="heart"></s-icon>我的收藏<small>{{S.favs.length}}</small></a>
        <a href="#/messages"><s-icon name="message"></s-icon>消息中心</a>
        <a href="#/support"><s-icon name="support"></s-icon>智能客服</a>
      </nav>
    </aside>
    <section class="me-body">
      <h1>{{S.route.orderNo?'订单详情':current.title}}</h1>
      <component :is="current.view"></component>
    </section>
  </div>`,
};
