Comps.BottomNav = {
  data: () => ({
    tabs: [
      ['home', 'home', '首页'], ['seckill', 'flash', '秒杀'], ['support', 'support', '客服'],
      ['cart', 'bag', '购物车'], ['me', 'user', '我的'],
    ],
  }),
  methods: {
    open(k) {
      if (k === 'cart') Store.cartOpen = true;
      else if (k === 'home') this.$root.home();
      else if (k === 'support') go('#/support');
      else Auth.go(k === 'me' ? '#/me/orders' : '#/seckill');
    },
  },
  template: `<nav class="bn" aria-label="移动端主导航">
    <button v-for="[key,icon,title] in tabs" :key="key" :aria-current="(S.cartOpen?'cart':S.route.name)===key?'page':null" @click="open(key)">
      <s-icon :name="icon" size="22"></s-icon>{{ title }}<i v-if="key==='cart'&&Cart.count()">{{ Cart.count() }}</i>
    </button>
  </nav>`,
};
