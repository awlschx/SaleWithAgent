/* 管理员控制台：商城全部订单查询与发货。 */
(function () {
  const components = window.AdminComponents = window.AdminComponents || {};

  components.AdminOrders = {
    data: () => ({
      list: [], total: 0, page: 1, size: 10, orderNo: '', userId: '', status: '', orderType: '',
      loading: false, error: '',
      detailOpen: false, detailOrderNo: '', detail: null, detailLoading: false, detailError: '',
      shipDlg: null, shipping: false,
    }),
    computed: { totalPages() { return Math.max(1, Math.ceil(this.total / this.size)); } },
    mounted() { this.loadList(); },
    methods: {
      canManage() { return this.$root.can('orders.manage'); },
      typeText(v) { return v === 1 ? '秒杀订单' : '普通订单'; },
      async loadList() {
        if (this.loading) return;
        this.loading = true;
        this.error = '';
        try {
          const res = await AdminAPI.orders({
            page: this.page, size: this.size, orderNo: this.orderNo.trim(),
            userId: this.userId.trim(), status: this.status,
            orderType: this.orderType === '' ? '' : this.orderType,
          });
          const items = Array.isArray(res) ? res : ((res && res.items) || []);
          this.list = items;
          this.total = Array.isArray(res) ? items.length : Number((res && res.total) || items.length);
        } catch (e) { this.list = []; this.total = 0; this.error = e.message || '订单加载失败'; }
        finally { this.loading = false; }
      },
      search() { this.page = 1; this.loadList(); },
      resetFilter() { this.orderNo = ''; this.userId = ''; this.status = ''; this.orderType = ''; this.page = 1; this.loadList(); },
      changePage(delta) {
        const next = this.page + delta;
        if (next < 1 || next > this.totalPages) return;
        this.page = next;
        this.loadList();
      },
      openDetail(o) {
        this.detailOpen = true;
        this.detailOrderNo = o.orderNo;
        this.detail = null;
        this.detailError = '';
        this.loadDetail(o.orderNo);
      },
      async loadDetail(orderNo) {
        this.detailLoading = true;
        this.detailError = '';
        try {
          const detail = await AdminAPI.order(orderNo);
          if (this.detailOrderNo === orderNo) this.detail = detail;
        } catch (e) {
          if (this.detailOrderNo === orderNo) this.detailError = e.message || '订单详情加载失败';
        } finally {
          if (this.detailOrderNo === orderNo) this.detailLoading = false;
        }
      },
      closeDetail() { if (!this.shipping) this.detailOpen = false; },
      askShip() {
        if (!this.detail) return;
        this.shipDlg = {
          title: '确认发货',
          message: '确认将订单「' + this.detail.orderNo + '」标记为已发货？该操作会写入发货时间，不可回退。',
        };
      },
      async submitShip() {
        if (this.shipping || !this.detail) return;
        this.shipping = true;
        try {
          this.detail = await AdminAPI.shipOrder(this.detail.orderNo);
          this.shipDlg = null;
          this.$root.toast('订单已发货');
          await this.loadList();
        } catch (e) { this.$root.toast(e.message || '发货失败'); }
        finally { this.shipping = false; }
      },
    },
    template: `<div class="admin-page">
      <div class="admin-page-head"><div><h1>订单管理</h1><p>在详情中核对收货信息并发货。售后处理期间暂停发货。</p></div>
        <button class="admin-btn" :disabled="loading" @click="loadList"><admin-icon name="refresh"/>刷新</button></div>
      <div class="admin-filter">
        <input v-model.trim="orderNo" placeholder="订单号" aria-label="订单号" @keyup.enter="search">
        <input v-model.trim="userId" placeholder="用户 ID" aria-label="用户 ID" @keyup.enter="search">
        <select aria-label="状态" v-model="status" @change="search">
          <option value="">全部状态</option><option value="待支付">待支付</option><option value="待发货">待发货</option>
          <option value="待收货">待收货</option><option value="已完成">已完成</option><option value="已取消">已取消</option>
        </select>
        <select aria-label="订单类型" v-model="orderType" @change="search"><option value="">全部类型</option><option value="0">普通订单</option><option value="1">秒杀订单</option></select>
        <button class="admin-btn" :disabled="loading" @click="search"><admin-icon name="search"/>搜索</button><button class="admin-btn ghost" @click="resetFilter">重置</button>
      </div>
      <div v-if="error" class="admin-error" role="alert">{{ error }} <button class="admin-link" @click="loadList">重试</button></div>
      <div v-if="loading && !list.length" class="admin-empty">订单加载中…</div>
      <div v-else-if="!list.length" class="admin-empty">暂无订单</div>
      <div v-else class="table-scroll"><table v-columns class="admin-table">
        <thead><tr><th>订单号</th><th>用户</th><th>类型</th><th>状态</th><th>实付</th><th>支付流水</th><th>售后</th><th>下单时间</th><th>操作</th></tr></thead>
        <tbody><tr v-for="o in list" :key="o.id">
          <td>{{ o.orderNo }}</td><td>{{ o.userId }}</td><td>{{ typeText(o.orderType) }}</td>
          <td><span class="admin-badge" :class="o.status === '已取消' ? '' : (o.status === '待发货' ? 'as-PENDING_REVIEW' : (o.status === '待支付' ? 'st-0':'normal'))">{{ o.status }}</span></td>
          <td>¥{{ o.payAmount }}</td><td>{{ o.paymentNo || '-' }}</td>
          <td><span v-if="o.afterSaleActive" class="admin-badge as-PENDING_REVIEW">售后进行中</span><span v-else class="admin-muted">{{ o.afterSaleStatus || '-' }}</span></td>
          <td class="time-cell">{{ $fmtTime(o.createdAt) }}</td>
          <td><button class="admin-btn small" @click="openDetail(o)">{{ canManage() && o.status === '待发货' && !o.afterSaleActive ? '核对并发货' : '查看详情' }}</button></td>
        </tr></tbody>
      </table></div>
      <div class="admin-pager" v-if="total > 0"><span>共 {{ total }} 条 · 第 {{ page }} / {{ totalPages }} 页</span>
        <button class="admin-btn small" :disabled="page <= 1 || loading" @click="changePage(-1)">上一页</button>
        <button class="admin-btn small" :disabled="page >= totalPages || loading" @click="changePage(1)">下一页</button>
      </div>

      <div v-if="detailOpen" v-layer class="admin-mask" @click.self="closeDetail"><div class="admin-modal wide" role="dialog">
        <div class="admin-modal-head"><h2>订单详情</h2><button class="admin-x" :disabled="shipping" @click="closeDetail">×</button></div>
        <div v-if="detailLoading" class="admin-empty">订单详情加载中…</div>
        <div v-else-if="detailError" class="admin-error" role="alert">{{ detailError }} <button class="admin-link" @click="loadDetail(detailOrderNo)">重试</button></div>
        <template v-else-if="detail">
          <div class="admin-kv">
            <div><span>订单号</span><b>{{ detail.orderNo }}</b></div>
            <div><span>用户 ID</span><b>{{ detail.userId }}</b></div>
            <div><span>类型</span><b>{{ typeText(detail.orderType) }}</b></div>
            <div><span>状态</span><b>{{ detail.status }}</b></div>
            <div><span>支付截止</span><b>{{ $fmtTime(detail.payExpireAt) }}</b></div>
            <div><span>支付时间</span><b>{{ $fmtTime(detail.paidAt) }}</b></div>
            <div><span>支付流水</span><b>{{ detail.paymentNo || '-' }}</b></div>
            <div><span>商品金额</span><b>¥{{ detail.itemAmount }}</b></div>
            <div><span>运费</span><b>¥{{ detail.shipFee }}</b></div>
            <div><span>优惠</span><b>¥{{ detail.discount }}</b></div>
            <div><span>实付</span><b>¥{{ detail.payAmount }}</b></div>
            <div><span>下单时间</span><b>{{ $fmtTime(detail.createdAt) }}</b></div>
            <div><span>发货时间</span><b>{{ $fmtTime(detail.shipTime) }}</b></div>
            <div><span>收货时间</span><b>{{ $fmtTime(detail.receiveTime) }}</b></div>
            <div><span>售后</span><b>{{ detail.afterSaleActive ? '进行中' : (detail.afterSaleStatus || '无') }}</b></div>
          </div>
          <div v-if="detail.addressSnapshot" class="admin-panel" style="margin-top:10px">
            <div class="admin-panel-head"><h3>收货信息</h3></div>
            <div>{{ detail.addressSnapshot.name || '-' }} {{ detail.addressSnapshot.phone || '' }}</div>
            <div class="admin-muted">{{ detail.addressSnapshot.region || '' }} {{ detail.addressSnapshot.detail || '' }}</div>
          </div>
          <div class="admin-panel-head" style="margin-top:12px"><h3>商品明细</h3></div>
          <div class="table-scroll"><table class="admin-table compact"><thead><tr><th>商品</th><th>规格</th><th>单价</th><th>数量</th></tr></thead>
            <tbody><tr v-for="(i, idx) in (detail.items || [])" :key="i.orderItemId || idx">
              <td>{{ i.productName || ('商品 #' + i.productId) }}</td><td>{{ i.spec || '-' }}</td><td>¥{{ i.price }}</td><td>{{ i.quantity }}</td>
            </tr></tbody></table></div>
          <div class="admin-actions-row" style="margin-top:14px">
            <button v-if="canManage() && detail.status === '待发货' && !detail.afterSaleActive" class="admin-btn primary" :disabled="shipping" @click="askShip">发货</button>
            <span v-if="detail.afterSaleActive" class="admin-muted">订单存在进行中的售后，暂不能发货。</span>
          </div>
        </template>
      </div></div>

      <div v-if="shipDlg" v-layer class="admin-mask top" @click.self="!shipping && (shipDlg = null)"><div class="admin-modal" role="dialog">
        <div class="admin-modal-head"><h2>{{ shipDlg.title }}</h2><button class="admin-x" :disabled="shipping" @click="shipDlg = null">×</button></div>
        <p>{{ shipDlg.message }}</p>
        <div class="admin-modal-actions"><button class="admin-btn" :disabled="shipping" @click="shipDlg = null">取消</button><button class="admin-btn primary" :disabled="shipping" @click="submitShip">{{ shipping ? '处理中…' : '确认发货' }}</button></div>
      </div></div>
    </div>`,
  };
})();
