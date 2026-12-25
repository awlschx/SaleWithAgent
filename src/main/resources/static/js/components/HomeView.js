/* 首页：分类导航、领券、真实秒杀数据与服务端商品查询。 */
Comps.HomeView = {
  data: () => ({
    cats: CATS, si: 0, now: Date.now(),
    seckillActivities: [], seckillLoading: false,
  }),
  computed: {
    pool() { return Store.couponPool; },
    shown() { return Store.catalogView; },
    flash() { return Store.flash; },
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
        backgroundImage: `linear-gradient(180deg, rgba(0,0,0,.16), rgba(0,0,0,.42)), url("${s.img}")`,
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
    this.timer = setInterval(() => this.turn(1), 5000);
    /* 倒计时每秒推进：只在确实有秒杀场次时更新状态，避免整页无意义重渲染 */
    this.tick = setInterval(() => {
      if (this.seckillActivities.length || this.flash.some(p => p.fEnd)) this.now = Date.now();
    }, 1000);
  },
  unmounted() { clearInterval(this.timer); clearInterval(this.tick); },
  template: `<div class="w">
  <section class="hero">
    <ul class="cats"><li v-for="c in cats" :key="c.n" :class="{on:S.cat===c.n}" @click="pick(c.n)"><b>{{ c.n }}</b><span>{{ c.s }}</span></li></ul>
    <div class="car">
      <div class="sl" v-for="(s,i) in slides" :key="s.id ?? i" :class="{on:si===i}" :style="bannerStyle(s)"><h2>{{ s.t }}</h2><p>{{ s.d }}</p><button @click="openBanner(s)">{{ s.b }}</button></div>
      <button class="ar l" @click="turn(-1)" aria-label="上一张">&lt;</button><button class="ar r" @click="turn(1)" aria-label="下一张">&gt;</button>
      <div class="dots"><i v-for="(s,i) in slides" :key="i" :class="{on:si===i}" @click="si=i"></i></div>
    </div>
    <div class="hbn" v-if="sideBanners.length">
      <div class="hb" v-for="s in sideBanners" :key="s.id" :style="bannerStyle(s)" @click="openBanner(s)"><b>{{ s.t }}</b><small>{{ s.d }}</small></div>
    </div>
  </section>
  <section class="box"><div class="bh"><h3>领券中心</h3><small>领取资格、有效期与使用规则由服务端校验</small></div>
    <div class="cpl"><coupon-card v-for="c in pool" :key="c.id" :c="c"><button :disabled="S.pending.coupon||Coupons.owned(c)" @click="Coupons.claim(c)">{{ Coupons.owned(c) ? '已领取' : '立即领取' }}</button></coupon-card></div>
    <div class="empty" v-if="!pool.length">暂无可以领取的优惠券</div></section>
  <section class="box" v-if="seckillShow.length || flash.length">
    <div class="bh"><h3>限时秒杀</h3><small>活动价格与倒计时以服务端数据为准</small><button class="sk-entry" @click="goSeckill()">进入秒杀专区</button></div>
    <div class="flash" v-if="seckillShow.length">
      <div class="fi sk-home-item" v-for="p in seckillShow" :key="p.activityId+'-'+p.productId">
        <thumb :p="{ h: p.hue, c: p.category, img: p.img }"></thumb>
        <div class="nm">{{ p.name }}</div>
        <div class="fp">¥{{ p.price }}<s v-if="p.originalPrice != null && p.originalPrice > p.price">¥{{ p.originalPrice }}</s></div>
        <div class="sk-line"><span class="sp">{{ p.activityName }}</span><b class="sk-state" :class="'sk-' + skState(p)">{{ skStateText(p) }}</b></div>
        <div class="sk-line"><span class="sp">{{ skStockText(p) }}</span><span class="sp">{{ skTimeText(p) }}</span></div>
        <button class="sk-buy" :disabled="!canSkBuy(p)" @click="goSeckill(p)">{{ skButtonText(p) }}</button>
      </div>
    </div>
    <div class="flash" v-else>
      <div class="fi" v-for="p in flash" :key="p.id" @click="go('#/item/'+p.id)"><thumb :p="p"></thumb><div class="nm">{{ p.n }}</div>
        <div class="fp" v-if="p.f!=null">¥{{ p.f }}<s>¥{{ p.p }}</s></div>
        <div class="fp" v-else>¥{{ p.p }}</div>
        <div class="bar" v-if="p.fStock===0" style="opacity:.6"><span>已抢光</span></div>
        <div class="bar" v-else-if="flashLeft(p)"><span>{{ flashLeft(p) }}</span></div>
        <div class="bar" v-else-if="p.pct!=null"><i :style="{width:p.pct+'%'}"></i><span>已抢 {{ p.pct }}%</span></div>
        <button class="sk-buy" @click.stop="goSeckill()">进入秒杀专区</button>
      </div>
    </div>
  </section>
  <section class="box" ref="list">
    <div class="chips mchips"><a v-for="c in cats" :key="c.n" :class="{on:S.cat===c.n}" @click="pick(c.n)">{{ c.n }}</a></div>
    <div class="tabs"><a v-for="s in [['def','综合'],['sales','销量'],['price','价格']]" :key="s[0]" :class="{on:S.catalogSort===s[0]}" @click="setSort(s[0])">{{ s[1] }}<template v-if="s[0]==='price'">{{ S.catalogAsc ? ' ↑' : ' ↓' }}</template></a>
      <span class="cnt">{{ S.q ? '“'+S.q+'” · ' : '' }}{{ S.cat==='全部' ? '' : S.cat + ' · ' }}共 {{ S.catalogTotal }} 件商品</span></div>
    <div class="grid"><product-card v-for="p in shown" :key="p.id" :p="p"></product-card></div>
    <div class="empty" v-if="S.catalogLoading">正在加载商品…</div>
    <div class="empty" v-else-if="S.catalogError">商品加载失败：{{ S.catalogError }}</div>
    <div class="empty" v-else-if="!shown.length">没有找到相关商品，换个关键词试试，或 <a @click="S.q='';S.cat='全部'">查看全部商品</a></div>
    <button class="more" v-if="S.catalogHasMore" :disabled="S.catalogLoading" @click="Catalog.loadMore()">{{ S.catalogLoading ? '加载中…' : '加载更多' }}</button>
  </section></div>`,
};
