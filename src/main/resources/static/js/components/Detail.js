/* 商品详情：商品、规格、库存和评价只展示服务端数据。 */
Comps.Detail = {
  data: () => ({
    vi: 0, sel: '', qty: 1, tab: 'info', detail: null, loading: false, loadError: '', zoom: false,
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
    hasImg() { return !!this.p?.img; },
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
        this.load();
        this.resetReviews();
        this.loadSummary();
        if (!PRODUCTS.length && !Store.catalogLoading) Catalog.load();
      },
    },
    p(p) { this.vi = 0; this.qty = 1; this.sel = p?.specs?.[0] || ''; },
    /* 评价按需加载：第一次切到这个 tab 才发请求 */
    tab(t) { if (t === 'rv' && !this.rv.loaded) { if (!this.sum) this.loadSummary(); this.loadReviews(); } },
  },
  methods: {
    async load() {
      /* 详情页要实时价格与库存：总是请求；缓存只做「加载时先画出来」和「失败兜底」 */
      this.detail = null;
      this.loading = true;
      this.loadError = '';
      try {
        this.detail = await API.getProduct(Store.route.id);
        this.$nextTick(() => this.consumeUiPreset());
      } catch (e) {
        if (!byId(Store.route.id)) {
          this.detail = null;
          this.loadError = e.message || '商品不存在或暂不可售';
        }
      } finally {
        this.loading = false;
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
        const scroll = () => {
          const el = Array.from(document.querySelectorAll('.pdp-rv'))
            .find(node => node.dataset && node.dataset.reviewId === this.focusReviewId);
          if (el && el.scrollIntoView) el.scrollIntoView({ behavior: 'smooth', block: 'center' });
        };
        this.$nextTick(() => { scroll(); setTimeout(scroll, 400); });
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
        const el = document.querySelector('.pdp-actions');
        if (el && el.scrollIntoView) el.scrollIntoView({ behavior: 'smooth', block: 'center' });
      });
    },
    add() { return Cart.add(this.p.id, this.qty, this.sel); },
    buy() {
      if (!Auth.require()) return;
      Store.co = { items: [{ id: this.p.id, spec: this.sel || '默认', qty: this.qty, n: this.p.n }], fromCart: false, key: idempotencyKey(), submitting: false };
    },
    fav() { return Fav.toggle(this.p.id); },
    goReviews() {
      this.tab = 'rv';
      this.$nextTick(() => this.$refs.tabs?.scrollIntoView({ behavior: 'smooth', block: 'start' }));
    },
    openZoom() {
      if (!this.hasImg) return;
      this.zoom = true;
      this.$nextTick(() => this.$refs.zoomClose?.focus());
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
      try { this.sum = await API.getReviewSummary(Store.route.id); }
      catch (e) { this.sum = null; }
      finally { this.sumLoading = false; }
    },
    setFilter(k) {
      if (this.rFilter === k) return;
      this.rFilter = k;
      this.loadReviews();
    },
    resetReviews() {
      this.rvSeq++;
      this.rv = { items: [], total: 0, page: 1, size: 5, loading: false, error: '', loaded: false };
      this.sum = null;
      this.rFilter = 'all';
      if (this.tab === 'rv') { this.loadSummary(); this.loadReviews(); }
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
  template: `<div class="w pg pdp"><template v-if="p">
  <nav class="crumb" aria-label="面包屑"><a @click="go('#/')">首页</a><span class="sep">/</span><a @click="S.cat=p.c;go('#/')">{{ p.c }}</a><span class="sep">/</span><span class="cur" aria-current="page">{{ p.n }}</span></nav>
  <div class="pdp-top">
    <div class="pdp-gal">
      <div class="pdp-thumbs" v-if="!hasImg" role="group" aria-label="切换商品示意图">
        <button v-for="i in 4" :key="i" type="button" class="pdp-thumb" :class="{on:vi===i-1}" :aria-pressed="vi===i-1" :aria-label="'查看示意图 '+i" @click="vi=i-1"><thumb :p="p" :v="i-1"></thumb></button>
      </div>
      <figure class="pdp-main" :class="{zoomable:hasImg}" :role="hasImg ? 'button' : null" :tabindex="hasImg ? 0 : null" :aria-label="hasImg ? '放大查看商品图片' : null" @click="hasImg && openZoom()" @keyup.enter="hasImg && openZoom()">
        <div class="pdp-badges">
          <span class="pdp-badge">{{ p.c }}</span>
          <span class="pdp-badge warn" v-if="p.stock===0">已售罄</span>
          <span class="pdp-badge warn" v-else-if="lowStock">仅剩 {{ p.stock }} 件</span>
          <span class="pdp-badge blue" v-if="p.freeShipping">包邮</span>
          <span class="pdp-badge blue" v-if="p.nextDay">次日达</span>
        </div>
        <transition name="pdp-fade" mode="out-in"><thumb :key="hasImg ? 'photo' : vi" :p="p" :v="hasImg ? 0 : vi"></thumb></transition>
        <figcaption class="pdp-figcap" v-if="!hasImg">多视角示意图</figcaption>
        <span class="pdp-zoom-hint" v-if="hasImg" aria-hidden="true"><svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="11" cy="11" r="7"/><path d="m20 20-3.5-3.5M11 8v6M8 11h6" stroke-linecap="round"/></svg>点击放大</span>
      </figure>
    </div>
    <div class="pdp-info">
      <button class="pdp-rating" type="button" v-if="sum" @click="goReviews" :aria-label="'平均 '+sum.avg.toFixed(1)+' 星，共 '+sum.total+' 条评价，点击查看'">
        <span class="pdp-stars" aria-hidden="true">{{ stars(Math.round(sum.avg)) }}</span>
        <b>{{ sum.avg.toFixed(1) }}</b>
        <span class="n">{{ sum.total ? sum.total + ' 条评价' : '暂无评价' }}</span>
        <span class="go-link">查看评价 ›</span>
      </button>
      <h1 class="pdp-title">{{ p.n }}</h1>
      <div class="pdp-meta">已售 {{ sold(p.s) }}<span v-if="p.stock!=null"> · 库存 {{ p.stock }} 件</span><span> · 编号 #{{ p.id }}</span></div>
      <div class="pdp-price">
        <span class="now"><small>¥</small>{{ money(p.p) }}</span>
        <s class="was" v-if="p.o!=null && p.o > p.p">¥{{ money(p.o) }}</s>
        <span class="save" v-if="save!=null">立省 ¥{{ money(save) }}</span>
      </div>
      <div class="pdp-sec">
        <div class="pdp-sec-head"><span>选择规格</span><b>{{ sel || '默认规格' }}</b></div>
        <div class="pdp-specs" v-if="opts.length" role="group" aria-label="选择规格">
          <button v-for="o in opts" :key="o" type="button" class="pdp-spec" :class="{on:sel===o}" :aria-pressed="sel===o" @click="sel=o"><span class="name">{{ o }}</span><span class="check" aria-hidden="true">✓</span></button>
        </div>
        <p class="pdp-hint" v-else>当前商品采用标准默认规格</p>
      </div>
      <div class="pdp-sec">
        <div class="pdp-sec-head"><span>购买数量</span><b v-if="p.stock!=null">可售 {{ p.stock }} 件</b></div>
        <div class="pdp-stp"><button type="button" :disabled="qty<=1" aria-label="减少数量" @click="qty--">−</button><span aria-live="polite">{{ qty }}</span><button type="button" :disabled="p.stock!=null&&qty>=p.stock" aria-label="增加数量" @click="qty++">+</button></div>
      </div>
      <div class="pdp-actions">
        <button class="pdp-add" type="button" :disabled="p.stock===0||S.pending.cart" @click="add">{{ p.stock===0 ? '已售罄' : (S.pending.cart ? '正在加入…' : '加入购物车 · ¥'+money(p.p*qty)) }}</button>
        <button class="pdp-buy" type="button" :disabled="p.stock===0" @click="buy">立即购买</button>
        <button class="pdp-fav" type="button" :class="{on:isFav}" :disabled="S.pending.favorite" :aria-pressed="isFav" :aria-label="isFav ? '取消收藏' : '收藏'" @click="fav"><svg width="19" height="19" viewBox="0 0 24 24" :fill="isFav ? 'currentColor' : 'none'" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="M12 20.5s-7.5-4.7-9.3-9.2C1.4 8 3.2 4.9 6.4 4.9c2 0 3.6 1.1 4.6 2.7 1-1.6 2.6-2.7 4.6-2.7 3.2 0 5 3.1 3.7 6.4-1.8 4.5-9.3 9.2-9.3 9.2z" stroke-linejoin="round"/></svg></button>
      </div>
      <div class="pdp-services">
        <div class="pdp-service"><svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M21 8.5v7a2 2 0 0 1-1 1.73l-6 3.5a2 2 0 0 1-2 0l-6-3.5A2 2 0 0 1 5 15.5v-7a2 2 0 0 1 1-1.73l6-3.5a2 2 0 0 1 2 0l6 3.5a2 2 0 0 1 1 1.73z" stroke-linejoin="round"/><path d="M5.3 7.3 12 11.2l6.7-3.9M12 22V11.2"/></svg><div><b>库存与履约核验</b><span>{{ p.stock!=null ? (p.stock>0 ? '现货充足（剩余 '+p.stock+' 件），结算由服务端实时锁库' : '当前暂时缺货，补货后开放下单') : '库存与优惠在结算时由服务端实时核验' }}</span></div></div>
        <div class="pdp-service" role="button" tabindex="0" @click="go('#/support')" @keyup.enter="go('#/support')"><svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M21 11.5a8.4 8.4 0 0 1-9 8.5 9.7 9.7 0 0 1-4-.9L3 21l1.8-4.4A8.3 8.3 0 0 1 3 11.5a8.4 8.4 0 0 1 9-8.5 8.4 8.4 0 0 1 9 8.5Z"/></svg><div><b>官方客服与售后保障 ›</b><span>签收 7 天内可按规则申请售后，点此直接咨询智能客服</span></div></div>
      </div>
    </div>
  </div>
  <section class="pdp-panel">
    <div class="pdp-tabs" ref="tabs" role="tablist" aria-label="商品详情与用户评价">
      <button role="tab" type="button" id="pdp-tab-info" :aria-selected="tab==='info'" :class="{on:tab==='info'}" @click="tab='info'">商品详情</button>
      <button role="tab" type="button" id="pdp-tab-rv" :aria-selected="tab==='rv'" :class="{on:tab==='rv'}" @click="tab='rv'">用户评价<template v-if="sum&&sum.total"> · {{ sum.total }}</template></button>
    </div>
    <div class="pdp-body" v-if="tab==='info'" role="tabpanel" aria-labelledby="pdp-tab-info">
      <h3 class="pdp-h">商品参数</h3>
      <dl class="pdp-params">
        <div><dt>所属品类</dt><dd>{{ p.c }}</dd></div>
        <div><dt>商品编号</dt><dd>#{{ p.id }}</dd></div>
        <div><dt>累计销量</dt><dd>{{ sold(p.s) }}</dd></div>
        <div v-if="p.stock!=null"><dt>实时库存</dt><dd>{{ p.stock }} 件</dd></div>
        <div v-if="opts.length"><dt>可选规格</dt><dd>{{ opts.join(' / ') }}</dd></div>
      </dl>
      <template v-if="p.desc">
        <h3 class="pdp-h">商品简介</h3>
        <p class="pdp-desc">{{ p.desc }}</p>
      </template>
      <template v-if="p.detail">
        <h3 class="pdp-h">详情说明</h3>
        <p class="pdp-detail">{{ p.detail }}</p>
      </template>
      <h3 class="pdp-h">商品展示</h3>
      <div class="pdp-views" :class="{single:hasImg}">
        <figure v-for="i in (hasImg ? 1 : 4)" :key="i"><thumb :p="p" :v="i-1"></thumb><figcaption v-if="!hasImg">多视角示意图 {{ i }}</figcaption></figure>
      </div>
      <div class="pdp-note"><b>服务与说明</b><p>本平台所有商品价格、库存、优惠券试算及订单售后规则均由服务端实时核验驱动。如有规格挑选或退换政策疑问，欢迎随时咨询官方智能客服。</p></div>
    </div>
    <div class="pdp-body" v-else role="tabpanel" aria-labelledby="pdp-tab-rv">
      <div class="pdp-sum" v-if="sum">
        <div class="score"><b>{{ sum.avg.toFixed(1) }}</b><div><div class="pdp-stars">{{ stars(Math.round(sum.avg)) }}</div><span>共 {{ sum.total }} 条真实订单评价</span></div></div>
        <div class="pdp-dist" v-if="sum.total">
          <div class="pdp-bar" v-for="d in distRows" :key="d.star"><span>{{ d.star }}星</span><i><em :style="{width:d.pct+'%'}"></em></i><span>{{ d.n }}</span></div>
        </div>
      </div>
      <div class="skel-row" v-else-if="sumLoading"><span class="skel" style="width:56px;height:56px;border-radius:12px"></span><div style="display:grid;gap:8px"><span class="skel skel-line" style="width:45%"></span><span class="skel skel-line sm" style="width:70%"></span></div><span></span></div>
      <div class="pdp-chips" v-if="rv.loaded" role="group" aria-label="按星级筛选评价">
        <button v-for="f in rvFilters" :key="f.k" type="button" :class="{on:rFilter===f.k}" :aria-pressed="rFilter===f.k" @click="setFilter(f.k)">{{ f.n }}</button>
      </div>
      <article class="pdp-rv" :class="{focus: focusReviewId && String(r.id)===focusReviewId}" :data-review-id="r.id" v-for="r in rv.items" :key="r.id">
        <div class="pdp-av"><img v-if="r.av" :src="r.av" alt=""><template v-else>{{ (r.u || '匿').slice(0, 1) }}</template></div>
        <div class="main">
          <div class="pdp-rv-top"><span class="who">{{ r.u }}</span><span class="pdp-stars">{{ stars(r.star) }}</span></div>
          <small class="meta">{{ meta(r) }}</small>
          <p class="tx">{{ r.c }}</p>
          <div class="imgs" v-if="r.imgs && r.imgs.length"><img v-for="(im,ix) in r.imgs" :key="ix" :src="im" alt="评价图片"></div>
          <button class="pdp-up" type="button" :class="{on:r.upped}" :aria-pressed="r.upped" @click="useful(r)">👍 有用 {{ r.up }}</button>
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
    <div class="head"><h3>同品类精选推荐</h3><small>为您挑选的相关好物</small></div>
    <div class="grid">
      <article v-for="r in related" :key="r.id" class="pdp-rel-card" tabindex="0" role="link" :aria-label="'查看 '+r.n" @click="go('#/item/'+r.id)" @keyup.enter="go('#/item/'+r.id)">
        <thumb :p="r"></thumb>
        <div class="name">{{ r.n }}</div>
        <div class="price"><small>¥</small>{{ money(r.p) }}<s v-if="r.o!=null && r.o > r.p">¥{{ money(r.o) }}</s><span>已售 {{ sold(r.s) }}</span></div>
      </article>
    </div>
  </section>
  <div class="mask pdp-zoom-mask" v-if="zoom" role="dialog" aria-modal="true" aria-label="商品图片放大查看" tabindex="-1" @click.self="zoom=false" @keydown.esc="zoom=false">
    <div class="pdp-zoom-panel">
      <button class="pdp-zoom-close" type="button" ref="zoomClose" aria-label="关闭放大查看" @click="zoom=false">×</button>
      <img :src="p.img" :alt="p.n">
      <div class="pdp-zoom-cap">{{ p.n }}<span>商品实拍预览</span></div>
    </div>
  </div>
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
    <span class="state-ico err"><svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><circle cx="12" cy="12" r="9"/><path d="M12 8v5M12 16h.01" stroke-linecap="round"/></svg></span>
    <div class="state-title">{{ loadError || '未找到该商品' }}</div>
    <div class="state-sub">该商品可能已下架或链接有误，去首页看看其他精选好物吧</div>
    <button class="state-btn" type="button" @click="go('#/')">返回商城首页</button>
  </div></div>`,
};
