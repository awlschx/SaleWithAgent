Comps.ProductCard = {
  props: { p: Object },
  computed: {
    isFav() { return Store.favs.some(id => String(id) === String(this.p.id)); },
    saved() {
      const p = this.p;
      if (!p || p.o == null || p.o <= p.p) return 0;
      return Math.round((p.o - p.p) * 100) / 100;
    },
  },
  methods: {
    quick() { return Cart.add(this.p.id, 1, this.p.specs?.[0]); },
    fav() { return Fav.toggle(this.p.id); },
  },
  template: `<article class="card" @click="go('#/item/'+p.id)">
    <thumb :p="p"></thumb>
    <div class="card-badges" v-if="p.stock===0 || saved > 0">
      <span class="card-badge soldout" v-if="p.stock===0">已售罄</span>
      <span class="card-badge save" v-else-if="saved > 0">省 ¥{{ saved }}</span>
    </div>
    <button class="fav" type="button" :class="{on:isFav}" :aria-pressed="isFav" :aria-label="isFav ? '取消收藏' : '收藏商品'" @click.stop="fav">
      <svg width="11" height="11" viewBox="0 0 24 24" :fill="isFav ? 'currentColor' : 'none'" stroke="currentColor" stroke-width="2" aria-hidden="true"><path d="M12 20.5s-7.5-4.7-9.3-9.2C1.4 8 3.2 4.9 6.4 4.9c2 0 3.6 1.1 4.6 2.7 1-1.6 2.6-2.7 4.6-2.7 3.2 0 5 3.1 3.7 6.4-1.8 4.5-9.3 9.2-9.3 9.2z" stroke-linejoin="round"/></svg>
      <span>{{ isFav ? '已收藏' : '收藏' }}</span>
    </button>
    <div class="nm">{{ p.n }}</div>
    <div class="tg">
      <em class="cat-pill" v-if="p.c">{{ p.c }}</em>
      <em v-if="p.freeShipping">包邮</em>
      <em v-if="p.nextDay">次日达</em>
    </div>
    <div class="pr"><small>¥</small><b>{{ p.p }}</b><s v-if="p.o!=null && p.o > p.p">¥{{ p.o }}</s><span class="sd">已售 {{ sold(p.s) }}</span></div>
    <button class="add" type="button" :disabled="p.stock===0||S.pending.cart" @click.stop="quick">{{ p.stock===0 ? '暂时缺货' : '加入购物车' }}</button>
  </article>`,
};
