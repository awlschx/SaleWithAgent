/* 管理员控制台：售后审核（含秒杀仅退款审核通过后进入秒杀退款领域逻辑）。 */
(function () {
  const components = window.AdminComponents = window.AdminComponents || {};

  components.AdminAfterSales = {
    data: () => ({
      list: [], total: 0, page: 1, size: 10, status: 'all', orderNo: '',
      loading: false, error: '',
      detailOpen: false, detailTicketNo: '', detail: null, detailLoading: false, detailError: '',
      reviewDlg: null, remark: '', submitting: false,
    }),
    computed: {
      totalPages() { return Math.max(1, Math.ceil(this.total / this.size)); },
    },
    mounted() { this.loadList(); },
    methods: {
      fmtTime(v) { return AdminUtil.fmtTime(v); },
      typeText(v) { return { REFUND_ONLY: '仅退款', RETURN_REFUND: '退货退款' }[v] || v; },
      statusText(v) {
        return { PENDING_REVIEW: '待审核', APPROVED: '已同意', RETURNING: '退货中', COMPLETED: '已完成', REJECTED: '已拒绝', CANCELLED: '已取消' }[v] || v;
      },
      async loadList() {
        if (this.loading) return;
        this.loading = true;
        this.error = '';
        try {
          const res = await AdminAPI.afterSales({
            status: this.status, orderNo: this.orderNo.trim(), page: this.page, size: this.size,
          });
          const items = Array.isArray(res) ? res : ((res && res.items) || []);
          this.list = items;
          this.total = Array.isArray(res) ? items.length : Number((res && res.total) || items.length);
        } catch (e) {
          this.list = [];
          this.total = 0;
          this.error = e.message || '售后列表加载失败';
        } finally {
          this.loading = false;
        }
      },
      search() { this.page = 1; this.loadList(); },
      resetFilter() { this.status = 'all'; this.orderNo = ''; this.page = 1; this.loadList(); },
      changePage(delta) {
        const next = this.page + delta;
        if (next < 1 || next > this.totalPages) return;
        this.page = next;
        this.loadList();
      },
      openDetail(t) {
        this.detailOpen = true;
        this.detailTicketNo = t.ticketNo;
        this.detail = null;
        this.detailError = '';
        this.loadDetail(t.ticketNo);
      },
      async loadDetail(ticketNo) {
        this.detailLoading = true;
        this.detailError = '';
        try {
          this.detail = await AdminAPI.afterSale(ticketNo);
        } catch (e) {
          this.detailError = e.message || '售后详情加载失败';
        } finally {
          this.detailLoading = false;
        }
      },
      closeDetail() { if (!this.submitting) this.detailOpen = false; },
      canReview() { return this.$root.can('aftersales.review'); },
      canApprove() { return this.canReview() && this.detail && this.detail.status === 'PENDING_REVIEW'; },
      canReject() { return this.canReview() && this.detail && this.detail.status === 'PENDING_REVIEW'; },
      canConfirmReturn() { return this.canReview() && this.detail && this.detail.status === 'RETURNING'; },
      askAction(mode) {
        if (!this.detail) return;
        let title; let message;
        if (mode === 'approve') {
          title = '同意售后申请';
          message = this.detail.afterSaleType === 'REFUND_ONLY'
            ? '同意后将完成仅退款。普通订单按原售后规则处理；秒杀订单会回补商品库存、回退销量并置资格为已退款（status=4），用户不可再次购买。'
            : '同意退货退款后进入退货流程，用户填写退货物流后还需要管理员确认收货才完成退款。';
        } else if (mode === 'reject') {
          title = '拒绝售后申请';
          message = '拒绝后本次售后单关闭；请填写拒绝原因，用户可据此与客服沟通。';
        } else {
          title = '确认收到退货';
          message = '确认已收到退货后将完成退款、回补库存/销量并关闭售后单。';
        }
        this.reviewDlg = { mode, ticketNo: this.detail.ticketNo, title, message };
        this.remark = '';
      },
      closeReview() { if (!this.submitting) this.reviewDlg = null; },
      async submitReview() {
        if (this.submitting || !this.reviewDlg) return;
        const payload = { remark: this.remark.trim() };
        this.submitting = true;
        try {
          let updated;
          if (this.reviewDlg.mode === 'approve') updated = await AdminAPI.approveAfterSale(this.reviewDlg.ticketNo, payload);
          else if (this.reviewDlg.mode === 'reject') updated = await AdminAPI.rejectAfterSale(this.reviewDlg.ticketNo, payload);
          else updated = await AdminAPI.confirmAfterSaleReturn(this.reviewDlg.ticketNo, payload);
          this.detail = updated;
          this.reviewDlg = null;
          this.$root.toast('操作成功');
          await this.loadList();
        } catch (e) {
          this.$root.toast(e.message || '操作失败');
        } finally {
          this.submitting = false;
        }
      },
    },
    template: `<div class="admin-page">
      <div class="admin-page-head">
        <div><h1>售后审核</h1><p>秒杀订单仅支持整单退款。当前退款为系统模拟，不会产生实际资金划转。</p></div>
        <button class="admin-btn" :disabled="loading" @click="loadList"><admin-icon name="refresh"/>刷新</button>
      </div>
      <div class="admin-filter">
        <select aria-label="状态" v-model="status" @change="search">
          <option value="all">全部状态</option>
          <option value="PENDING_REVIEW">待审核</option><option value="APPROVED">已同意</option>
          <option value="RETURNING">退货中</option><option value="COMPLETED">已完成</option>
          <option value="REJECTED">已拒绝</option><option value="CANCELLED">已取消</option>
        </select>
        <input v-model.trim="orderNo" placeholder="按订单号筛选" aria-label="按订单号筛选" @keyup.enter="search">
        <button class="admin-btn" :disabled="loading" @click="search"><admin-icon name="search"/>搜索</button>
        <button class="admin-btn ghost" @click="resetFilter">重置</button>
      </div>
      <div v-if="error" class="admin-error" role="alert">{{ error }} <button class="admin-link" @click="loadList">重试</button></div>
      <div v-if="loading && !list.length" class="admin-empty">售后列表加载中…</div>
      <div v-else-if="!list.length" class="admin-empty">暂无售后单</div>
      <div v-else class="table-scroll"><table v-columns class="admin-table">
        <thead><tr><th>售后单号</th><th>订单号</th><th>类型</th><th>状态</th><th>申请金额</th><th>退款金额</th><th>申请时间</th><th>操作</th></tr></thead>
        <tbody>
          <tr v-for="t in list" :key="t.ticketNo">
            <td>{{ t.ticketNo }}</td>
            <td>{{ t.orderNo }}</td>
            <td>{{ typeText(t.afterSaleType) }}</td>
            <td><span class="admin-badge" :class="'as-' + t.status">{{ statusText(t.status) }}</span></td>
            <td>¥{{ t.applyAmount }}</td>
            <td>{{ t.refundAmount == null ? '-' : '¥' + t.refundAmount }}</td>
            <td>{{ fmtTime(t.createdAt) }}</td>
            <td><button class="admin-btn small" @click="openDetail(t)">详情 / 处理</button></td>
          </tr>
        </tbody>
      </table></div>
      <div class="admin-pager" v-if="total > 0">
        <span>共 {{ total }} 条 · 第 {{ page }} / {{ totalPages }} 页</span>
        <button class="admin-btn small" :disabled="page <= 1 || loading" @click="changePage(-1)">上一页</button>
        <button class="admin-btn small" :disabled="page >= totalPages || loading" @click="changePage(1)">下一页</button>
      </div>

      <div v-if="detailOpen" v-layer class="admin-mask" @click.self="closeDetail">
        <div class="admin-modal wide" role="dialog" aria-label="售后详情">
          <div class="admin-modal-head"><h2>售后详情</h2><button class="admin-x" :disabled="submitting" @click="closeDetail">×</button></div>
          <div v-if="detailLoading" class="admin-empty">售后详情加载中…</div>
          <div v-else-if="detailError" class="admin-error" role="alert">{{ detailError }} <button class="admin-link" @click="loadDetail(detailTicketNo)">重试</button></div>
          <template v-else-if="detail">
            <div class="admin-kv">
              <div><span>售后单号</span><b>{{ detail.ticketNo }}</b></div>
              <div><span>订单号</span><b>{{ detail.orderNo }}</b></div>
              <div><span>类型</span><b>{{ typeText(detail.afterSaleType) }}</b></div>
              <div><span>状态</span><b>{{ statusText(detail.status) }}</b></div>
              <div><span>申请金额</span><b>¥{{ detail.applyAmount }}</b></div>
              <div><span>退款金额</span><b>{{ detail.refundAmount == null ? '-' : '¥' + detail.refundAmount }}</b></div>
              <div><span>原因</span><b>{{ detail.reasonText || detail.reasonCode || '-' }}</b></div>
              <div><span>创建时间</span><b>{{ fmtTime(detail.createdAt) }}</b></div>
              <div v-if="detail.reviewedAt"><span>审核时间</span><b>{{ fmtTime(detail.reviewedAt) }}</b></div>
              <div v-if="detail.refundedAt"><span>退款完成</span><b>{{ fmtTime(detail.refundedAt) }}</b></div>
              <div v-if="detail.returnCompany || detail.returnTrackingNo"><span>退货物流</span><b>{{ detail.returnCompany || '-' }} {{ detail.returnTrackingNo || '' }}</b></div>
              <div v-if="detail.reviewRemark"><span>审核备注</span><b>{{ detail.reviewRemark }}</b></div>
            </div>
            <div class="admin-panel-head" style="margin-top:12px"><h3>售后商品</h3></div>
            <div class="table-scroll"><table class="admin-table compact">
              <thead><tr><th>商品</th><th>规格</th><th>单价</th><th>数量</th><th>行退款</th></tr></thead>
              <tbody><tr v-for="(i, idx) in (detail.items || [])" :key="i.orderItemId || idx">
                <td>{{ i.productName || ('商品 #' + i.productId) }}</td><td>{{ i.spec || '-' }}</td><td>¥{{ i.price }}</td><td>{{ i.quantity }}</td><td>{{ i.refundAmount == null ? '-' : '¥' + i.refundAmount }}</td>
              </tr></tbody>
            </table></div>
            <div v-if="detail.selfReportedFacts && Object.keys(detail.selfReportedFacts).length" class="admin-panel" style="margin-top:12px">
              <div class="admin-panel-head"><h3>用户自述事实（未核验）</h3></div>
              <pre class="admin-pre">{{ $jsonPretty(detail.selfReportedFacts) }}</pre>
            </div>
            <div class="admin-actions-row" style="margin-top:14px">
              <button class="admin-btn danger" v-if="canReject()" :disabled="submitting" @click="askAction('reject')">拒绝</button>
              <button class="admin-btn primary" v-if="canApprove()" :disabled="submitting" @click="askAction('approve')">同意</button>
              <button class="admin-btn primary" v-if="canConfirmReturn()" :disabled="submitting" @click="askAction('confirmReturn')">确认收货并完成退款</button>
            </div>
            <div v-if="!$root.can('aftersales.review')" class="admin-muted">当前角色仅可查看售后，无审核权限。</div>
            <div v-else-if="!canApprove() && !canReject() && !canConfirmReturn()" class="admin-muted">当前状态无可执行的审核操作。</div>
          </template>
        </div>
      </div>

      <div v-if="reviewDlg" v-layer class="admin-mask top" @click.self="closeReview">
        <div class="admin-modal" role="dialog">
          <div class="admin-modal-head"><h2>{{ reviewDlg.title }}</h2><button class="admin-x" :disabled="submitting" @click="closeReview">×</button></div>
          <p>{{ reviewDlg.message }}</p>
          <label class="admin-field wide"><span>审核备注</span><input v-model.trim="remark" maxlength="500" placeholder="选填，最多 500 字" :disabled="submitting"></label>
          <div class="admin-modal-actions">
            <button class="admin-btn" :disabled="submitting" @click="closeReview">取消</button>
            <button class="admin-btn primary" :disabled="submitting" @click="submitReview">{{ submitting ? '提交中…' : '确认' }}</button>
          </div>
        </div>
      </div>
    </div>`,
  };
})();
