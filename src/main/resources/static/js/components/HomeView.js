/* 首页：分类导航、领券、真实秒杀数据与服务端商品查询。 */
Comps.HomeView = {
  data: () => ({
    cats: CATS, si: 0, now: Date.now(), paused: false,
    seckillActivities: [], seckillLoading: false,
  }),
  computed: {
    pool() { return Store.couponPool; },
    shown() { return Store.catalogView; },
    flash() { return Store.flash; },
    hasFilter() { return !!(Store.q || (Store.cat && Store.cat !== '全部')); },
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
    /* 服务端配置优先；接口未就绪时回退到内置 SLIDES，并把两种结构归一化 */
    slides() {
      if (Store.banners.length) return Store.banners;
      return SLIDES.map(s => ({ id: 'legacy-' + s.cat, t: s.t, d: s.d, b: s.b, bg: s.bg, lt: 'CATEGORY', lv: s.cat }));
    },
    /* 右侧三行 banner：取轮播配置的前三张 */
    sideBanners() { return this.slides.slice(0, 3); },
  },
  watch: {
    'S.cat'() { Catalog.load(); },
    'S.q'() { Catalog.load(); },
    'S.user'() { this.loadSeckill(); },
    /* 数据源切换后长度可能变短，避免 si 越界导致一张都不显示 */
    slides(n) { if (this.si >= n.length) this.si = 0; },
  },
  methods: {
    pick(c) {
      Store.cat = c;
      Store.q = '';
      this.$nextTick(() => this.$refs.list?.scrollIntoView({ behavior: 'smooth' }));
    },
    clearFilters() {
      Store.q = '';
      Store.cat = '全部';
    },
    setSort(k) {
      Store.catalogAsc = k === 'price' && Store.catalogSort === 'price' ? !Store.catalogAsc : true;
      Store.catalogSort = k;
      Catalog.load();
    },
    turn(d) {
      const n = this.slides.length;
      if (!n) return;
      this.si = (this.si + d + n) % n;
    },
    /* 有图就用图（叠一层暗色保证白字可读），没图退回背景色 */
    bannerStyle(s) {
      if (!s.img) return { background: s.bg };
      return {
        backgroundImage: `linear-gradient(180deg, rgba(0,0,0,.18), rgba(0,0,0,.46)), url("${s.img}")`,
        backgroundSize: 'cover',
        backgroundPosition: 'center',
      };
    },
    /* 按 linkType 分发：类型决定动作，目标提供参数 */
    openBanner(s) {
      switch (s.lt) {
        case 'PRODUCT': return go('#/item/' + s.lv);
        case 'COUPON': return go('#/me/coupons');
        case 'URL': if (/^https?:\/\//i.test(s.lv || '')) location.href = s.lv; return;
        case 'CATEGORY': return this.pick(s.lv);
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
    Catalog.load();
    Catalog.loadFlash();
    Catalog.loadBanners();
    this.loadSeckill();
    this.timer = setInterval(() => { if (!this.paused) this.turn(1); }, 5000);
    /* 倒计时每秒推进：只在确实有秒杀场次时更新状态，避免整页无意义重渲染 */
    this.tick = setInterval(() => {
      if (this.seckillActivities.length || this.flash.some(p => p.fEnd)) this.now = Date.now();
    }, 1000);
  },
  unmounted() { clearInterval(this.timer); clearInterval(this.tick); },
  template: `<div class="w">
  <section class="hero">
    <ul class="cats" aria-label="商品分类导航"><li v-for="c in cats" :key="c.n" :class="{on:S.cat===c.n}" @click="pick(c.n)"><b>{{ c.n }}</b><span>{{ c.s }}</span></li></ul>
    <div class="car" @mouseenter="paused=true" @mouseleave="paused=false">
      <div class="sl" v-for="(s,i) in slides" :key="s.id ?? i" :class="{on:si===i}" :style="bannerStyle(s)">
        <span class="sl-eyebrow">SHENXINGKONG CURATED</span>
        <h2>{{ s.t }}</h2><p>{{ s.d }}</p>
        <button type="button" @click="openBanner(s)">{{ s.b }} <span aria-hidden="true">→</span></button>
      </div>
      <button class="ar l" type="button" @click="turn(-1)" aria-label="上一张"><svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2"><path d="m15 18-6-6 6-6" stroke-linecap="round" stroke-linejoin="round"/></svg></button>
      <button class="ar r" type="button" @click="turn(1)" aria-label="下一张"><svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2"><path d="m9 18 6-6-6-6" stroke-linecap="round" stroke-linejoin="round"/></svg></button>
      <div class="dots"><i v-for="(s,i) in slides" :key="i" :class="{on:si===i}" @click="si=i"></i></div>
    </div>
    <div class="hbn" v-if="sideBanners.length">
      <div class="hb" v-for="s in sideBanners" :key="s.id" :style="bannerStyle(s)" @click="openBanner(s)"><b>{{ s.t }}</b><small>{{ s.d }}</small><span class="hb-arrow" aria-hidden="true">{{ s.b || '立即查看' }} →</span></div>
    </div>
  </section>

  <section class="box">
    <div class="bh"><h3>领券中心</h3><small>领取资格、有效期与使用规则由服务端实时校验</small></div>
    <div class="cpl" v-if="pool.length"><coupon-card v-for="c in pool" :key="c.id" :c="c"><button type="button" :disabled="S.pending.coupon||Coupons.owned(c)" @click="Coupons.claim(c)">{{ Coupons.owned(c) ? '已领取' : '立即领取' }}</button></coupon-card></div>
    <div class="state-box" v-else style="padding:28px 14px">
      <span class="state-ico"><svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7"><path d="M4 7a2 2 0 0 1 2-2h12a2 2 0 0 1 2 2v3a2 2 0 0 0 0 4v3a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2v-3a2 2 0 0 0 0-4V7Z"/><path d="M9 9h.01M15 15h.01M9.5 14.5l5-5" stroke-linecap="round"/></svg></span>
      <div class="state-title">当前暂无可领取的优惠券</div>
      <div class="state-sub">新活动上线后将在此同步展示，也可在结算页查看已有优惠券</div>
    </div>
  </section>

  <section class="box" v-if="seckillShow.length || flash.length">
    <div class="bh"><h3>限时秒杀</h3><small>活动库存、资格与倒计时以服务端实时数据为准</small><button class="sk-entry" type="button" @click="goSeckill()">进入秒杀专区 →</button></div>
    <div class="flash" v-if="seckillShow.length">
      <div class="fi sk-home-item" v-for="p in seckillShow" :key="p.activityId+'-'+p.productId">
        <thumb :p="{ h: p.hue, c: p.category, img: p.img }"></thumb>
        <div class="nm">{{ p.name }}</div>
        <div class="fp">¥{{ p.price }}<s v-if="p.originalPrice != null && p.originalPrice > p.price">¥{{ p.originalPrice }}</s></div>
        <div class="sk-line"><span class="sp">{{ p.activityName }}</span><b class="sk-state" :class="'sk-' + skState(p)">{{ skStateText(p) }}</b></div>
        <div class="sk-line"><span class="sp">{{ skStockText(p) }}</span><span class="sp">{{ skTimeText(p) }}</span></div>
        <button class="sk-buy" type="button" :disabled="!canSkBuy(p)" @click="goSeckill(p)">{{ skButtonText(p) }}</button>
      </div>
    </div>
    <div class="flash" v-else>
      <div class="fi" v-for="p in flash" :key="p.id" @click="go('#/item/'+p.id)">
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

  <section class="box" ref="list">
    <div class="chips mchips"><a v-for="c in cats" :key="c.n" :class="{on:S.cat===c.n}" @click="pick(c.n)">{{ c.n }}</a></div>
    <div class="tabs">
      <a v-for="s in [['def','综合推荐'],['sales','热销排行'],['price','价格排序']]" :key="s[0]" :class="{on:S.catalogSort===s[0]}" @click="setSort(s[0])">{{ s[1] }}<template v-if="s[0]==='price'">{{ S.catalogAsc ? ' ↑' : ' ↓' }}</template></a>
      <span class="cnt">
        <template v-if="S.q">关键词“<b>{{ S.q }}</b>” · </template>
        <template v-if="S.cat!=='全部'">{{ S.cat }} · </template>
        共 {{ S.catalogTotal }} 件商品
        <a v-if="hasFilter" class="filter-reset" @click="clearFilters">清除筛选 ×</a>
      </span>
    </div>

    <div class="grid" v-if="S.catalogLoading && !shown.length" aria-label="正在加载商品">
      <div class="skel-card" v-for="n in 8" :key="'sk-'+n">
        <span class="skel skel-sq"></span>
        <span class="skel skel-line" style="width:88%"></span>
        <span class="skel skel-line sm" style="width:54%"></span>
        <span class="skel skel-line lg" style="width:42%;margin-top:6px"></span>
        <span class="skel skel-btn"></span>
      </div>
    </div>
    <div class="grid" v-else-if="shown.length">
      <product-card v-for="p in shown" :key="p.id" :p="p"></product-card>
    </div>
    <div class="state-box" v-else-if="S.catalogError">
      <span class="state-ico err"><svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><circle cx="12" cy="12" r="9"/><path d="M12 8v5M12 16h.01" stroke-linecap="round"/></svg></span>
      <div class="state-title">商品列表加载失败</div>
      <div class="state-sub">{{ S.catalogError }}</div>
      <button class="state-btn" type="button" @click="Catalog.load()">重新加载</button>
    </div>
    <div class="state-box" v-else>
      <span class="state-ico"><svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><circle cx="11" cy="11" r="7"/><path d="m20 20-3.8-3.8" stroke-linecap="round"/></svg></span>
      <div class="state-title">没有找到匹配的商品</div>
      <div class="state-sub">试试更换搜索词，或咨询右下角官方智能客服为您导购推荐</div>
      <button class="state-btn" type="button" @click="clearFilters">查看全部商品</button>
    </div>

    <button class="more" type="button" v-if="S.catalogHasMore" :disabled="S.catalogLoading" @click="Catalog.loadMore()">{{ S.catalogLoading ? '加载中…' : '加载更多好物' }}</button>
  </section>
</div>`,
};
