/* 商品图片；未提供图片或加载失败时使用不含业务含义的占位图，深浅色主题自适应表面明度。 */
Comps.Thumb = {
  props: { p: Object, v: { type: Number, default: 0 } },
  data: () => ({ failed: false, loaded: false }),
  watch: {
    'p.img'() { this.failed = false; this.loaded = false; },
  },
  computed: {
    hue() { return (Number(this.p?.h) || 0) + this.v * 16; },
    label() { return this.p?.c?.[0] || '星'; },
    shape() { return ['24%', '50%', '14%', '38% 14%'][this.v % 4]; },
  },
  template: `<div class="th" :style="{'--th-h': hue, '--th-v': v}">
    <img v-if="p&&p.img&&!failed" :class="{loaded}" :src="p.img" :alt="p.n||'商品图片'" loading="lazy" @load="loaded=true" @error="failed=true">
    <span v-else class="th-mark" :style="{borderRadius: shape}">{{ v ? '正侧细景'[v-1] : label }}</span>
  </div>`,
};
