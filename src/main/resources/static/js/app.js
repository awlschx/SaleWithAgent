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
    hots: ['耳机', 'T恤', '键盘', '咖啡', '跑鞋', '台灯'],
    dark: readInitialDark(),
    cartBump: false, pop: '', scrolled: false,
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
    'S.route'() {
      this.pop = '';
      this.$refs.coupons?.close();
    },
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
    closePop() {
      if (this.pop === 'search') this.$refs.query.blur();
      if (this.pop === 'account') this.$refs.menu.focus();
      this.pop = '';
    },
    leaveHeader(e) {
      if (!e.relatedTarget) return;
      const area = this.pop === 'search' ? '.finder' : '.account';
      if (!e.relatedTarget.closest(area)) this.pop = '';
    },
    startSearch() {
      this.pop = 'search';
      this.$nextTick(() => this.$refs.query.focus());
    },
    search() {
      Catalog.position = null;
      const query = this.q.trim();
      this.closePop();
      Store.q = this.q = query;
      Store.cat = '';
      if (Store.route.name !== 'home') go('#/');
      else this.$nextTick(() => document.getElementById('catalog')?.scrollIntoView());
    },
    clearSearch() {
      this.q = Store.q = '';
      this.startSearch();
    },
    hot(h) { this.q = h; this.search(); },
    toTop() { window.scrollTo(0, 0); },
    home() {
      Catalog.position = null;
      this.pop = '';
      this.q = '';
      const changed = Store.q || Store.cat;
      Store.q = '';
      Store.cat = '';
      Store.catalogSort = 'def';
      Store.catalogAsc = true;
      if (Store.route.name === 'home') {
        this.toTop();
        if (!changed) Catalog.load();
        Catalog.loadFlash();
        Catalog.loadBanners();
      } else go('#/');
    },
    showCoupons() {
      this.pop = '';
      this.$refs.coupons.showModal();
      Coupons.loadAvailable();
    },
    async claim(c) {
      if (!Store.user) {
        this.$refs.coupons.close();
        Auth.go('#/me/coupons');
        return;
      }
      await Coupons.claim(c);
    },
    logout() { return Auth.logout(); },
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
    addEventListener('scroll', () => { this.scrolled = scrollY > 600; }, { passive: true });
    addEventListener('pointerdown', e => {
      if (!e.target.closest('.finder,.mobile-search,.account')) this.pop = '';
    });
    addEventListener('keydown', e => {
      if (e.defaultPrevented || e.isComposing || document.querySelector('dialog[open]')) return;
      if (e.key === '/' && !e.metaKey && !e.ctrlKey && !e.altKey &&
          !e.target.closest('input,textarea,select,[contenteditable],.mask')) {
        e.preventDefault();
        this.startSearch();
      }
    });
  },
});
Object.assign(app.config.globalProperties, { S: Store, byId, sold, stars, fmtTime, fmtCountdown, day, go, toast, Catalog, Cart, Coupons, Addr, Orders, Fav, Auth });
Object.entries(Comps).forEach(([k, v]) => app.component(k, v));
app.mount('#app');
bootstrap();
