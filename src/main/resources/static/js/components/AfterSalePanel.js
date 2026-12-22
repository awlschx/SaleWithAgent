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
    <div class="chips"><a v-for="f in filters" :key="f[0]" :class="{on:f===f[0]}" @click="setFilter(f[0])">{{ f[1] }}</a></div>
    <div class="empty" v-if="loading">售后记录加载中…</div>
    <div class="empty" v-else-if="error">售后记录加载失败：{{ error }} <a @click="load">重试</a></div>
    <div class="empty" v-else-if="!list.length">暂无售后记录</div>
    <template v-else>
      <div class="as-card" :class="{focus: focusTicketNo===t.ticketNo}" :data-ticket-no="t.ticketNo" v-for="t in list" :key="t.ticketNo">
        <div class="as-hd"><span>售后单号 {{ t.ticketNo }} · 订单 {{ t.orderNo }}</span><b :class="'ast-'+t.status">{{ t.statusText }}</b></div>
        <div class="as-body">
          <div><span class="as-tag">{{ t.typeText }}</span><span class="sp"> 申请时间 {{ fmtTime(t.createdAt) }}</span></div>
          <div class="as-items">
            <span v-for="(i, idx) in t.items" :key="(i.orderItemId || idx) + '-' + idx">{{ i.name }}<template v-if="i.spec"> · {{ i.spec }}</template> × {{ i.qty }}</span>
          </div>
          <div>申请金额 <b>¥{{ t.applyAmount }}</b><template v-if="t.refundAmount != null"> · 退款金额 ¥{{ t.refundAmount }}</template></div>
          <div class="sp" v-if="t.reasonText">申请说明：{{ t.reasonText }}</div>
          <div class="sp" v-if="t.returnTrackingNo">退货物流：{{ t.returnCompany }} {{ t.returnTrackingNo }}</div>
          <div class="sp" v-if="t.reviewRemark">审核备注：{{ t.reviewRemark }}</div>
          <div class="sp" v-if="t.facts && (t.facts.itemOpened || t.facts.qualityIssue || t.facts.description)">
            自述事实（未核验）：<template v-if="t.facts.itemOpened">已拆封 </template><template v-if="t.facts.qualityIssue">存在质量问题 </template><template v-if="t.facts.description">{{ t.facts.description }}</template>
          </div>
        </div>
        <div class="as-actions">
          <button @click="go('#/me/orders/' + encodeURIComponent(t.orderNo))">查看订单</button>
          <button v-if="canCancel(t)" :disabled="busy===t.ticketNo" @click="cancel(t)">取消申请</button>
          <button v-if="canReturn(t)" class="pri" :disabled="busy===t.ticketNo" @click="openReturn(t)">填写退货物流</button>
        </div>
      </div>
    </template>
    <div class="mask" v-if="returnDlg" @click.self="closeReturn"><div class="dlg co as-dlg" role="dialog" aria-label="填写退货物流"><button class="x" :disabled="returnBusy" @click="closeReturn" aria-label="关闭">×</button>
      <h2 style="font-size:18px">填写退货物流</h2>
      <div class="sp" style="margin-top:6px">售后单 {{ returnDlg.ticketNo }}</div>
      <div class="fm">
        <div><div class="sp" style="margin-bottom:6px">物流公司</div><input type="text" v-model.trim="returnCompany" maxlength="64" :disabled="returnBusy" placeholder="例如 顺丰速运"></div>
        <div><div class="sp" style="margin-bottom:6px">物流单号</div><input type="text" v-model.trim="returnTrackingNo" maxlength="64" :disabled="returnBusy" placeholder="请输入退货物流单号"></div>
      </div>
      <button class="go" style="margin-top:14px;width:100%" :disabled="returnBusy" @click="submitReturn">{{ returnBusy ? '正在提交…' : '提交退货物流' }}</button>
    </div></div>
  </div>`,
};
