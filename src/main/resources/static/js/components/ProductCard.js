Comps.ProductCard = {
  props: { p: Object, saved: Boolean, busy: Boolean },
  emits: ['remove'],
  computed: {
    isFav() { return this.saved || Store.favs.some(id => String(id) === String(this.p.id)); },
  },
  methods: {
    quick() {
      if (this.p.specs?.length > 1) return go('#/item/' + this.p.id);
      return Cart.add(this.p.id, 1, this.p.specs?.[0]);
    },
  },
  template: `<article class="product">
    <a class="product-link" @click.exact="Catalog.remember(p.id)" :href="'#/item/'+p.id">
      <thumb :p="p"></thumb>
      <span class="stock-label" v-if="p.stock===0">已售罄</span>
      <h3>{{p.n}}</h3>
    </a>
    <button class="wish" type="button" :aria-pressed="isFav" :aria-label="(isFav?'取消收藏':'收藏')+p.n" :disabled="busy || S.pending.favorite" @click="saved?$emit('remove'):Fav.toggle(p.id)">
      <s-icon name="heart" size="19"></s-icon>
    </button>
    <div class="product-foot">
      <div>
        <div class="product-price"><small>¥</small>{{p.p}}<s v-if="p.o!=null && p.o>p.p">¥{{p.o}}</s></div>
        <div class="product-info"><span v-if="p.freeShipping">包邮</span><span v-if="p.nextDay">次日达</span>已售 {{sold(p.s)}}</div>
      </div>
      <button class="quick" :disabled="p.stock===0||S.pending.cart" @click="quick"
        :aria-label="(p.specs?.length>1?'选择规格':'加入购物车')+' '+p.n" :title="p.specs?.length>1?'选择规格':'加入购物车'">
        <s-icon name="add" size="21"></s-icon>
      </button>
    </div>
  </article>`,
};
