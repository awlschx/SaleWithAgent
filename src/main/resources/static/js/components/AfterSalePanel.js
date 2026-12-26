/* 我的售后：列表/筛选/取消/填写退货物流。资格与状态流转全部由服务端决定。 */
Comps.AfterSalePanel = {
  data: () => ({
    f: 'ALL', list: [], total: 0, loading: false, error: '', busy: '',
    returnDlg: null, returnCompany: '', returnTrackingNo: '', returnBusy: false,
    focusTicketNo: '',
  }),
  computed: {
    filters() {
      return [
        ['ALL', '全部'], ['PENDING_REVIEW', '待审核'], ['APPROVED', '已同意'],
        ['RETURNING', '退货中'], ['COMPLETED', '已完成'], ['REJECTED', '已拒绝'], ['CANCELLED', '已取消'],
      ];
    },
  },
  async mounted() {
    await this.load();
    this.$nextTick(() => this.consumeUiPreset());
  },
  methods: {
    consumeUiPreset() {
      const p = Store.uiPreset;
      if (!p || !['after_sale_cancel', 'after_sale_return'].includes(p.kind)) return;
      Store.uiPreset = null;
      this.focusTicketNo = p.ticketNo || '';
      const t = this.list.find(item => item.ticketNo === p.ticketNo);
      if (!t) { toast('未找到该售后单，请刷新后重试'); return; }
      this.$nextTick(() => {
        const el = Array.from(document.querySelectorAll('.as-card'))
          .find(node => node.dataset && node.dataset.ticketNo === t.ticketNo);
        if (el && el.scrollIntoView) el.scrollIntoView({ block: 'center', behavior: 'smooth' });
      });
      if (p.kind === 'after_sale_return') {
        if (!this.canReturn(t)) { toast('该售后单当前不能填写退货物流'); return; }
        this.openReturn(t);
      } else if (!this.canCancel(t)) {
        toast('该售后单当前不能取消');
      }
    },
    async load() {
      this.loading = true;
      this.error = '';
      try {
        const res = await API.getAfterSales({ status: this.f === 'ALL' ? '' : this.f, page: 1, size: 50 });
        this.list = res.items;
        this.total = res.total;
      } catch (e) {
        this.error = e.message || '售后记录加载失败';
        this.list = [];
        this.total = 0;
      } finally {
        this.loading = false;
      }
    },
    setFilter(v) {
      if (this.f === v) return;
      this.f = v;
      this.load();
    },
    canCancel(t) { return t.status === 'PENDING_REVIEW' || t.status === 'APPROVED'; },
    canReturn(t) { return t.type === 'RETURN_REFUND' && t.status === 'APPROVED'; },
    async cancel(t) {
      if (this.busy) return;
      this.busy = t.ticketNo;
      try {
        await API.cancelAfterSale(t.ticketNo);
        toast('售后申请已取消');
        await this.load();
      } catch (e) {
        toast(e.message || '取消失败，请稍后重试');
      } finally {
        this.busy = '';
      }
    },
    openReturn(t) {
      this.returnDlg = t;
      this.returnCompany = '';
      this.returnTrackingNo = '';
    },
    closeReturn() { if (!this.returnBusy) this.returnDlg = null; },
    async submitReturn() {
      if (this.returnBusy || !this.returnDlg) return;
      const company = this.returnCompany.trim();
      const no = this.returnTrackingNo.trim();
      if (!company) return toast('请填写退货物流公司');
      if (!no) return toast('请填写退货物流单号');
      if (company.length > 64 || no.length > 64) return toast('物流信息最多 64 字');
      this.returnBusy = true;
      try {
        await API.submitAfterSaleReturn(this.returnDlg.ticketNo, { returnCompany: company, returnTrackingNo: no });
        toast('退货物流已提交');
        this.returnDlg = null;
        await this.load();
      } catch (e) {
        toast(e.message || '提交失败，请稍后重试');
      } finally {
        this.returnBusy = false;
      }
    },
  },
  template: `<div class="as-panel">
    <div class="chips">
      <a v-for="it in filters" :key="it[0]" :class="{on:f===it[0]}" @click="setFilter(it[0])">{{ it[1] }}</a>
      <button type="button" class="od-refresh" style="margin-left:auto" :disabled="loading" @click="load">{{ loading ? '刷新中…' : '刷新记录' }}</button>
    </div>

    <div v-if="loading && !list.length" aria-label="售后记录加载中">
      <div class="skel-row" v-for="n in 2" :key="'ass-'+n"><span class="skel" style="width:56px;height:56px;border-radius:12px"></span><div style="display:grid;gap:8px"><span class="skel skel-line" style="width:45%"></span><span class="skel skel-line sm" style="width:72%"></span></div><span class="skel skel-line" style="width:65%"></span></div>
    </div>
    <div class="state-box" v-else-if="error">
      <span class="state-ico err"><svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><circle cx="12" cy="12" r="9"/><path d="M12 8v5M12 16h.01" stroke-linecap="round"/></svg></span>
      <div class="state-title">售后记录加载失败</div>
      <div class="state-sub">{{ error }}</div>
      <button class="state-btn" type="button" @click="load">重试</button>
    </div>
    <div class="state-box" v-else-if="!list.length">
      <span class="state-ico"><svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7"><path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"/></svg></span>
      <div class="state-title">暂无售后申请记录</div>
      <div class="state-sub">如需退换货或咨询售后规则，可在订单详情页发起申请或咨询官方智能客服</div>
      <button class="state-btn" type="button" @click="go('#/support')">咨询售后客服</button>
    </div>
    <template v-else>
      <div class="as-card" :class="{focus: focusTicketNo===t.ticketNo}" :data-ticket-no="t.ticketNo" v-for="t in list" :key="t.ticketNo">
        <div class="as-hd"><span>售后单号 <b>{{ t.ticketNo }}</b> · 关联订单 {{ t.orderNo }}</span><b :class="'ast-'+t.status">{{ t.statusText }}</b></div>
        <div class="as-body">
          <div><span class="as-tag">{{ t.typeText }}</span><span class="sp"> · 申请于 {{ fmtTime(t.createdAt) }}</span></div>
          <div class="as-items">
            <span class="as-item-pill" v-for="(i, idx) in t.items" :key="(i.orderItemId || idx) + '-' + idx">{{ i.name }}<template v-if="i.spec"> · {{ i.spec }}</template> × {{ i.qty }}</span>
          </div>
          <div>申请金额 <b>¥{{ t.applyAmount }}</b><template v-if="t.refundAmount != null"> · 核定退款 <b>¥{{ t.refundAmount }}</b></template></div>
          <div class="sp" v-if="t.reasonText">申请说明：{{ t.reasonText }}</div>
          <div class="sp" v-if="t.returnTrackingNo">退货物流：{{ t.returnCompany }} · {{ t.returnTrackingNo }}</div>
          <div class="sp" v-if="t.reviewRemark">审核备注：{{ t.reviewRemark }}</div>
          <div class="sp" v-if="t.facts && (t.facts.itemOpened || t.facts.qualityIssue || t.facts.description)">
            自述事实（待核验）：<template v-if="t.facts.itemOpened">已拆封 </template><template v-if="t.facts.qualityIssue">存在质量问题 </template><template v-if="t.facts.description">{{ t.facts.description }}</template>
          </div>
        </div>
        <div class="as-actions">
          <button type="button" @click="go('#/me/orders/' + encodeURIComponent(t.orderNo))">查看原订单</button>
          <button type="button" v-if="canCancel(t)" :disabled="busy===t.ticketNo" @click="cancel(t)">取消申请</button>
          <button type="button" v-if="canReturn(t)" class="pri" :disabled="busy===t.ticketNo" @click="openReturn(t)">填写退货物流</button>
        </div>
      </div>
    </template>
    <div class="mask" v-if="returnDlg" @click.self="closeReturn"><div class="dlg co as-dlg" role="dialog" aria-label="填写退货物流"><button class="x" type="button" :disabled="returnBusy" @click="closeReturn" aria-label="关闭">×</button>
      <h2>填写退货物流</h2>
      <div class="sp" style="margin-top:6px">售后单号 {{ returnDlg.ticketNo }}</div>
      <div class="fm">
        <div><div class="sp" style="margin-bottom:6px">物流承运公司</div><input type="text" v-model.trim="returnCompany" maxlength="64" :disabled="returnBusy" placeholder="例如 顺丰速运 / 京东物流"></div>
        <div><div class="sp" style="margin-bottom:6px">退货物流单号</div><input type="text" v-model.trim="returnTrackingNo" maxlength="64" :disabled="returnBusy" placeholder="请输入真实退货运单号"></div>
      </div>
      <button class="go" type="button" style="margin-top:16px;width:100%" :disabled="returnBusy" @click="submitReturn">{{ returnBusy ? '正在提交…' : '提交退货物流' }}</button>
    </div></div>
  </div>`,
};
