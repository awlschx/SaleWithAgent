/* 秒杀抢购页：展示活动/商品、提交资格、提交后轮询结果（1s×3 次），之后由用户手动复查。 */
const SECKILL_ATTEMPT_KEY = 'sg_seckill_attempt';

Comps.SeckillView = {
  data: () => ({
    activities: [], loading: false, error: '', now: Date.now(),
    aid: '', busy: '', polling: false, pollSeq: 0, pollError: '',
    attempt: null, focusKey: '',
  }),
  computed: {
    addrs() { return Store.addrs; },
    addressReady() { return !!this.aid; },
  },
  mounted() {
    this.timer = setInterval(() => { this.now = Date.now(); }, 1000);
    this.restoreAttempt();
    this.init();
  },
  beforeUnmount() {
    clearInterval(this.timer);
    this.pollSeq++;
  },
  methods: {
    async init() {
      if (Store.user && !Store.addrs.length) {
        try { await Addr.load(); } catch (e) {}
      }
      this.pickDefaultAddress();
      await this.loadActivities();
      this.applyFocus();
    },
    /* 首页「立即抢购」定位：只高亮并滚动到对应活动商品，不自动提交（仍需用户确认地址和抢购） */
    applyFocus() {
      const focus = Store.seckillFocus;
      Store.seckillFocus = null;
      if (!focus) return;
      const hit = this.activities.some(a => String(a.id) === String(focus.activityId)
        && (a.products || []).some(p => String(p.productId) === String(focus.productId)));
      if (!hit) return;
      this.focusKey = focus.activityId + ':' + focus.productId;
      this.$nextTick(() => {
        const el = document.querySelector('.sk-focus');
        if (el && el.scrollIntoView) el.scrollIntoView({ behavior: 'smooth', block: 'center' });
      });
    },
    pickDefaultAddress() {
      if (this.aid && Store.addrs.some(a => String(a.id) === String(this.aid))) return;
      const a = Store.addrs.find(x => x.def) || Store.addrs[0];
      this.aid = a ? a.id : '';
    },
    async loadActivities() {
      if (this.loading) return;
      this.loading = true;
      this.error = '';
      try { this.activities = await API.getSeckillActivities(); }
      catch (e) { this.error = e.message || '秒杀活动加载失败'; this.activities = []; }
      finally { this.loading = false; }
    },
    activityState(a) {
      if (a.status === 2) return 'ENDED';
      if (a.admissionEnabled === false) return 'UNAVAILABLE';
      if (a.frozen === 1) return 'FROZEN';
      if (this.now < a.startAt) return 'NOT_STARTED';
      if (this.now >= a.endAt) return 'ENDED';
      return 'ACTIVE';
    },
    activityStateText(a) {
      return { UNAVAILABLE: '暂未开放', ENDED: '已结束', FROZEN: '活动已停止', NOT_STARTED: '即将开始', ACTIVE: '进行中' }[this.activityState(a)];
    },
    activityTimeText(a) {
      const st = this.activityState(a);
      if (st === 'NOT_STARTED') return '距开始 ' + fmtCountdown(a.startAt - this.now);
      if (st === 'ACTIVE') return '距结束 ' + fmtCountdown(a.endAt - this.now);
      if (st === 'ENDED') return '活动已结束';
      return '活动已暂停';
    },
    reasonText(res) {
      return res.reason || '';
    },
    sleep(ms) { return new Promise(resolve => setTimeout(resolve, ms)); },
    newAttempt(res, ctx) {
      return {
        activityId: ctx.activityId,
        productId: ctx.productId,
        activityName: ctx.activityName || '',
        productName: ctx.productName || '',
        spec: ctx.spec || '',
        qualificationId: res.qualificationId || '',
        orderNo: res.state === 'SUCCESS' ? (res.orderNo || '') : '',
        state: res.state,
        message: res.message || '',
        reason: res.reason || '',
        exp: res.payExpireAt || 0,
        existingOrder: !!res.existingOrder,
        orderStatus: res.orderStatus || '',
        manualRequired: false,
        userId: Store.user ? Store.user.id : null,
        updatedAt: Date.now(),
      };
    },
    updateAttempt(res) {
      const prev = this.attempt || {};
      this.attempt = {
        ...prev,
        qualificationId: res.qualificationId || prev.qualificationId || '',
        orderNo: res.state === 'SUCCESS' ? (res.orderNo || prev.orderNo || '') : '',
        state: res.state,
        message: res.message || '',
        reason: res.reason || '',
        exp: res.state === 'SUCCESS' ? (res.payExpireAt || prev.exp || 0) : 0,
        existingOrder: !!res.existingOrder,
        orderStatus: res.orderStatus || '',
        manualRequired: false,
        updatedAt: Date.now(),
      };
      this.persistAttempt();
    },
    persistAttempt() {
      try {
        if (this.attempt) sessionStorage.setItem(SECKILL_ATTEMPT_KEY, JSON.stringify(this.attempt));
        else sessionStorage.removeItem(SECKILL_ATTEMPT_KEY);
      } catch (e) {}
    },
    restoreAttempt() {
      try {
        const raw = sessionStorage.getItem(SECKILL_ATTEMPT_KEY);
        if (!raw) return;
        const saved = JSON.parse(raw);
        if (!saved || !saved.qualificationId) return;
        if (saved.userId != null && Store.user && saved.userId !== Store.user.id) return;
        this.attempt = saved;
      } catch (e) {}
    },
    clearAttempt() {
      this.pollSeq++;
      this.polling = false;
      this.pollError = '';
      this.attempt = null;
      this.persistAttempt();
    },
    attemptPayText() {
      const exp = this.attempt && this.attempt.exp;
      if (!exp) return '';
      return exp > this.now
        ? '剩余 ' + fmtCountdown(exp - this.now)
        : '支付时间已过，请查看订单状态';
    },
    async submit(a, p) {
      if (this.busy || this.polling) return;
      if (!Auth.require()) return;
      this.pickDefaultAddress();
      if (!this.aid) { toast('请先选择收货地址'); return; }
      if (this.activityState(a) !== 'ACTIVE') { toast(this.activityStateText(a)); return; }
      this.busy = a.id + ':' + p.productId;
      this.pollError = '';
      try {
        const res = await API.submitSeckill(a.id, p.productId, this.aid);
        if (res.state === 'DUPLICATE_CLICK') { toast(res.message || '请勿重复点击'); return; }
        if (res.state === 'FAILED' && !res.qualificationId) { toast(res.message || '抢购失败'); return; }
        this.attempt = this.newAttempt(res, {
          activityId: a.id, productId: p.productId, activityName: a.name,
          productName: p.name, spec: p.spec,
        });
        this.persistAttempt();
        if (res.state === 'PROCESSING') {
          await this.pollResult(3);
        } else if (res.state === 'SUCCESS') {
          if (res.existingOrder) {
            toast('您已抢购过该商品，已展示原订单，不能重复抢购');
          } else {
            toast('抢购成功，请尽快确认支付');
          }
        } else {
          toast(res.message || '抢购失败');
        }
        await this.loadActivities();
      } catch (e) {
        toast(e.message || '抢购失败，请稍后重试');
      } finally {
        this.busy = '';
      }
    },
    async pollResult(maxTimes = 3) {
      const current = this.attempt;
      if (!current || !current.qualificationId || this.polling) return;
      const seq = ++this.pollSeq;
      this.polling = true;
      this.pollError = '';
      try {
        for (let i = 0; i < maxTimes; i++) {
          await this.sleep(1000);
          if (seq !== this.pollSeq) return;
          const res = await API.getSeckillResult(current.activityId, current.productId, current.qualificationId);
          if (seq !== this.pollSeq) return;
          this.updateAttempt(res);
          if (res.state !== 'PROCESSING') {
            if (res.state === 'SUCCESS') toast('抢购成功，请尽快确认支付');
            else toast(res.message || '抢购失败');
            return;
          }
        }
        if (seq === this.pollSeq && this.attempt && this.attempt.state === 'PROCESSING') {
          this.attempt = { ...this.attempt, manualRequired: true };
          this.persistAttempt();
        }
      } catch (e) {
        if (seq === this.pollSeq) this.pollError = e.message || '结果查询失败，请稍后重试';
      } finally {
        if (seq === this.pollSeq) this.polling = false;
      }
    },
    async refreshResult() {
      const current = this.attempt;
      if (!current || !current.qualificationId || this.polling) return;
      const seq = ++this.pollSeq;
      this.polling = true;
      this.pollError = '';
      try {
        const res = await API.getSeckillResult(current.activityId, current.productId, current.qualificationId);
        if (seq !== this.pollSeq) return;
        this.updateAttempt(res);
        if (res.state === 'SUCCESS') toast('抢购成功，请尽快确认支付');
        else if (res.state === 'FAILED') toast(res.message || '抢购失败');
        else {
          this.attempt = { ...this.attempt, manualRequired: true };
          this.persistAttempt();
          toast('仍在处理中，请稍后查看');
        }
      } catch (e) {
        if (seq === this.pollSeq) {
          this.pollError = e.message || '结果查询失败，请稍后重试';
          toast(this.pollError);
        }
      } finally {
        if (seq === this.pollSeq) this.polling = false;
      }
    },
    goOrder() {
      if (this.attempt && this.attempt.orderNo) go('#/me/orders/' + encodeURIComponent(this.attempt.orderNo));
    },
    productStockText(p) {
      if (p.stock == null) return '库存以提交结果为准';
      if (p.stock <= 0) return '已抢光';
      return '可抢 ' + p.stock + ' 件';
    },
    productBtnText(a, p) {
      if (this.busy === a.id + ':' + p.productId) return '抢购中…';
      if (this.activityState(a) === 'NOT_STARTED') return '未开始';
      if (this.activityState(a) !== 'ACTIVE') return this.activityStateText(a);
      if (p.stock != null && p.stock <= 0) return '已抢光';
      return '立即抢购';
    },
    canSubmit(a, p) {
      return this.activityState(a) === 'ACTIVE' && !this.busy && !this.polling
        && (p.stock == null || p.stock > 0);
    },
  },
  template: `<div class="w pg sk-page">
    <div class="sk-head"><div><h2>限时秒杀</h2><div class="sp">资格由服务端 Redis 原子预扣，订单提交后请在 15 分钟内确认支付</div></div><button class="od-refresh" :disabled="loading" @click="loadActivities">{{ loading ? '刷新中…' : '刷新活动' }}</button></div>

    <div class="sk-address">
      <span class="sp">收货地址</span>
      <select v-model="aid" aria-label="选择收货地址">
        <option v-if="!addrs.length" value="">暂无收货地址</option>
        <option v-for="a in addrs" :key="a.id" :value="a.id">{{ a.name }} {{ a.phone }} · {{ a.region }}{{ a.detail }}</option>
      </select>
      <a class="rvlink" @click="go('#/me/address')">{{ addrs.length ? '管理地址' : '去添加地址' }}</a>
    </div>

    <div class="sk-attempt" v-if="attempt" :class="'sk-attempt-' + attempt.state">
      <div class="sk-attempt-hd">
        <b v-if="attempt.state === 'SUCCESS' && attempt.existingOrder">已抢购过</b>
        <b v-else-if="attempt.state === 'SUCCESS'">抢购成功</b>
        <b v-else-if="attempt.state === 'PROCESSING'">处理中</b>
        <b v-else>抢购失败</b>
        <button class="sk-x" @click="clearAttempt" aria-label="清除本次结果">×</button>
      </div>
      <div class="sp" v-if="attempt.productName">{{ attempt.productName }}<template v-if="attempt.spec"> · {{ attempt.spec }}</template></div>
      <template v-if="attempt.state === 'SUCCESS'">
        <div class="sp" v-if="attempt.existingOrder">{{ attempt.message || '您已抢购过该商品，已有成功订单，请勿重复抢购' }}</div>
        <div>订单号 {{ attempt.orderNo }}</div>
        <div class="sp" v-if="attempt.orderStatus">订单状态：{{ attempt.orderStatus }}</div>
        <div class="sp" v-if="!attempt.existingOrder && attempt.exp">请在 {{ fmtTime(attempt.exp) }} 前完成支付（{{ attemptPayText() }}）</div>
        <div class="sp" v-else-if="attempt.existingOrder && attempt.orderStatus === '待支付' && attempt.exp">请在 {{ fmtTime(attempt.exp) }} 前完成支付（{{ attemptPayText() }}）</div>
        <div class="sp" v-else-if="attempt.existingOrder && attempt.orderStatus && attempt.orderStatus !== '待支付'">该订单已支付或已进入后续流程，请直接查看订单。</div>
        <div class="sk-attempt-actions"><button class="go" @click="goOrder">{{ attempt.existingOrder ? '查看已有订单' : '查看订单 / 去支付' }}</button></div>
      </template>
      <template v-else-if="attempt.state === 'PROCESSING'">
        <div class="sp">{{ attempt.manualRequired ? '处理中，请稍后查看（可手动查询结果）' : (attempt.message || '已受理，处理中') }}</div>
        <div class="sk-attempt-actions"><button class="go" :disabled="polling" @click="refreshResult">{{ polling ? '查询中…' : '查询结果' }}</button></div>
      </template>
      <template v-else>
        <div>{{ attempt.message || '系统繁忙' }}</div>
        <div class="sp" v-if="attempt.reason">原因码：{{ attempt.reason }}</div>
      </template>
      <div class="sp sk-err" v-if="pollError">{{ pollError }}</div>
    </div>

    <div class="empty" v-if="loading && !activities.length">秒杀活动加载中…</div>
    <div class="empty" v-else-if="error">秒杀活动加载失败：{{ error }} <a @click="loadActivities">重试</a></div>
    <div class="empty" v-else-if="!activities.length">当前没有进行中或即将开始的秒杀活动</div>

    <div class="sk-act" v-for="a in activities" :key="a.id">
      <div class="sk-act-hd">
        <div><h3>{{ a.name }}</h3><div class="sp">{{ fmtTime(a.startAt) }} - {{ fmtTime(a.endAt) }}</div></div>
        <div class="sk-act-state"><b :class="'sk-' + activityState(a)">{{ activityStateText(a) }}</b><span class="sp">{{ activityTimeText(a) }}</span></div>
      </div>
      <div class="sk-product" v-for="p in a.products" :key="p.productId" :class="{ 'sk-focus': focusKey === (a.id + ':' + p.productId) }">
        <thumb :p="{ h: p.hue, c: p.category, img: p.img }"></thumb>
        <div class="sk-pinfo">
          <a class="sk-pname" @click="go('#/item/' + p.productId)">{{ p.name }}</a>
          <div class="sp">{{ p.spec }}<template v-if="p.limit"> · 每人限购 {{ p.limit }} 件</template></div>
          <div class="sk-pprice"><b>¥{{ p.price }}</b><s v-if="p.originalPrice != null && p.originalPrice > p.price">¥{{ p.originalPrice }}</s><span class="sp">{{ productStockText(p) }}</span></div>
        </div>
        <button class="go sk-buy" :disabled="!canSubmit(a, p)" @click="submit(a, p)">{{ productBtnText(a, p) }}</button>
      </div>
    </div>
  </div>`,
};
