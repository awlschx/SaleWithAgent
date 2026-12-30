/* 首页：分类导航、领券、真实秒杀数据与服务端商品查询。 */
const QUICK_CATEGORY_LIMIT = 5;

Comps.HomeView = {
  data: () => ({
    categories: [], categoriesLoading: false, categoriesFailed: false, categoryPickerOpen: false,
    si: 0, now: Date.now(), touch: null, imageFailed: false,
    seckillActivities: [], seckillLoading: false,
  }),
  computed: {
    shown() { return Store.catalogView; },
    flash() { return Store.flash; },
    hasFilter() { return !!(Store.q || Store.cat); },
    quickCategories() { return this.categories.slice(0, QUICK_CATEGORY_LIMIT); },
    otherCategorySelected() {
      return !!Store.cat && !this.quickCategories.some(c => c.name === Store.cat);
    },
    /* 真实秒杀活动商品（新秒杀系统）；无活动时首页退回旧 flash 展示，但入口仍指向秒杀专区 */
    seckillProducts() {
      const out = [];
      for (const a of this.seckillActivities) {
        for (const p of (a.products || [])) {
          out.push({
            ...p,
            activityId: a.id,
            activityName: a.name,
            activityStartAt: a.startAt,
            activityEndAt: a.endAt,
            activityStatus: a.status,
            frozen: a.frozen,
            admissionEnabled: a.admissionEnabled,
          });
        }
      }
      return out;
    },
    seckillShow() { return this.seckillProducts.slice(0, 5); },
    slides() {
      const themes = SLIDES.map(s => ({ ...s, id: s.art, lt: 'CATEGORY', lv: s.cat }));
      if (!Store.banners.length) return themes;
      return Store.banners.map(b => {
        const type = b.lt.toUpperCase();
        const theme = themes.find(s => s.cat === b.lv);
        return { ...b, lt: type, art: theme?.art || '' };
      });
    },
    slide() { return this.slides[this.si] || this.slides[0]; },
    bannerLabel() {
      const slide = this.slide;
      if (slide.lt !== 'CATEGORY') return slide.b || '查看详情';
      const category = this.bannerCategory(slide.lv);
      if (category === slide.lv && slide.b) return slide.b;
      return category ? '浏览' + category : '查看分类';
    },
    artwork() {
      if (this.slide.img && !this.imageFailed) return this.slide.img;
      return this.slide.art ? 'img/' + this.slide.art + '.webp' : '';
    },
    filter() { return [Store.cat, Store.q]; },
  },
  watch: {
    filter() { Catalog.load(); },
    'S.user'() { this.loadSeckill(); Catalog.loadBanners(); },
    slides() { this.si = 0; this.imageFailed = false; },
    si() { this.imageFailed = false; },
  },
  methods: {
    async loadCategories() {
      if (this.categoriesLoading) return;
      this.categoriesLoading = true;
      this.categoriesFailed = false;
      try {
        this.categories = await API.getCategories();
      } catch (e) {
        this.categoriesFailed = true;
      } finally {
        this.categoriesLoading = false;
      }
    },
    categoryIcon(name) { return CATEGORY_ICONS.get(name); },
    pick(c) {
      this.categoryPickerOpen = false;
      Store.cat = c;
      Store.q = '';
      this.$nextTick(() => this.$refs.list?.scrollIntoView());
    },
    clearFilters() { this.pick(''); },
    bannerCategory(target) {
      if (this.categories.some(c => c.name === target)) return target;
      // 内置主题链接兼容旧库的小类和开发种子的宽分类。
      const alternate = SLIDES.find(s => s.cat === target)?.alternateCat;
      return this.categories.find(c => c.name === alternate)?.name || '';
    },
    setSort(k) {
      Store.catalogAsc = k === 'price' && Store.catalogSort === 'price' ? !Store.catalogAsc : k !== 'sales';
      Store.catalogSort = k;
      Catalog.load();
    },
    turn(d) { this.si = (this.si + d + this.slides.length) % this.slides.length; },
    swipe(e) {
      if (!this.touch) return;
      const { clientX, clientY } = e.changedTouches[0];
      const dx = clientX - this.touch.clientX;
      if (Math.abs(dx) > Math.max(50, Math.abs(clientY - this.touch.clientY))) this.turn(dx < 0 ? 1 : -1);
      this.touch = null;
    },
    /* 按 linkType 分发：类型决定动作，目标提供参数 */
    openBanner(s) {
      switch (s.lt) {
        case 'PRODUCT': return go('#/item/' + encodeURIComponent(s.lv));
        case 'COUPON': return this.$root.showCoupons();
        case 'ROUTE':
          if (['support', 'messages', 'seckill', 'me/coupons', 'me/orders'].includes(s.lv)) go('#/' + s.lv);
          return;
        case 'URL': if (/^https?:\/\//i.test(s.lv || '')) location.href = s.lv; return;
        case 'CATEGORY': {
          const category = this.bannerCategory(s.lv);
          if (category) return this.pick(category);
          this.categoryPickerOpen = true;
          return;
        }
        default: return;
      }
    },
    async loadSeckill() {
      if (!Store.user) { this.seckillActivities = []; return; }
      if (this.seckillLoading) return;
      this.seckillLoading = true;
      try { this.seckillActivities = await API.getSeckillActivities(); }
      catch (e) { this.seckillActivities = []; }
      finally { this.seckillLoading = false; }
    },
    /* 新秒杀活动状态以服务端活动时间/冻结状态为准，前端只负责展示与禁用 */
    skState(p) {
      if (p.activityStatus === 2) return 'ENDED';
      if (p.admissionEnabled === false) return 'UNAVAILABLE';
      if (p.frozen === 1) return 'FROZEN';
      if (this.now < p.activityStartAt) return 'NOT_STARTED';
      if (this.now >= p.activityEndAt) return 'ENDED';
      return 'ACTIVE';
    },
    skStateText(p) {
      return { UNAVAILABLE: '暂未开放', ENDED: '已结束', FROZEN: '活动已停止', NOT_STARTED: '即将开始', ACTIVE: '进行中' }[this.skState(p)];
    },
    skTimeText(p) {
      const st = this.skState(p);
      if (st === 'NOT_STARTED') return '距开始 ' + fmtCountdown(p.activityStartAt - this.now);
      if (st === 'ACTIVE') return '距结束 ' + fmtCountdown(p.activityEndAt - this.now);
      return st === 'ENDED' ? '活动已结束' : '活动已暂停';
    },
    skStockText(p) {
      if (p.stock == null) return '库存以提交结果为准';
      return p.stock > 0 ? '可抢 ' + p.stock + ' 件' : '已抢光';
    },
    skButtonText(p) {
      if (this.skState(p) === 'NOT_STARTED') return '未开始';
      if (this.skState(p) !== 'ACTIVE') return this.skStateText(p);
      if (p.stock != null && p.stock <= 0) return '已抢光';
      return '立即抢购';
    },
    canSkBuy(p) {
      return this.skState(p) === 'ACTIVE' && (p.stock == null || p.stock > 0);
    },
    goSeckill(p) {
      if (!Auth.require()) return;
      Store.seckillFocus = p ? { activityId: p.activityId, productId: p.productId } : null;
      go('#/seckill');
    },
    /* 秒杀剩余时间：未开始 → 即将开始；已结束或无场次 → 返回空串，交给旧进度条兜底 */
    flashLeft(p) {
      if (p.fStart && p.fStart > this.now) return '即将开始';
      if (!p.fEnd || p.fEnd <= this.now) return '';
      const ms = p.fEnd - this.now;
      const d = Math.floor(ms / 864e5);
      const h = Math.floor(ms / 36e5) % 24;
      const m = Math.floor(ms / 6e4) % 60;
      const s = Math.floor(ms / 1e3) % 60;
      return d > 0 ? `剩 ${d} 天 ${pad(h)}:${pad(m)}:${pad(s)}` : `剩 ${pad(h)}:${pad(m)}:${pad(s)}`;
    },
  },
  mounted() {
    this.loadCategories();
    const pos = Catalog.position;
    Catalog.position = null;
    if (pos && pos.q === Store.q && pos.cat === Store.cat && this.shown.length) {
      this.frame = requestAnimationFrame(() => window.scrollTo(0, pos.top));
    } else {
      Catalog.load();
      if (this.hasFilter) this.$nextTick(() => this.$refs.list.scrollIntoView());
    }
    Catalog.loadFlash();
    Catalog.loadBanners();
    this.loadSeckill();
    /* 倒计时每秒推进：只在确实有秒杀场次时更新状态，避免整页无意义重渲染 */
    this.tick = setInterval(() => {
      if (this.seckillActivities.length || this.flash.some(p => p.fEnd)) this.now = Date.now();
    }, 1000);
  },
  unmounted() { cancelAnimationFrame(this.frame); clearInterval(this.tick); },
  template: `<div class="w storefront">
  <section class="campaign" aria-label="本期精选" aria-roledescription="轮播" v-if="!hasFilter"
    :class="{'custom-art':slide.img&&!imageFailed,'no-art':!artwork}"
    :style="!artwork?{background:slide.bg}:null"
    @touchstart.passive="touch=$event.touches[0]" @touchend.passive="swipe"
    @keydown.left.prevent="turn(-1)" @keydown.right.prevent="turn(1)">
    <img v-if="artwork" :key="artwork" class="campaign-art" :src="artwork" alt="" fetchpriority="high" @error="imageFailed=true">
    <div class="campaign-copy" :key="slide.id" aria-live="polite">
      <span class="edition"><i></i> 深星空精选 <span>/</span> SELECTED</span>
      <h1 :class="{compact:slide.t.length>9}">{{ slide.t }}</h1>
      <p v-if="slide.d">{{ slide.d }}</p>
      <button v-if="slide.lt==='COUPON'||(slide.lt!=='NONE'&&slide.lv)" class="campaign-link" @click="openBanner(slide)">{{bannerLabel}}<s-icon name="arrow" size="18"></s-icon></button>
    </div>
    <template v-if="slides.length>1">
      <div class="pager">
        <button v-for="(s,i) in slides" :key="s.id" :aria-label="'第'+(i+1)+'张 '+s.t" :aria-current="i===si?'true':null" @click="si=i"></button>
      </div>
      <div class="turn">
        <button aria-label="上一张" @click="turn(-1)"><s-icon name="back"></s-icon></button>
        <button aria-label="下一张" @click="turn(1)"><s-icon name="next"></s-icon></button>
      </div>
    </template>
  </section>

  <section ref="list" id="catalog" aria-label="商品目录" :aria-busy="S.catalogLoading">
    <div class="result-title" v-if="hasFilter">
      <h1>{{S.q?'“'+S.q+'” 的搜索结果':S.cat}}</h1>
      <span aria-live="polite">{{ S.catalogLoading ? '正在查找…' : '共 '+S.catalogTotal+' 件商品' }}</span>
      <button @click="clearFilters">清除筛选 <s-icon name="close" size="15"></s-icon></button>
    </div>
    <div class="catalog-bar">
      <div class="category-nav">
        <nav aria-label="商品分类" class="departments">
          <button type="button" :aria-pressed="!S.cat" @click="clearFilters"><s-icon name="grid"></s-icon>全部</button>
          <button v-for="c in quickCategories" :key="c.name" type="button" :aria-pressed="S.cat===c.name" @click="pick(c.name)">
            <s-icon v-if="categoryIcon(c.name)" :name="categoryIcon(c.name)"></s-icon><span>{{ c.name }}</span>
          </button>
        </nav>
        <button v-if="categories.length>quickCategories.length||categoriesFailed||categoriesLoading"
          type="button" class="category-more" :class="{on:otherCategorySelected}" aria-haspopup="dialog" @click="categoryPickerOpen=true">
          更多分类 <s-icon name="down" size="16"></s-icon>
        </button>
      </div>
      <div class="ordering" role="group" aria-label="排序">
        <button v-for="[k,label] in [['def','综合'],['sales','销量'],['price','价格']]" :key="k"
          :aria-pressed="S.catalogSort===k" @click="setSort(k)">
          {{label}}<svg v-if="k==='price'" width="10" height="16" viewBox="0 0 10 16" fill="currentColor" :aria-label="S.catalogSort==='price'?(S.catalogAsc?'从低到高':'从高到低'):'切换排序'">
            <path d="M1 6 5 1l4 5Z" :opacity="S.catalogSort==='price'&&!S.catalogAsc ? 0.3 : 1"/>
            <path d="M1 10h8l-4 5Z" :opacity="S.catalogSort==='price'&&S.catalogAsc ? 0.3 : 1"/>
          </svg>
        </button>
      </div>
      <button class="mobile-coupons" @click="$root.showCoupons"><s-icon name="ticket" size="17"></s-icon>领券中心</button>
    </div>
    <shop-dialog v-if="categoryPickerOpen" class="category-picker" title="商品分类" @dismiss="categoryPickerOpen=false">
      <p v-if="categoriesLoading" class="category-status" role="status">正在加载分类…</p>
      <div v-else-if="categoriesFailed" class="category-status">
        <p role="alert">暂时无法加载分类</p>
        <button class="state-btn" type="button" @click="loadCategories">重新加载</button>
      </div>
      <p v-else-if="!categories.length" class="category-status">暂无商品分类</p>
      <div v-else class="category-choices">
        <button v-for="c in categories" :key="c.name" :aria-pressed="S.cat===c.name" type="button" @click="pick(c.name)">
          <b>{{ c.name }}</b><small v-if="c.desc">{{ c.desc }}</small>
        </button>
      </div>
    </shop-dialog>
    <div class="grid" v-if="S.catalogLoading&&!shown.length" aria-label="正在加载商品">
      <div class="skel-card" v-for="n in 8" :key="n"><span class="skel skel-sq"></span><span class="skel skel-line"></span><span class="skel skel-line sm"></span></div>
    </div>
    <div v-else-if="shown.length" class="grid" :class="{refreshing:S.catalogLoading}">
      <product-card v-for="p in shown" :key="p.id" :p="p"></product-card>
    </div>
    <div v-else-if="S.catalogError" class="state-box" role="alert">
      <span class="state-ico"><s-icon name="bag" size="25"></s-icon></span>
      <h2 class="state-title">暂时无法加载商品</h2>
      <p class="state-sub">请检查网络连接，稍后再试</p>
      <button class="state-btn" @click="Catalog.load()">重新加载</button>
    </div>
    <div v-else class="state-box">
      <span class="state-ico"><s-icon name="search" size="25"></s-icon></span>
      <h2 class="state-title">没有找到匹配的商品</h2>
      <p class="state-sub">试试更短的关键词，或浏览其他分类</p>
      <button class="state-btn" @click="clearFilters">查看全部商品</button>
    </div>
    <button class="more" v-if="S.catalogHasMore" :disabled="S.catalogLoading" @click="Catalog.loadMore()">{{S.catalogLoading?'加载中…':S.catalogError?'加载失败，点击重试':'加载更多'}}<s-icon name="down" size="16"></s-icon></button>
  </section>
  <section class="deals" v-if="!hasFilter && (seckillShow.length || flash.length)">
    <div class="bh"><h3>限时秒杀</h3><button class="sk-entry" type="button" @click="goSeckill()">进入秒杀专区 →</button></div>
    <div class="flash" v-if="seckillShow.length">
      <div class="fi sk-home-item" v-for="p in seckillShow" :key="p.activityId+'-'+p.productId">
        <thumb :p="{ n: p.name, h: p.hue, c: p.category, img: p.img }"></thumb>
        <div class="nm">{{ p.name }}</div>
        <div class="fp">¥{{ p.price }}<s v-if="p.originalPrice != null && p.originalPrice > p.price">¥{{ p.originalPrice }}</s></div>
        <div class="sk-line"><span class="sp">{{ p.activityName }}</span><b class="sk-state" :class="'sk-' + skState(p)">{{ skStateText(p) }}</b></div>
        <div class="sk-line"><span class="sp">{{ skStockText(p) }}</span><span class="sp">{{ skTimeText(p) }}</span></div>
        <button class="sk-buy" type="button" :disabled="!canSkBuy(p)" @click="goSeckill(p)">{{ skButtonText(p) }}</button>
      </div>
    </div>
    <div class="flash" v-else>
      <div class="fi" tabindex="0" @keydown.enter.self="go('#/item/'+p.id)" v-for="p in flash" :key="p.id" @click="go('#/item/'+p.id)">
        <thumb :p="p"></thumb>
        <div class="nm">{{ p.n }}</div>
        <div class="fp" v-if="p.f!=null">¥{{ p.f }}<s>¥{{ p.p }}</s></div>
        <div class="fp" v-else>¥{{ p.p }}</div>
        <div class="bar" v-if="p.fStock===0" style="opacity:.6"><span>已抢光</span></div>
        <div class="bar" v-else-if="flashLeft(p)"><span>{{ flashLeft(p) }}</span></div>
        <div class="bar" v-else-if="p.pct!=null"><i :style="{width:p.pct+'%'}"></i><span>已抢 {{ p.pct }}%</span></div>
        <button class="sk-buy" type="button" @click.stop="goSeckill()">进入秒杀专区</button>
      </div>
    </div>
  </section>

</div>`,
};
