/* 收藏夹页面：收藏的商品 / 收藏的店铺，取消收藏直接落库。 */
Comps.FavoritesView = {
  data() {
    return {
      goods: [], shops: [],
      loading: false, shopsLoading: false,
      goodsError: '', shopsError: '',
      busy: false, focusProductId: '',
    };
  },
  computed: {
    tab() { return Store.route.tab === 'shops' ? 'shops' : 'goods'; },
  },
  async mounted() {
    await this.loadGoods();
    this.consumeUiPreset();
    this.loadShops();
  },
  methods: {
    consumeUiPreset() {
      const p = Store.uiPreset;
      if (!p || p.kind !== 'favorite_remove') return;
      Store.uiPreset = null;
      if (p.productId == null) return;
      this.focusProductId = String(p.productId);
      this.$nextTick(() => {
        const el = Array.from(document.querySelectorAll('.od .oi'))
          .find(node => node.dataset && node.dataset.productId === this.focusProductId);
        if (el && el.scrollIntoView) el.scrollIntoView({ behavior: 'smooth', block: 'center' });
        if (!el) toast('该商品不在当前收藏列表中');
      });
    },
    setTab(k) { go('#/favorites/' + k); },
    open(id) { go('#/item/' + id); },
    async loadGoods() {
      this.loading = true;
      this.goodsError = '';
      try {
        this.goods = await API.getFavoriteProducts();
      } catch (e) {
        try {
          const ids = await API.getFavorites();
          this.goods = ids.map(id => byId(id)).filter(Boolean);
          if (!this.goods.length) this.goodsError = '收藏商品接口暂不可用';
        } catch (e2) {
          this.goodsError = e.message || '收藏商品加载失败';
        }
      } finally {
        this.loading = false;
      }
    },
    async loadShops() {
      this.shopsLoading = true;
      this.shopsError = '';
      try { this.shops = await API.getFavoriteShops(); }
      catch (e) { this.shopsError = e.message || '店铺收藏接口暂不可用'; }
      finally { this.shopsLoading = false; }
    },
    async removeGoods(p) {
      if (this.busy) return;
      this.busy = true;
      try {
        const on = await API.toggleFavorite(p.id);
        if (!on) {
          const index = Store.favs.findIndex(x => String(x) === String(p.id));
          if (index >= 0) Store.favs.splice(index, 1);
          this.goods = this.goods.filter(x => String(x.id) !== String(p.id));
          toast('已取消收藏');
        }
      } catch (e) {
        toast(e.message || '操作失败，请稍后重试');
      } finally {
        this.busy = false;
      }
    },
    async removeShop(s) {
      if (this.busy) return;
      this.busy = true;
      try {
        const on = await API.toggleFavoriteShop(s.id);
        if (!on) {
          this.shops = this.shops.filter(x => String(x.id) !== String(s.id));
          toast('已取消收藏');
        }
      } catch (e) {
        toast(e.message || '操作失败，请稍后重试');
      } finally {
        this.busy = false;
      }
    },
  },
  template: `<div class="w pg">
  <div class="crumb"><a @click="go('#/')">首页</a> / <span>我的收藏夹</span></div>

  <div class="box" style="margin-top:0">
    <div class="bh"><h3>我的收藏</h3><small>心仪好物集中收纳，取消收藏将实时同步至账户</small></div>
    <div class="tabs" style="margin-top:14px">
      <a :class="{on:tab==='goods'}" @click="setTab('goods')">收藏的商品（{{ goods.length }}）</a>
      <a :class="{on:tab==='shops'}" @click="setTab('shops')">收藏的店铺（{{ shops.length }}）</a>
    </div>

    <template v-if="tab==='goods'">
      <div v-if="loading && !goods.length">
        <div class="skel-row" v-for="n in 3" :key="'fgs-'+n"><span class="skel" style="width:64px;height:64px;border-radius:12px"></span><div style="display:grid;gap:8px"><span class="skel skel-line" style="width:55%"></span><span class="skel skel-line sm" style="width:32%"></span></div><span class="skel skel-line" style="width:64%"></span></div>
      </div>
      <div class="state-box" v-else-if="goodsError">
        <span class="state-ico err"><svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><circle cx="12" cy="12" r="9"/><path d="M12 8v5M12 16h.01" stroke-linecap="round"/></svg></span>
        <div class="state-title">收藏商品加载失败</div>
        <div class="state-sub">{{ goodsError }}</div>
        <button class="state-btn" type="button" @click="loadGoods">重新加载</button>
      </div>
      <div class="state-box" v-else-if="!goods.length">
        <span class="state-ico"><svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7"><path d="M12 20.5s-7.5-4.7-9.3-9.2C1.4 8 3.2 4.9 6.4 4.9c2 0 3.6 1.1 4.6 2.7 1-1.6 2.6-2.7 4.6-2.7 3.2 0 5 3.1 3.7 6.4-1.8 4.5-9.3 9.2-9.3 9.2z" stroke-linejoin="round"/></svg></span>
        <div class="state-title">还没有收藏任何商品</div>
        <div class="state-sub">浏览商品时点击右上角爱心，即可收纳至此处方便随时对比</div>
        <button class="state-btn" type="button" @click="go('#/')">去发现好物</button>
      </div>
      <div class="od" v-else style="margin-bottom:0">
        <div class="oi" :class="{focus: focusProductId && String(p.id)===focusProductId}" :data-product-id="p.id" v-for="p in goods" :key="p.id" @click="open(p.id)">
          <thumb :p="p"></thumb>
          <div>
            <div style="font-weight:600">{{ p.n }}</div>
            <div class="sp"><b style="color:var(--pr);font-size:15px">¥{{ p.p }}</b><template v-if="p.o!=null && p.o > p.p"> · <s>¥{{ p.o }}</s></template></div>
          </div>
          <div><button type="button" class="od-refresh" @click.stop="removeGoods(p)">取消收藏</button></div>
        </div>
      </div>
    </template>

    <template v-else>
      <div v-if="shopsLoading && !shops.length">
        <div class="skel-row" v-for="n in 2" :key="'fss-'+n"><span class="skel" style="width:64px;height:64px;border-radius:12px"></span><div style="display:grid;gap:8px"><span class="skel skel-line" style="width:45%"></span><span class="skel skel-line sm" style="width:65%"></span></div><span class="skel skel-line" style="width:64%"></span></div>
      </div>
      <div class="state-box" v-else-if="shopsError">
        <span class="state-ico err"><svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><circle cx="12" cy="12" r="9"/><path d="M12 8v5M12 16h.01" stroke-linecap="round"/></svg></span>
        <div class="state-title">店铺收藏暂不可用</div>
        <div class="state-sub">{{ shopsError }}</div>
      </div>
      <div class="state-box" v-else-if="!shops.length">
        <span class="state-ico"><svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7"><path d="M3 9l2-5h14l2 5M5 9v11h14V9"/><path d="M9 20v-6h6v6"/></svg></span>
        <div class="state-title">还没有收藏的店铺</div>
        <div class="state-sub">您关注的品牌与精选店铺会汇总在此</div>
      </div>
      <div class="od" v-else style="margin-bottom:0">
        <div class="oi" v-for="s in shops" :key="s.id">
          <thumb :p="{ img: s.logo, c: s.n, h: 200 }"></thumb>
          <div>
            <div style="font-weight:600">{{ s.n }}</div>
            <div class="sp">{{ s.desc || '暂无店铺简介' }}<template v-if="s.goods"> · {{ s.goods }} 件商品</template></div>
          </div>
          <div><button type="button" class="od-refresh" @click.stop="removeShop(s)">取消收藏</button></div>
        </div>
      </div>
    </template>
  </div>
</div>`,
};
