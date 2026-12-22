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
    /* tab 由 URL 决定：#/favorites/goods、#/favorites/shops */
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
    /* 优先用「返回完整商品」的接口；后端没实现时退回 id 列表 + 已加载的商品缓存 */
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
    /* 不走 Fav.toggle：它把异常吞了，这里需要知道成功与否才能决定要不要从列表移除 */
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
  <div class="crumb"><a @click="go('#/')">首页</a> / 收藏夹</div>

  <div class="box">
    <div class="bh"><h3>我的收藏</h3><small>取消收藏会立即生效</small></div>
    <div class="tabs" style="margin-top:14px">
      <a :class="{on:tab==='goods'}" @click="setTab('goods')">收藏的商品（{{ goods.length }}）</a>
      <a :class="{on:tab==='shops'}" @click="setTab('shops')">收藏的店铺（{{ shops.length }}）</a>
    </div>

    <template v-if="tab==='goods'">
      <div class="empty" v-if="loading">正在加载收藏商品…</div>
      <div class="empty" v-else-if="goodsError">{{ goodsError }}</div>
      <div class="empty" v-else-if="!goods.length">还没有收藏商品，去 <a @click="go('#/')">首页</a> 看看喜欢的吧</div>
      <div class="od" v-else style="margin-bottom:0">
        <div class="oi" :class="{focus: focusProductId && String(p.id)===focusProductId}" :data-product-id="p.id" v-for="p in goods" :key="p.id" @click="open(p.id)"><thumb :p="p"></thumb>
          <div><div>{{ p.n }}</div><div class="sp">¥{{ p.p }}<template v-if="p.o!=null"> · 原价 ¥{{ p.o }}</template></div></div>
          <div><a class="rvlink" @click.stop="removeGoods(p)">取消收藏</a></div></div>
      </div>
    </template>

    <template v-else>
      <div class="empty" v-if="shopsLoading">正在加载收藏店铺…</div>
      <div class="empty" v-else-if="shopsError">{{ shopsError }}</div>
      <div class="empty" v-else-if="!shops.length">还没有收藏的店铺</div>
      <div class="od" v-else style="margin-bottom:0">
        <div class="oi" v-for="s in shops" :key="s.id"><thumb :p="{ img: s.logo, c: s.n, h: 200 }"></thumb>
          <div><div>{{ s.n }}</div><div class="sp">{{ s.desc || '暂无店铺简介' }}<template v-if="s.goods"> · {{ s.goods }} 件商品</template></div></div>
          <div><a class="rvlink" @click.stop="removeShop(s)">取消收藏</a></div></div>
      </div>
    </template>
  </div>
</div>`,
};
