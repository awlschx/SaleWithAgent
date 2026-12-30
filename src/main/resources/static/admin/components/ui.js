/* 控制台共用的线性图标与导航。 */
(function () {
  const components = window.AdminComponents = window.AdminComponents || {};
  const paths = {
    dashboard: 'M3 4h7v8H3z M14 4h7v4h-7z M3 16h7v4H3z M14 12h7v8h-7z',
    business: 'M3 3v17h18 M7 15v-4 M12 15V5 M17 15V8',
    orders: 'M5 3h14v18l-3.5-2-3.5 2-3.5-2L5 21z M9 8h6 M9 12h4',
    products: 'M12 2l9 5v10l-9 5-9-5V7z M3 7l9 5 9-5 M12 12v10 M7.5 4.5l9 5',
    aftersales: 'M6 3l-4 4 4 4 M3 7h10a7 7 0 010 14h-2 M4 18h7 M4 15h4',
    coupons: 'M3 5h18v4a3 3 0 000 6v4H3v-4a3 3 0 000-6z M14 5v3 M14 11v2 M14 16v3',
    banners: 'M5 4h14q2 0 2 2v12q0 2-2 2H5q-2 0-2-2V6q0-2 2-2z M3 16l5-5 5 5 3-3 5 5 M15 8a1 1 0 100 2 1 1 0 000-2',
    activities: 'M14 2L4 14h7l-1 8 10-12h-7z',
    alerts: 'M5 10a7 7 0 0114 0v2q0 3 2 5H3q2-2 2-5z M10 20q2 2 4 0',
    failures: 'M2 12h5l3-9 4 18 3-9h5',
    reconcile: 'M4 5h12 M12 2l4 3-4 3 M20 19H8 M12 16l-4 3 4 3 M5 9v6 M19 9v6',
    'admin-users': 'M12 2l8 3v6q0 7-8 11-8-4-8-11V5z M8 12l3 3 5-6',
    menu: 'M3 6h18M3 12h18M3 18h18',
    close: 'M5 5l14 14 M19 5L5 19',
    search: 'M10.5 3a7.5 7.5 0 100 15 7.5 7.5 0 000-15 M16 16l5 5',
    arrow: 'M4 12h16m-6-6 6 6-6 6',
    next: 'M9 6l6 6-6 6',
    back: 'M20 12H4m6 6-6-6 6-6',
    external: 'M14 3h7v7 M21 3L10 14 M10 4H4v16h16v-6',
    logout: 'M10 4H4v16h6 M10 12h11 M16 7l5 5-5 5',
    user: 'M12 3a4 4 0 100 8 4 4 0 000-8 M4 21a8 7 0 0116 0',
    lock: 'M5 10h14v11H5z M8 10V7a4 4 0 118 0v3 M12 14v3',
    show: 'M2 12q10-16 20 0-10 16-20 0z M12 9a3 3 0 100 6 3 3 0 000-6',
    hide: 'M3 3l18 18 M6 7q-2 1-4 5 6 10 15 6 M10 5q7-1 12 7l-2 3 M9 9a4 4 0 006 6',
    refresh: 'M20 10a8 8 0 10-1 7 M20 4v6h-6',
    warning: 'M12 3L2 21h20z M12 10v4 M12 17v.2',
    check: 'M4 12l5 5 11-11',
    plus: 'M12 4v16 M4 12h16',
  };
  components.AdminIcon = {
    props: { name: String },
    computed: { path() { return paths[this.name]; } },
    template: `<svg class="admin-icon" aria-hidden="true" width="18" height="18" viewBox="0 0 24 24"
      fill="none" stroke="currentColor" stroke-width="1.75" stroke-linejoin="round" stroke-linecap="round">
      <path :d="path"></path>
    </svg>`,
  };

  components.AdminNav = {
    props: { mobile: Boolean },
    emits: ['close'],
    template: `<div class="admin-rail">
      <div class="admin-brand"><img src="../img/orbit.svg" alt=""><b>深星空</b><span>管理中心</span>
        <button v-if="mobile" class="admin-x" aria-label="关闭导航" @click="$emit('close')"><admin-icon name="close"/></button>
      </div>
      <nav class="admin-nav" aria-label="管理中心">
        <section v-for="group in $root.groups" :key="group.name">
          <h2>{{ group.name }}</h2>
          <a v-for="item in group.items" :key="item.key" :href="'#'+item.key"
             :aria-current="$root.page === item.key ? 'page' : null" @click="$emit('close')">
            <admin-icon :name="item.key"/>{{ item.label }}
          </a>
        </section>
      </nav>
      <a class="admin-store" href="/" target="_blank" rel="noopener">打开商城 <admin-icon name="external"/></a>
    </div>`,
  };

  components.AdminFinder = {
    emits: ['close'],
    data: () => ({ q: '', cursor: 0 }),
    computed: {
      results() {
        const term = this.q.trim().toLowerCase();
        return this.$root.allowedNav.filter(n => (n.label + n.key + n.group).includes(term));
      },
    },
    methods: {
      move(by) {
        const count = this.results.length;
        if (!count) return;
        this.cursor = (this.cursor + by + count) % count;
        this.$refs.options.children[this.cursor]?.scrollIntoView({ block: 'nearest' });
      },
      select(e) {
        if (!e.isComposing && this.results[this.cursor]) {
          location.hash = this.results[this.cursor].key;
          this.$emit('close');
        }
      },
    },
    template: `<div class="admin-mask finder" v-layer @click.self="$emit('close')">
      <div class="admin-modal" role="dialog" aria-label="查找管理页面">
        <div class="finder-input">
          <admin-icon name="search"/>
          <input v-model="q" aria-label="查找页面" placeholder="查找页面" role="combobox" aria-expanded="true"
            aria-controls="page-options" :aria-activedescendant="results.length ? 'page-'+cursor : null"
            @input="cursor=0" @keydown.down.prevent="move(1)" @keydown.up.prevent="move(-1)" @keydown.enter.prevent="select">
          <button class="admin-x" aria-label="关闭搜索" @click="$emit('close')"><admin-icon name="close"/></button>
        </div>
        <div id="page-options" ref="options" role="listbox" aria-label="可访问的页面">
          <button v-for="(item,i) in results" :key="item.key" :id="'page-'+i" role="option"
            :aria-selected="cursor===i" @mousemove="cursor=i" @click="cursor=i; select($event)">
            <admin-icon :name="item.key"/>{{ item.label }}<small>{{ item.group }}</small>
          </button>
        </div>
        <div class="admin-empty" v-if="!results.length">没有匹配的页面，试试其他关键词</div>
      </div>
    </div>`,
  };
})();
