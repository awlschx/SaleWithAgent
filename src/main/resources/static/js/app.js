/* 应用入口：注册全局属性与组件，挂载后恢复身份并加载服务端数据。 */
const readInitialDark = () => {
  try {
    const saved = localStorage.getItem('sg_theme');
    if (saved === 'dark' || saved === 'light') return saved === 'dark';
  } catch (e) {}
  return matchMedia('(prefers-color-scheme: dark)').matches;
};

const app = Vue.createApp({
  data: () => ({
    q: '',
    hots: ['耳机', 'T恤', '保温杯', '咖啡', '跑鞋', '台灯'],
    dark: readInitialDark(),
    cartBump: false,
  }),
  computed: {
    view() {
      return {
        home: 'HomeView', detail: 'Detail', me: 'Me', login: 'LoginView',
        support: 'SupportView', messages: 'MessagesView',
        favorites: 'FavoritesView', seckill: 'SeckillView',
      }[Store.route.name];
    },
  },
  watch: {
    dark(v) {
      document.documentElement.dataset.theme = v ? 'dark' : 'light';
    },
    'S.q'(v) {
      if (v !== this.q) this.q = v || '';
    },
    'S.cartCount'(next, prev) {
      if (next > (prev || 0)) {
        this.cartBump = false;
        this.$nextTick(() => {
          this.cartBump = true;
          clearTimeout(this._bumpTimer);
          this._bumpTimer = setTimeout(() => { this.cartBump = false; }, 520);
        });
      }
    },
  },
  methods: {
    toggleTheme() {
      this.dark = !this.dark;
      try { localStorage.setItem('sg_theme', this.dark ? 'dark' : 'light'); } catch (e) {}
    },
    search() {
      Store.q = this.q.trim();
      Store.cat = '全部';
      go('#/');
      setTimeout(() => document.querySelector('.tabs')?.scrollIntoView({ behavior: 'smooth' }), 80);
    },
    clearSearch() {
      this.q = '';
      if (Store.q) {
        Store.q = '';
        if (Store.route.name === 'home') Catalog.load();
      }
    },
    hot(h) { this.q = h; this.search(); },
    reset() { this.q = ''; Store.q = ''; Store.cat = '全部'; go('#/'); },
    /* 导航栏「首页」：回到首页并重新拉取首页数据
       已经在首页时 hash 不会变化、组件不会重建，必须手动调接口，否则看到的是旧数据 */
    home() {
      const already = Store.route.name === 'home';
      this.reset();
      if (already) {
        Catalog.load();
        Catalog.loadFlash();
        Catalog.loadBanners();
      }
    },
    logout() { return Auth.logout(); },
    /* 悬停展开由 CSS 负责，这里只决定打开哪个面板 */
    openHelp(k) { Store.help = k; },
  },
  mounted() {
    document.documentElement.dataset.theme = this.dark ? 'dark' : 'light';
    try {
      const mq = matchMedia('(prefers-color-scheme: dark)');
      this._onSchemeChange = e => {
        try { if (localStorage.getItem('sg_theme')) return; } catch (err) {}
        this.dark = e.matches;
      };
      mq.addEventListener?.('change', this._onSchemeChange);
    } catch (e) {}
    addEventListener('keydown', e => {
      if (e.key === 'Escape') {
        if (Store.co && !Store.co.submitting) Store.co = null;
        if (Store.rv) Store.rv = null;
        Store.cartOpen = false;
        Store.help = null;
      }
    });
  },
});
Object.assign(app.config.globalProperties, { S: Store, byId, sold, stars, fmtTime, fmtCountdown, day, go, toast, Catalog, Cart, Coupons, Addr, Orders, Fav, Auth });
Object.entries(Comps).forEach(([k, v]) => app.component(k, v));
app.mount('#app');
bootstrap();
