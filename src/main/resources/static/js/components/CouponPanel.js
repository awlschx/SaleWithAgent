Comps.CouponPanel = {
  data: () => ({ f: 'ok', focusCouponId: '' }),
  computed: {
    pool() { return Store.couponPool; },
    ok() { return Store.coupons.filter(c => !c.used && c.exp > Date.now()); },
    dead() { return Store.coupons.filter(c => c.used || c.exp <= Date.now()); },
  },
  async mounted() { await this.consumeUiPreset(); },
  methods: {
    async consumeUiPreset() {
      const p = Store.uiPreset;
      if (!p || p.kind !== 'coupon_claim') return;
      Store.uiPreset = null;
      this.f = 'pool';
      if (!this.pool.length) {
        try { await Coupons.loadAvailable(); } catch (e) {}
      }
      let target = null;
      if (p.couponTemplateId != null) {
        target = this.pool.find(c => String(c.id) === String(p.couponTemplateId));
      }
      if (!target && p.couponTitle) {
        target = this.pool.find(c => String(c.t || '').includes(p.couponTitle)
          || p.couponTitle.includes(String(c.t || '')));
      }
      if (target) this.focusCouponId = String(target.id);
      this.$nextTick(() => {
        const el = document.querySelector('.cpl .cp.focus');
        if (el && el.scrollIntoView) el.scrollIntoView({ behavior: 'smooth', block: 'center' });
      });
    },
  },
  template: `<div>
    <div class="chips">
      <button class="filter-option" v-for="t in [['ok','可使用 ('+ok.length+')'],['dead','已使用 / 已过期 ('+dead.length+')'],['pool','领券中心 ('+pool.length+')']]" :key="t[0]" :class="{on:f===t[0]}" @click="f=t[0]">{{ t[1] }}</button>
    </div>

    <div class="cpl two" v-if="f==='ok' && ok.length"><coupon-card v-for="c in ok" :key="c.uid" :c="c"><button type="button" @click="go('#/')">去使用</button></coupon-card></div>
    <div class="state-box" v-if="f==='ok'&&!ok.length">
      <span class="state-ico"><svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7"><path d="M4 7a2 2 0 0 1 2-2h12a2 2 0 0 1 2 2v3a2 2 0 0 0 0 4v3a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2v-3a2 2 0 0 0 0-4V7Z"/><path d="M9 9h.01M15 15h.01M9.5 14.5l5-5" stroke-linecap="round"/></svg></span>
      <div class="state-title">暂无可使用优惠券</div>
      <div class="state-sub">前往领券中心看看是否有最新满减优惠</div>
      <button class="state-btn" type="button" @click="f='pool'">前往领券中心</button>
    </div>

    <div class="cpl two" v-if="f==='dead' && dead.length"><coupon-card v-for="c in dead" :key="c.uid" :c="c" dead></coupon-card></div>
    <div class="state-box" v-if="f==='dead'&&!dead.length">
      <span class="state-ico"><svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7"><circle cx="12" cy="12" r="9"/><path d="m9 12 2 2 4-4" stroke-linecap="round" stroke-linejoin="round"/></svg></span>
      <div class="state-title">没有已使用或过期的优惠券</div>
      <div class="state-sub">用过和过期的优惠券会显示在这里</div>
    </div>

    <div class="cpl two" v-if="f==='pool' && pool.length"><coupon-card :class="{focus: focusCouponId && String(c.id)===focusCouponId}" v-for="c in pool" :key="c.id" :c="c"><button type="button" :disabled="S.pending.coupon||Coupons.owned(c)" @click="Coupons.claim(c)">{{ Coupons.owned(c) ? '已领取' : '立即领取' }}</button></coupon-card></div>
    <div class="state-box" v-if="f==='pool'&&!pool.length">
      <span class="state-ico"><svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7"><path d="M4 7a2 2 0 0 1 2-2h12a2 2 0 0 1 2 2v3a2 2 0 0 0 0 4v3a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2v-3a2 2 0 0 0 0-4V7Z"/></svg></span>
      <div class="state-title">当前暂无可领取的优惠券</div>
      <div class="state-sub">敬请留意首页与活动专场的新券发放</div>
    </div>
  </div>`,
};
