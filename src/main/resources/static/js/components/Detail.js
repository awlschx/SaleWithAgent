/* 商品详情：商品、规格、库存和评价只展示服务端数据。 */
Comps.Detail = {
  data: () => ({
    detailSeq: 0, sel: '', qty: 1, tab: 'info', detail: null, loading: false, loadError: '', zoom: null,
    /* 评价：列表按页取，统计只取一次；loaded 用来避免每次切 tab 都重新请求 */
    rv: { items: [], total: 0, page: 1, size: 5, loading: false, error: '', loaded: false },
    rvSeq: 0,
    sum: null, sumLoading: false,
    rFilter: 'all',
    focusReviewId: '',
    rvFilters: [
      { k: 'all', n: '全部' }, { k: '5', n: '5星' }, { k: '4', n: '4星' },
      { k: '3', n: '3星' }, { k: '2', n: '2星' }, { k: '1', n: '1星' },
    ],
  }),
  computed: {
    p() { return this.detail || byId(Store.route.id); },
    opts() { return this.p?.specs || []; },
    isFav() { return Store.favs.some(id => String(id) === String(this.p?.id)); },
    lowStock() { const s = this.p?.stock; return s != null && s > 0 && s <= 10; },
    save() { const p = this.p; return p && p.o != null && p.o > p.p ? Math.round((p.o - p.p) * 100) / 100 : null; },
    /* 相关推荐：同品类优先，其余补齐；只读已加载的目录，不新增接口。
       PRODUCTS 是普通数组，须显式依赖响应式的 catalogView 才能在目录加载完成后重算。 */
    related() {
      const cur = this.p;
      if (!cur) return [];
      void Store.catalogView;
      const pool = PRODUCTS.filter(x => String(x.id) !== String(cur.id) && x.n !== cur.n);
      const ordered = [...pool.filter(x => x.c === cur.c), ...pool.filter(x => x.c !== cur.c)];
      const seen = new Set();
      return ordered.filter(x => !seen.has(x.n) && seen.add(x.n)).slice(0, 4);
    },
    /* 星级分布：后端给 { "5": 21, "4": 10 ... }，这里补齐没有的星级和百分比 */
    distRows() {
      const dist = this.sum?.dist || {};
      const total = this.sum?.total || 0;
      return [5, 4, 3, 2, 1].map(star => {
        const n = Number(dist[star] ?? 0) || 0;
        return { star, n, pct: total ? Math.round(n / total * 100) : 0 };
      });
    },
  },
  watch: {
    'S.route.id': {
      immediate: true,
      handler() {
        this.zoom = null;
        this.focusReviewId = '';
        this.sumLoading = false;
        this.tab = 'info';
        this.load();
        this.resetReviews();
        this.loadSummary();
        if (!PRODUCTS.length && !Store.catalogLoading) Catalog.load();
      },
    },
    p: {
      immediate: true,
      handler(p, prev) {
        const same = p && String(prev?.id) === String(p.id);
        this.qty = same ? Math.min(this.qty, Math.max(1, p.stock ?? this.qty)) : 1;
        if (!same || !p.specs?.includes(this.sel)) this.sel = p?.specs?.[0] || '';
      },
    },
    /* 评价按需加载：第一次切到这个 tab 才发请求 */
    tab(t) { if (t === 'rv' && !this.rv.loaded) { if (!this.sum) this.loadSummary(); this.loadReviews(); } },
  },
  methods: {
    async load() {
      /* 详情页要实时价格与库存：总是请求；缓存只做「加载时先画出来」和「失败兜底」 */
      const seq = ++this.detailSeq;
      this.detail = null;
      this.loading = true;
      this.loadError = '';
      try {
        const next = await API.getProduct(Store.route.id);
        if (seq !== this.detailSeq) return;
        this.detail = next;
        this.$nextTick(() => this.consumeUiPreset());
      } catch (e) {
        if (seq === this.detailSeq && !byId(Store.route.id)) {
          this.detail = null;
          this.loadError = e.message || '商品不存在或暂不可售';
        }
      } finally {
        if (seq === this.detailSeq) this.loading = false;
      }
    },
    money(v) { const n = Math.round(Number(v) * 100) / 100; return Number.isInteger(n) ? String(n) : n.toFixed(2); },
    consumeUiPreset() {
      const p = Store.uiPreset;
      if (!p || !this.p) return;
      if (!['cart_add', 'favorite_add', 'buy_now', 'review_useful'].includes(p.kind)) return;
      if (p.productId == null || String(p.productId) !== String(this.p.id)) return;
      Store.uiPreset = null;
      if (p.kind === 'review_useful') {
        this.focusReviewId = p.reviewId != null ? String(p.reviewId) : '';
        this.tab = 'rv';
        this.$nextTick(() => this.focusReview());
        return;
      }
      /* 只预选规格/数量并滚到购买按钮区；加入购物车/收藏/立即购买仍由用户点击 */
      if (p.spec && (this.opts || []).includes(p.spec)) this.sel = p.spec;
      if (p.quantity) {
        const max = this.p.stock != null ? Math.max(1, Number(this.p.stock)) : 99;
        this.qty = Math.max(1, Math.min(Number(p.quantity) || 1, max));
      }
      this.tab = 'info';
      this.$nextTick(() => {
        const el = this.$refs.purchase;
        if (el && el.scrollIntoView) el.scrollIntoView({ block: 'center' });
      });
    },
    add() { return Cart.add(this.p.id, this.qty, this.sel); },
    buy() {
      if (!Auth.require()) return;
      Store.co = { items: [{ id: this.p.id, spec: this.sel || '默认', qty: this.qty, n: this.p.n }], fromCart: false, key: idempotencyKey(), submitting: false };
    },
    fav() { return Fav.toggle(this.p.id); },
    changeTab(event) {
      const keys = ['ArrowLeft', 'ArrowRight', 'Home', 'End'];
      if (!keys.includes(event.key)) return;
      event.preventDefault();
      const first = event.key === 'Home' || (event.key !== 'End' && this.tab !== 'info');
      this.tab = first ? 'info' : 'rv';
      this.$refs.tabs.children[first ? 0 : 1].focus();
    },
    goReviews() {
      this.tab = 'rv';
      this.$nextTick(() => this.$refs.tabs?.scrollIntoView({ block: 'start' }));
    },
    openZoom() {
      const img = this.$refs.cover.querySelector('img');
      if (img) this.zoom = { src: img.currentSrc || img.src, title: img.classList.contains('illustrative') ? '商品示意图' : '商品图片' };
    },
    focusReview() {
      if (!this.focusReviewId) return;
      const el = Array.from(this.$el.querySelectorAll('.pdp-rv')).find(node => node.dataset.reviewId === this.focusReviewId);
      el?.scrollIntoView({ block: 'center' });
    },
    /* 评价列表：append=true 表示「加载更多」，其余都是重新取第一页 */
    async loadReviews(append = false) {
      if (append && this.rv.loading) return;
      const seq = ++this.rvSeq;
      const page = append ? this.rv.page + 1 : 1;
      this.rv.loading = true;
      this.rv.error = '';
      try {
        const res = await API.getReviews(Store.route.id, {
          page, size: this.rv.size,
          rating: this.rFilter === 'all' ? undefined : Number(this.rFilter),
        });
        if (seq !== this.rvSeq) return;
        this.rv.items = append ? [...this.rv.items, ...res.items] : res.items;
        this.rv.total = res.total;
        this.rv.page = res.page;
        this.rv.loaded = true;
        this.$nextTick(() => this.focusReview());
      } catch (e) {
        if (seq !== this.rvSeq) return;
        if (!append) { this.rv.items = []; this.rv.total = 0; }
        this.rv.error = e.message || '评价加载失败';
      } finally {
        if (seq === this.rvSeq) this.rv.loading = false;
      }
    },
    /* 评价统计：平均分和星级分布只取一次，不跟列表一起翻页 */
    async loadSummary() {
      if (this.sumLoading) return;
      this.sumLoading = true;
      const seq = this.detailSeq;
      try {
        const summary = await API.getReviewSummary(Store.route.id);
        if (seq === this.detailSeq) this.sum = summary;
      } catch (e) {
        if (seq === this.detailSeq) this.sum = null;
      } finally {
        if (seq === this.detailSeq) this.sumLoading = false;
      }
    },
    setFilter(k) {
      if (this.rFilter === k) return;
      this.focusReviewId = '';
      this.rFilter = k;
      this.loadReviews();
    },
    resetReviews() {
      this.rvSeq++;
      this.rv = { items: [], total: 0, page: 1, size: 5, loading: false, error: '', loaded: false };
      this.sum = null;
      this.rFilter = 'all';
    },
    /* 有用：先改界面再发请求，失败回滚，避免点击后没反应 */
    async useful(r) {
      if (r.upped) return;
      if (!Auth.require()) return;
      const beforeUp = r.up;
      r.upped = true;
      r.up = beforeUp + 1;
      try {
        const res = await API.markReviewUseful(r.id);
        const n = Number(res?.usefulCount);
        if (Number.isFinite(n)) r.up = n;
        if (typeof res?.useful === 'boolean') r.upped = res.useful;
      } catch (e) {
        r.up = beforeUp;
        r.upped = false;
        toast(e.message || '操作失败，请稍后重试');
      }
    },
    meta(r) {
      const parts = [];
      if (r.t) parts.push(day(r.t));
      if (r.spec) parts.push(r.spec);
      return parts.join(' · ');
    },
  },
  template: `<div class="w pdp"><template v-if="p">
  <nav class="pdp-breadcrumb" aria-label="面包屑">
    <a href="#/" @click.prevent="$root.home()">首页</a><span>/</span>
    <template v-if="p.c"><a href="#/" @click="Catalog.position=null; S.cat=p.c; S.q=''">{{ p.c }}</a><span>/</span></template>
    <span aria-current="page">{{ p.n }}</span>
  </nav>
  <div class="pdp-top">
    <figure class="pdp-hero" ref="cover">
      <thumb :p="p"></thumb>
      <button type="button" aria-label="放大查看商品图片" @click="openZoom">
        <svg width="21" height="21" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" stroke-linecap="round" aria-hidden="true"><path d="M14 4h6v6M4 14v6h6M20 4l-6 6m-4 4-6 6"/></svg>
      </button>
    </figure>
    <section class="pdp-info" ref="purchase">
      <div class="pdp-line">
        <div class="pdp-meta">
          <button type="button" v-if="sum && sum.total" @click="goReviews">
            <span class="pdp-stars" aria-hidden="true">★</span> {{ sum.avg.toFixed(1) }} <span>{{ sum.total }} 条评价</span>
          </button>
          <button type="button" v-else @click="goReviews">{{ sum ? '暂无评价' : '查看评价' }}</button>
          <span>已售 {{ sold(p.s) }}</span>
        </div>
        <button class="pdp-wish" type="button" :class="{on:isFav}" :disabled="S.pending.favorite" :aria-pressed="isFav" :aria-label="isFav ? '取消收藏' : '收藏'" @click="fav">
          <s-icon name="heart" size="20"></s-icon>
          {{ isFav ? '已收藏' : '收藏' }}
        </button>
      </div>
      <h1>{{ p.n }}</h1>
      <p v-if="p.desc" class="pdp-desc">{{ p.desc }}</p>
      <div class="pdp-amount">
        <b><small>¥</small>{{ money(p.p) }}</b>
        <template v-if="save!=null"><s>¥{{ money(p.o) }}</s><span>省 ¥{{ money(save) }}</span></template>
      </div>
      <div class="pdp-options">
        <h3>规格</h3>
        <div v-if="opts.length" role="group" aria-label="选择规格">
          <button v-for="o in opts" :key="o" type="button" :aria-pressed="sel===o" @click="sel=o">{{ o }}</button>
        </div>
        <span v-else>默认规格</span>
      </div>
      <div class="pdp-options">
        <h3>数量</h3>
        <div>
          <div class="shop-stepper">
            <button type="button" :disabled="qty<=1" aria-label="减少数量" @click="qty--">−</button>
            <span aria-live="polite">{{ qty }}</span>
            <button type="button" :disabled="p.stock!=null && qty>=p.stock" aria-label="增加数量" @click="qty++">+</button>
          </div>
          <span v-if="p.stock!=null" :class="{scarce:lowStock || p.stock===0}">{{ p.stock===0 ? '已售罄' : (lowStock?'仅剩 ':'库存 ')+p.stock+' 件' }}</span>
        </div>
      </div>
      <div class="pdp-actions">
        <a href="#/support" class="pdp-tool">
          <s-icon name="support" size="21"></s-icon>
          客服
        </a>
        <button class="pdp-tool pdp-bag" type="button" @click="S.cartOpen=true">
          <s-icon name="bag" size="21"></s-icon>
          购物车 <i v-if="Cart.count()">{{ Cart.count() }}</i>
        </button>
        <button class="shop-secondary pdp-add" type="button" :disabled="p.stock===0||S.pending.cart" @click="add">{{ S.pending.cart ? '加入中…' : '加入购物车' }}</button>
        <button class="shop-primary pdp-buy" type="button" :disabled="p.stock===0" @click="buy">{{ p.stock===0 ? '已售罄' : '立即购买' }}<span v-if="qty>1 && p.stock!==0">¥{{ money(p.p*qty) }}</span></button>
      </div>
      <div class="pdp-shipping" v-if="p.freeShipping || p.nextDay">
        <svg width="19" height="19" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 18H2V5h12v13H8m6-10h4l4 5v5h-2m-4 0h-2"/><circle cx="6" cy="18" r="2"/><circle cx="18" cy="18" r="2"/></svg>
        <span v-if="p.freeShipping">包邮</span><span v-if="p.nextDay">次日达</span>
      </div>
    </section>
  </div>
  <section class="pdp-panel">
    <div class="pdp-tabs" ref="tabs" role="tablist" aria-label="商品详情与用户评价" @keydown="changeTab">
      <button role="tab" type="button" id="pdp-tab-info" aria-controls="pdp-info-body" :tabindex="tab==='info'?0:-1" :aria-selected="tab==='info'" @click="tab='info'">商品详情</button>
      <button role="tab" type="button" id="pdp-tab-rv" aria-controls="pdp-rv-body" :tabindex="tab==='rv'?0:-1" :aria-selected="tab==='rv'" @click="tab='rv'">用户评价<template v-if="sum&&sum.total"> ({{ sum.total }})</template></button>
    </div>
    <div class="pdp-body pdp-properties" v-if="tab==='info'" role="tabpanel" id="pdp-info-body" tabindex="0" aria-labelledby="pdp-tab-info">
      <dl>
        <div><dt>商品编号</dt><dd>{{ p.id }}</dd></div>
        <div v-if="p.c"><dt>商品分类</dt><dd>{{ p.c }}</dd></div>
        <div v-if="opts.length"><dt>可选规格</dt><dd>{{ opts.join(' / ') }}</dd></div>
      </dl>
      <div v-if="p.detail"><h3>详情说明</h3><p>{{ p.detail }}</p></div>
    </div>
    <div class="pdp-body" v-else role="tabpanel" id="pdp-rv-body" tabindex="0" aria-labelledby="pdp-tab-rv">
      <div class="pdp-sum" v-if="sum && sum.total">
        <div class="score"><b>{{ sum.avg.toFixed(1) }}</b><div><div class="pdp-stars">{{ stars(Math.round(sum.avg)) }}</div><span>共 {{ sum.total }} 条评价</span></div></div>
        <div class="pdp-dist" v-if="sum.total">
          <div class="pdp-bar" v-for="d in distRows" :key="d.star"><span>{{ d.star }}星</span><i><em :style="{width:d.pct+'%'}"></em></i><span>{{ d.n }}</span></div>
        </div>
      </div>
      <div class="skel-row" v-else-if="sumLoading"><span class="skel" style="width:56px;height:56px;border-radius:12px"></span><div style="display:grid;gap:8px"><span class="skel skel-line" style="width:45%"></span><span class="skel skel-line sm" style="width:70%"></span></div><span></span></div>
      <div class="pdp-chips" v-if="rv.loaded && (rv.total || rFilter!=='all' || sum?.total)" role="group" aria-label="按星级筛选评价">
        <button v-for="f in rvFilters" :key="f.k" type="button" :class="{on:rFilter===f.k}" :aria-pressed="rFilter===f.k" @click="setFilter(f.k)">{{ f.n }}</button>
      </div>
      <article class="pdp-rv" :class="{focus: focusReviewId && String(r.id)===focusReviewId}" :data-review-id="r.id" v-for="r in rv.items" :key="r.id">
        <div class="pdp-av"><img v-if="r.av" :src="r.av" alt=""><template v-else>{{ (r.u || '匿').slice(0, 1) }}</template></div>
        <div class="main">
          <div class="pdp-rv-top"><span class="who">{{ r.u }}</span><span class="pdp-stars">{{ stars(r.star) }}</span></div>
          <small class="meta">{{ meta(r) }}</small>
          <p class="tx">{{ r.c }}</p>
          <div class="imgs" v-if="r.imgs && r.imgs.length"><button v-for="(im,ix) in r.imgs" :key="ix" type="button" @click="zoom={src:im,title:'评价图片'}"><img :src="im" alt="评价图片"></button></div>
          <button class="pdp-up" type="button" :class="{on:r.upped}" :aria-pressed="r.upped" @click="useful(r)"><svg width="16" height="16" viewBox="0 0 24 24" :fill="r.upped?'currentColor':'none'" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" aria-hidden="true"><path d="M3 10h4v11H3zM7 10l5-8q3 0 1 7h6q3 0 2 4l-2 8H7Z"/></svg> 有用 {{ r.up }}</button>
        </div>
      </article>
      <div v-if="rv.loading && !rv.items.length">
        <div class="skel-row" v-for="n in 3" :key="'rvs-'+n"><span class="skel" style="width:40px;height:40px;border-radius:50%"></span><div style="display:grid;gap:8px"><span class="skel skel-line" style="width:32%"></span><span class="skel skel-line sm" style="width:86%"></span></div><span></span></div>
      </div>
      <div class="state-box" v-else-if="rv.error">
        <div class="state-title">评价加载失败</div>
        <div class="state-sub">{{ rv.error }}</div>
        <button class="state-btn" type="button" @click="loadReviews()">重新加载</button>
      </div>
      <div class="state-box" v-else-if="rv.loaded && !rv.items.length" style="padding:36px 12px">
        <span class="state-ico"><svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><path d="M12 3l2.8 5.7 6.2.9-4.5 4.4 1.1 6.2L12 17.3 6.4 20.2l1.1-6.2L3 9.6l6.2-.9L12 3z" stroke-linejoin="round"/></svg></span>
        <div class="state-title">暂无相关评价</div>
        <div class="state-sub">购买并确认收货后，可在「我的订单」中发表评价</div>
      </div>
      <button class="pdp-more" type="button" v-if="rv.items.length && rv.items.length < rv.total" :disabled="rv.loading" @click="loadReviews(true)">{{ rv.loading ? '加载中…' : '加载更多评价' }}</button>
    </div>
  </section>
  <section class="pdp-rel" v-if="related.length">
    <h2>你可能还喜欢</h2>
    <div class="grid"><product-card v-for="r in related" :key="r.id" :p="r"></product-card></div>
  </section>
  <shop-dialog class="pdp-zoom" :title="zoom.title" v-if="zoom" @dismiss="zoom=null">
    <img :src="zoom.src" :alt="zoom.title">
  </shop-dialog>
  </template>

  <div class="pdp-top" v-else-if="loading" aria-label="正在加载商品详情">
    <div class="skel-card" style="padding:18px"><span class="skel skel-sq"></span></div>
    <div class="skel-card" style="padding:24px;gap:16px">
      <span class="skel skel-line sm" style="width:28%"></span>
      <span class="skel skel-line lg" style="width:78%;height:32px"></span>
      <span class="skel skel-line sm" style="width:45%"></span>
      <span class="skel" style="height:64px;border-radius:14px"></span>
      <div style="display:grid;grid-template-columns:1fr 1fr;gap:10px"><span class="skel" style="height:48px;border-radius:12px"></span><span class="skel" style="height:48px;border-radius:12px"></span></div>
      <span class="skel" style="height:50px;border-radius:12px;margin-top:8px"></span>
    </div>
  </div>
  <div class="box state-box" v-else>
    <span class="state-ico err"><s-icon name="alert" size="24"></s-icon></span>
    <div class="state-title">{{ loadError || '未找到该商品' }}</div>
    <div class="state-sub">该商品可能已下架或链接有误，去首页看看其他精选好物吧</div>
    <button class="state-btn" type="button" @click="go('#/')">返回商城首页</button>
  </div></div>`,
};
