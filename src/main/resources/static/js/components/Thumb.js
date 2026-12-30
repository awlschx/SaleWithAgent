/* 服务端图片优先。已知品类缺图时使用标注的示意图，其他商品使用中性占位。 */
const productArt = [
  [/枕/, 'pillow'], [/收纳箱/, 'storage'], [/蜡烛/, 'candle'], [/羽绒/, 'down'],
  [/开衫/, 'cardigan'], [/工装.*裤/, 'cargo'], [/帆布.*鞋/, 'canvas'], [/快充/, 'charger'],
  [/充电支架/, 'stand'], [/卸妆水/, 'remover'], [/防晒/, 'sunscreen'], [/润唇膏/, 'balm'],
  [/面膜/, 'mask'], [/咖啡豆/, 'beans'], [/冷萃/, 'cold'], [/拿铁/, 'latte'], [/滤杯/, 'filter'],
  [/跑步耳机|运动耳机/, 'sportbuds'], [/跳绳/, 'rope'], [/水壶/, 'bottle'],
  [/台灯|落地灯/, 'lamp'], [/四件套|床品/, 'linen'], [/T恤|短袖/i, 'tee'], [/冲锋衣/, 'shell'],
  [/头戴/, 'headphones'], [/耳机/, 'buds'], [/键盘/, 'keys'], [/洁面|洗面奶/, 'cleanser'],
  [/精华/, 'serum'], [/咖啡/, 'coffee'], [/水果茶/, 'tea'], [/跑鞋/, 'runner'],
  [/瑜伽垫/, 'mat'], [/保温杯/, 'flask'], [/音箱|音响/, 'speaker'], [/手环|手表/, 'watch'],
];
Comps.Thumb = {
  props: { p: Object, v: { type: Number, default: 0 } },
  data: () => ({ failed: false, artFailed: false }),
  watch: {
    'p.img'() { this.failed = false; },
    'p.n'() { this.artFailed = false; },
  },
  computed: {
    photo() { return !this.failed && this.p?.img; },
    art() {
      if (this.photo || this.artFailed || !this.p?.n) return '';
      const key = productArt.find(([re]) => re.test(this.p.n))?.[1];
      return key ? 'img/catalog/' + key + '.webp' : '';
    },
    icon() { return CATEGORY_ICONS.get(this.p?.c) || 'box'; },
  },
  template: `<div class="th">
    <img v-if="photo" class="loaded" :src="photo" :alt="p.n||'商品图片'" loading="lazy" @error="failed=true">
    <template v-else-if="art">
      <img class="illustrative loaded" :src="art" :alt="p.n+'示意图'" loading="lazy" @error="artFailed=true">
      <small class="art-note">示意图</small>
    </template>
    <span v-else class="th-mark" role="img" aria-label="暂无图片"><s-icon :name="icon" size="42"></s-icon></span>
  </div>`,
};
