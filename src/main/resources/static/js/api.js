/* API 边界：只负责传输、错误规范化和 DTO → 视图模型映射，不实现业务规则。 */
const idempotencyKey = () => globalThis.crypto?.randomUUID?.()
  || 'k' + Date.now().toString(36) + Math.random().toString(36).slice(2, 10);

const API = (() => {
  const BASE = '/api';
  const TIMEOUT = 10000;
  const num = (v, fallback = 0) => {
    const n = Number(v);
    return Number.isFinite(n) ? n : fallback;
  };
  const optionalNum = v => v == null || v === '' ? null : num(v, null);
  const toMs = v => {
    if (v == null || v === '') return 0;
    if (typeof v === 'number') return v < 1e12 ? v * 1000 : v;
    const t = Date.parse(v);
    return Number.isNaN(t) ? 0 : t;
  };
  const qs = params => {
    const usp = new URLSearchParams();
    Object.entries(params || {}).forEach(([k, v]) => {
      if (v !== undefined && v !== null && v !== '') usp.append(k, v);
    });
    const s = usp.toString();
    return s ? '?' + s : '';
  };

  async function request(path, { method = 'GET', body, headers = {}, timeout = TIMEOUT } = {}) {
    const ctrl = new AbortController();
    const timer = setTimeout(() => ctrl.abort(), timeout);
    try {
      let token = '';
      try { token = sessionStorage.getItem('sg_token') || ''; } catch (e) {}
      const res = await fetch(BASE + path, {
        method,
        credentials: 'same-origin',
        headers: {
          Accept: 'application/json',
          ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}),
          ...(token ? { Authorization: 'Bearer ' + token } : {}),
          ...headers,
        },
        body: body !== undefined ? JSON.stringify(body) : undefined,
        signal: ctrl.signal,
      });
      const text = await res.text();
      let json = null;
      if (text) {
        try { json = JSON.parse(text); } catch (e) { json = text; }
      }
      if (!res.ok) {
        const err = new Error((json && typeof json === 'object' && (json.message || json.error)) || ('HTTP ' + res.status));
        err.status = res.status;
        err.code = json && typeof json === 'object' ? json.code : undefined;
        if (res.status === 401 && !/^\/auth\/(login|register|admin\/login)$/.test(path) && typeof Auth !== 'undefined') {
          Auth.onUnauthorized();
        }
        throw err;
      }
      let result;
      if (json && typeof json === 'object' && 'code' in json) {
        if (json.code !== 0 && json.code !== 200) {
          const err = new Error(json.message || ('业务错误 ' + json.code));
          err.code = json.code;
          err.status = res.status;
          throw err;
        }
        result = json.data;
      } else {
        result = json;
      }
      /* 业务写接口成功后广播事件：store.js 据此把对应聊天操作卡片收尾移除（GET 不广播）。 */
      if (String(method || 'GET').toUpperCase() !== 'GET') {
        try {
          window.dispatchEvent(new CustomEvent('sg:api-write-success', {
            detail: { method: String(method).toUpperCase(), path },
          }));
        } catch (e) { /* 事件监听失败不影响业务响应 */ }
      }
      return result;
    } catch (e) {
      if (e.name === 'AbortError') throw new Error('请求超时，请稍后重试');
      throw e;
    } finally {
      clearTimeout(timer);
    }
  }

  const mapProduct = p => ({
    id: p.id,
    n: p.name ?? '',
    c: p.category ?? '',
    desc: p.description ?? '',
    detail: p.detail ?? '',
    p: num(p.price),
    o: optionalNum(p.originalPrice),
    s: num(p.sales),
    h: optionalNum(p.hue),
    stock: optionalNum(p.stock),
    status: p.status ?? '',
    img: p.imageUrl ?? p.image ?? p.avatar ?? '',
    freeShipping: !!p.freeShipping,
    nextDay: !!p.nextDay,
    f: optionalNum(p.flashPrice),
    pct: optionalNum(p.flashPercent),
    /* 秒杀场次：0 表示后端没返回，前端据此退回旧的百分比展示 */
    fStart: toMs(p.flashStartAt),
    fEnd: toMs(p.flashEndAt),
    fStock: optionalNum(p.flashStock),
    specs: Array.isArray(p.specs) ? p.specs.map(s => typeof s === 'string' ? s : (s.spec ?? s.name)).filter(Boolean) : [],
  });
  /* 轮播配置：后端已过滤档期并按 sort 排好，这里只做字段改名，不再排序 */
  const mapBanner = b => ({
    id: b.id,
    t: b.title ?? '',
    d: b.description ?? '',
    b: b.buttonText ?? '',
    bg: b.bgColor ?? '#ff5000',
    img: b.image ?? b.imageUrl ?? b.avatar ?? '',
    lt: b.linkType ?? 'CATEGORY',
    lv: b.linkTarget ?? '',
  });
  const mapAddress = a => ({
    id: a.id,
    name: a.name ?? '',
    phone: a.phone ?? '',
    region: a.region ?? '',
    detail: a.detail ?? '',
    def: !!(a.isDefault ?? a.def),
  });
  const mapAddressSnapshot = snap => {
    if (!snap) return {};
    if (typeof snap === 'object') return mapAddress(snap);
    try { return mapAddress(JSON.parse(snap)); } catch (e) { return { region: String(snap) }; }
  };
  const mapTemplate = c => ({
    id: c.id,
    t: c.title ?? c.t ?? c.name ?? '',
    min: num(c.minAmount ?? c.min),
    off: num(c.offAmount ?? c.off),
    cat: c.category ?? c.cat ?? '',
  });
  const mapUserCoupon = c => {
    const tpl = c.template || {};
    return {
      cid: c.templateId ?? c.cid ?? tpl.id,
      uid: c.id ?? c.uid,
      t: c.title ?? c.t ?? tpl.title ?? '',
      min: num(c.minAmount ?? c.min ?? tpl.minAmount),
      off: num(c.offAmount ?? c.off ?? tpl.offAmount),
      cat: c.category ?? c.cat ?? tpl.category ?? '',
      used: !!(c.used ?? c.isUsed),
      exp: toMs(c.expireAt ?? c.exp),
    };
  };
  const mapCart = c => ({
    items: (c?.items || []).map(i => ({
      k: (i.productId ?? i.id) + '|' + i.spec,
      id: i.productId ?? i.id,
      rid: i.id,
      n: i.name ?? i.productName ?? '',
      spec: i.spec ?? '',
      qty: num(i.quantity ?? i.qty),
      on: !!(i.selected ?? i.on),
      price: optionalNum(i.price),
      subtotal: optionalNum(i.subtotal),
      stock: optionalNum(i.stock),
    })),
    totalQuantity: num(c?.totalQuantity),
    selectedAmount: num(c?.selectedAmount),
  });
  const mapOrder = o => ({
    no: o.orderNo ?? o.no,
    t: toMs(o.createdAt ?? o.t),
    st: (o.status ?? o.st ?? '').trim(),
    /* 0=普通订单，1=秒杀订单；待支付单才带 payExpireAt */
    ot: num(o.orderType ?? o.ot),
    exp: toMs(o.payExpireAt ?? o.exp),
    paidAt: toMs(o.paidAt ?? o.paidAt),
    shipT: toMs(o.shipTime ?? o.shipT),
    receiveT: toMs(o.receiveTime ?? o.receiveT),
    /* 订单履约状态 st 保持不变；售后状态单独映射，供列表/详情展示与冲突操作禁用 */
    afterSaleStatus: o.afterSaleStatus ?? '',
    afterSaleStatusText: o.afterSaleStatusText ?? '',
    afterSaleType: o.afterSaleType ?? '',
    afterSaleTicketNo: o.afterSaleTicketNo ?? '',
    afterSaleActive: !!o.afterSaleActive,
    addr: mapAddressSnapshot(o.addressSnapshot ?? o.addr),
    sub: num(o.itemAmount ?? o.sub),
    ship: num(o.shipFee ?? o.ship),
    off: num(o.discount ?? o.off),
    pay: num(o.payAmount ?? o.pay),
    cu: o.userCouponId ?? o.cu ?? null,
    couponMessage: o.couponMessage ?? '',
    items: (o.items || []).map(i => ({
      orderItemId: i.orderItemId ?? i.order_item_id ?? null,
      id: i.productId ?? i.id,
      n: i.productName ?? i.name ?? '',
      spec: i.spec ?? '',
      qty: num(i.quantity ?? i.qty),
      price: num(i.price),
      reviewed: !!i.reviewed,
    })),
  });
  /* 售后：状态/类型标签只做展示映射，资格与金额全部由服务端判定 */
  const AFTER_SALE_TYPE_TEXT = { REFUND_ONLY: '仅退款', RETURN_REFUND: '退货退款' };
  const AFTER_SALE_STATUS_TEXT = {
    PENDING_REVIEW: '待审核', APPROVED: '已同意', RETURNING: '退货中',
    COMPLETED: '已完成', REJECTED: '已拒绝', CANCELLED: '已取消',
  };
  const mapAfterSaleItem = i => ({
    orderItemId: i.orderItemId ?? i.order_item_id ?? null,
    productId: i.productId ?? null,
    name: i.productName ?? i.name ?? '',
    spec: i.spec ?? '',
    price: num(i.price),
    qty: num(i.quantity ?? i.qty),
    refund: num(i.refundAmount),
  });
  const mapAfterSale = t => ({
    ticketNo: t.ticketNo ?? '',
    orderNo: t.orderNo ?? '',
    type: t.afterSaleType ?? '',
    typeText: AFTER_SALE_TYPE_TEXT[t.afterSaleType] || t.afterSaleType || '',
    status: t.status ?? '',
    statusText: AFTER_SALE_STATUS_TEXT[t.status] || t.status || '',
    reasonCode: t.reasonCode ?? '',
    reasonText: t.reasonText ?? '',
    facts: t.selfReportedFacts && typeof t.selfReportedFacts === 'object' ? t.selfReportedFacts : {},
    applyAmount: num(t.applyAmount),
    refundAmount: t.refundAmount == null ? null : num(t.refundAmount),
    policyVersion: t.policyVersion ?? '',
    returnCompany: t.returnCompany ?? '',
    returnTrackingNo: t.returnTrackingNo ?? '',
    returnedAt: toMs(t.returnedAt),
    reviewRemark: t.reviewRemark ?? '',
    createdAt: toMs(t.createdAt),
    updatedAt: toMs(t.updatedAt),
    reviewedAt: toMs(t.reviewedAt),
    refundedAt: toMs(t.refundedAt),
    closedAt: toMs(t.closedAt),
    items: (t.items || []).map(mapAfterSaleItem),
  });
  /* 秒杀活动/资格结果映射：金额/状态仍以服务端为准，前端只做展示字段改名 */
  const mapSeckillActivity = a => ({
    id: a.id,
    name: a.name ?? '',
    startAt: toMs(a.startAt),
    endAt: toMs(a.endAt),
    status: num(a.status),
    frozen: num(a.frozen),
    admissionEnabled: a.admissionEnabled !== false,
    products: (a.products || []).map(p => ({
      productId: p.productId,
      name: p.productName ?? p.name ?? ('商品 ' + p.productId),
      spec: p.spec ?? '',
      category: p.category ?? '',
      hue: p.hue == null ? null : num(p.hue),
      img: p.avatar ?? '',
      price: num(p.seckillPrice),
      originalPrice: p.originalPrice == null ? null : num(p.originalPrice),
      stock: p.poolStock == null ? null : num(p.poolStock),
      limit: num(p.perUserLimit, 1),
    })),
  });
  const mapSeckillResult = r => ({
    state: r.state ?? '',
    message: r.message ?? '',
    qualificationId: r.qualificationId ?? '',
    orderNo: r.orderNo ?? '',
    payExpireAt: toMs(r.payExpireAt),
    reason: r.reason ?? '',
    /* submit 命中用户已有成功订单时为 true；结果轮询返回的是当前资格订单结果 */
    existingOrder: !!r.existingOrder,
    orderStatus: r.orderStatus ?? '',
    activityId: r.activityId ?? null,
    productId: r.productId ?? null,
  });
  /* 列表响应统一成 { items, total, page, size, hasMore, serverPaged }
     数组 = 后端还没实现分页参数、返回的是完整集合；对象 = 服务端已分页，前端直接信任 */
  const toPage = (data, params, mapper) => {
    const plain = Array.isArray(data);
    const rows = plain ? data : (data?.items || data?.records || data?.list || []);
    const total = plain ? rows.length : num(data?.total, rows.length);
    const page = plain ? 1 : num(data?.page, params?.page || 1);
    const size = plain ? rows.length : num(data?.size, params?.size || rows.length);
    /* 后端给了 hasMore 就以它为准，没给才用 page*size 和 total 推算 */
    const hasMore = plain ? false
      : (typeof data?.hasMore === 'boolean' ? data.hasMore : page * size < total);
    return { items: rows.map(mapper), total, page, size, hasMore, serverPaged: !plain };
  };
  const productPage = (data, params) => toPage(data, params, mapProduct);

  /* 评价：星级、有用数、平均分都来自服务端，前端只做展示，不参与计算 */
  const mapReview = v => ({
    id: v.id,
    u: v.userName ?? v.username ?? v.nickname ?? '匿名用户',
    av: v.avatar ?? '',
    star: num(v.rating),
    c: v.content ?? '',
    spec: v.spec ?? '',
    t: toMs(v.createdAt),
    up: num(v.usefulCount),
    upped: !!v.useful,
    imgs: Array.isArray(v.images) ? v.images.filter(Boolean) : [],
  });
  const mapReviewSummary = s => ({
    avg: num(s?.average),
    total: num(s?.total),
    dist: s?.distribution || {},
  });
  /* 店铺：收藏夹里展示用 */
  const mapShop = s => ({
    id: s.id,
    n: s.name ?? '',
    logo: s.logo ?? s.avatar ?? '',
    desc: s.description ?? '',
    goods: num(s.goodsCount),
  });
  /* 消息中心：发消息人（左侧列表） */
  const mapMessageThread = t => ({
    id: String(t.id ?? t.conversationId ?? ''),
    name: t.name ?? t.senderName ?? '系统消息',
    type: String(t.type ?? 'SYSTEM').toUpperCase(),
    avatar: t.avatar ?? '',
    unread: num(t.unreadCount ?? t.unread),
    updatedAt: toMs(t.updatedAt ?? t.lastMessageAt),
    lastMessage: typeof t.lastMessage === 'string' ? t.lastMessage : (t.lastMessage?.content ?? ''),
  });
  /* 消息中心：发消息人发来的具体消息（右侧列表） */
  const mapMessage = m => ({
    id: String(m.id ?? m.messageId ?? ''),
    title: m.title ?? '',
    content: m.content ?? '',
    read: !!m.read,
    at: toMs(m.createdAt ?? m.createAt ?? m.created_at ?? m.at),
    linkType: m.linkType ?? '',
    linkTarget: m.linkTarget ?? '',
  });
  /* 官方客服：组件只消费统一的视图模型，接口字段与传输细节集中在这里。 */
  const mapSupportConversation = c => ({
    id: String(c.id ?? c.conversationId ?? ''),
    name: c.title || c.agentName || c.agent?.name || '官方客服',
    role: c.agentRole ?? c.agent?.role ?? '综合咨询',
    status: String(c.agentStatus ?? c.agent?.status ?? 'OFFLINE').toUpperCase(),
    avatar: c.agentAvatar ?? c.agent?.avatar ?? '',
    unread: num(c.unreadCount),
    updatedAt: toMs(c.updatedAt ?? c.lastAt ?? c.last_at ?? c.lastMessage?.createdAt ?? c.lastMessage?.createAt),
    lastMessage: typeof c.lastMessage === 'string' ? c.lastMessage : (c.lastMessage?.content ?? ''),
  });
  const mapSupportMessage = m => ({
    id: String(m.id ?? m.messageId ?? m.clientMessageId ?? ''),
    clientMessageId: m.clientMessageId ?? m.extra?.clientMessageId ?? '',
    senderType: String(m.senderType ?? m.sender ?? m.role ?? 'AGENT').toUpperCase(),
    contentType: m.contentType ?? 'TEXT',
    content: m.content ?? '',
    /* extra 为后端消息扩展 JSON；当前仅使用 extra.ui_action 作为“打开业务界面”的操作卡片 */
    extra: m.extra ?? null,
    uiAction: m.extra && m.extra.ui_action ? m.extra.ui_action : null,
    /* Tier B 聊天内二次确认卡片：extra.approval = {id,kind,status,action,title,summary,...} */
    approval: m.extra && m.extra.approval ? m.extra.approval : null,
    createdAt: toMs(m.createdAt ?? m.createAt ?? m.created_at ?? m.sentAt),
    status: String(m.status ?? (m.extra?.clientMessageId && !m.extra.replyId ? 'AWAITING_REPLY' : 'SENT')).toUpperCase(),
  });

  return {
    async getCategories() {
      const rows = await request('/categories');
      if (!Array.isArray(rows)) throw new Error('商品分类响应格式错误');
      return rows.filter(row => typeof row?.name === 'string' && row.name.trim());
    },
    async getProducts(params = {}) { return productPage(await request('/products' + qs(params)), params); },
    async getProduct(id) { return mapProduct(await request('/products/' + encodeURIComponent(id))); },
    async getFlashProducts(params = {}) { return productPage(await request('/products/flash' + qs(params)), params); },
    /* 轮播数量有限，正常应是裸数组；同时兼容被包成 {items|records|list} 的情况 */
    async getBanners() {
      const data = await request('/banners');
      const rows = Array.isArray(data) ? data : (data?.items || data?.records || data?.list || []);
      return rows.map(mapBanner);
    },

    /* 评价列表：rating 为空表示不筛选，其余按页取 */
    async getReviews(productId, params = {}) {
      return toPage(await request('/products/' + encodeURIComponent(productId) + '/reviews' + qs(params)), params, mapReview);
    },
    /* 评价统计：平均分、总数、各星级条数，只取一次 */
    async getReviewSummary(productId) {
      return mapReviewSummary(await request('/products/' + encodeURIComponent(productId) + '/reviews/summary'));
    },
    /* 标记评价有用：服务端返回最新的 {usefulCount, useful} */
    async markReviewUseful(reviewId) {
      return request('/reviews/' + encodeURIComponent(reviewId) + '/useful', { method: 'POST' });
    },
    /* 提交评价：评价的对象是「订单项」，所以挂在订单下面 */
    async createReview(orderNo, payload) {
      return request('/orders/' + encodeURIComponent(orderNo) + '/reviews', { method: 'POST', body: payload });
    },

    /* 帮助中心：客服联系方式（旧弹窗保留）；官方客服聊天使用独立会话接口。 */
    async getSupportContact() { return request('/support/contact'); },
    async createSupportConversation() {
      return String(await request('/support/conversations', { method: 'POST' }));
    },
    async getSupportConversations(params = {}) {
      const data = await request('/support/conversations' + qs(params));
      const rows = Array.isArray(data) ? data : (data?.items || data?.records || []);
      return {
        items: rows.map(mapSupportConversation).filter(item => item.id),
        hasMore: !!data?.hasMore,
        total: num(data?.total),
      };
    },
    async getSupportMessages(conversationId, params = {}) {
      const data = await request('/support/conversations/' + encodeURIComponent(conversationId) + '/messages' + qs(params));
      const rows = Array.isArray(data) ? data : (data?.items || data?.records || []);
      /* 兼容历史数据：已完成/已取消的审批提示只移除卡片，保留 Agent 回复消息正文。 */
      const items = rows.map(mapSupportMessage).map(item => {
        if (item.approval && item.approval.status && item.approval.status !== 'pending') {
          return { ...item, approval: null };
        }
        return item;
      });
      return {
        items,
        hasMore: !!data?.hasMore,
        nextCursor: data?.nextCursor ?? null,
      };
    },
    /* 发送消息：后端同时返回落库后的用户消息与助手回复 */
    async sendSupportMessage(conversationId, payload, key) {
      const data = await request('/support/conversations/' + encodeURIComponent(conversationId) + '/messages', {
        method: 'POST', body: payload, headers: { 'Idempotency-Key': key || payload.clientMessageId || idempotencyKey()},timeout:1000000
      });
      /* 兼容两种结构：{userMessage, reply} 或直接返回单条消息 */
      if (data && (data.userMessage || data.reply)) {
        return {
          userMessage: data.userMessage ? mapSupportMessage({ ...data.userMessage, status: data.status || data.userMessage.status }) : null,
          reply: data.reply ? mapSupportMessage(data.reply) : null,
        };
      }
      return { userMessage: mapSupportMessage(data), reply: null };
    },
    /* 发送消息（SSE 流式）：Python 事件 start/tool/token/reset/done/error 原样透传，
       Java 额外补 meta（用户消息已落库）与 persisted（助手回复已落库）。
       事件回调 onEvent(name, data) 拿到的是映射后的视图模型；流读到 EOF 时 resolve。
       注意：EventSource 只支持 GET 且不能带 Authorization 头，所以这里用 fetch + ReadableStream。 */
    async streamSupportMessage(conversationId, payload, { onEvent, signal } = {}) {
      let token = '';
      try { token = sessionStorage.getItem('sg_token') || ''; } catch (e) {}
      const res = await fetch(BASE + '/support/conversations/' + encodeURIComponent(conversationId) + '/messages/stream', {
        method: 'POST',
        credentials: 'same-origin',
        headers: {
          Accept: 'text/event-stream',
          'Content-Type': 'application/json',
          ...(token ? { Authorization: 'Bearer ' + token } : {}),
        },
        body: JSON.stringify(payload),
        signal,
      });
      if (!res.ok) {
        const text = await res.text();
        let json = null;
        if (text) { try { json = JSON.parse(text); } catch (e) { json = text; } }
        const err = new Error((json && typeof json === 'object' && (json.message || json.error)) || ('HTTP ' + res.status));
        err.status = res.status;
        err.code = json && typeof json === 'object' ? json.code : undefined;
        if (res.status === 401 && typeof Auth !== 'undefined') Auth.onUnauthorized();
        throw err;
      }
      if (!res.body || !res.body.getReader) throw new Error('当前浏览器不支持流式响应');

      const emit = (event, data) => {
        if (typeof onEvent !== 'function') return;
        if (event === 'meta' && data && data.userMessage) {
          data = { ...data, userMessage: mapSupportMessage(data.userMessage) };
        } else if (event === 'persisted' && data && data.reply) {
          data = { ...data, reply: mapSupportMessage(data.reply) };
        }
        try { onEvent(event, data); } catch (e) { console.error('SSE handler error', e); }
      };

      /* 一帧 = 若干 field: value 行 + 空行；注释行（: ping 心跳）直接忽略 */
      const handleFrame = rawFrame => {
        let event = 'message';
        const dataLines = [];
        for (const line of rawFrame.split(/\r?\n/)) {
          if (!line || line.startsWith(':')) continue;
          const idx = line.indexOf(':');
          const field = idx >= 0 ? line.slice(0, idx) : line;
          let value = idx >= 0 ? line.slice(idx + 1) : '';
          if (value.startsWith(' ')) value = value.slice(1);
          if (field === 'event') event = value;
          else if (field === 'data') dataLines.push(value);
        }
        if (!dataLines.length) return;
        const raw = dataLines.join('\n');
        let data = raw;
        try { data = raw ? JSON.parse(raw) : {}; } catch (e) { /* 非 JSON：保留原文 */ }
        emit(event, data);
      };

      const reader = res.body.getReader();
      const decoder = new TextDecoder('utf-8');
      let buffer = '';
      try {
        while (true) {
          const { value, done } = await reader.read();
          if (done) break;
          buffer += decoder.decode(value, { stream: true });
          const parts = buffer.split(/\r?\n\r?\n/);
          buffer = parts.pop() || '';
          for (const frame of parts) {
            if (frame.trim()) handleFrame(frame);
          }
        }
        buffer += decoder.decode();
        if (buffer.trim()) handleFrame(buffer);
      } finally {
        try { reader.releaseLock(); } catch (e) {}
      }
    },
    async markSupportConversationRead(conversationId, payload) {
      return request('/support/conversations/' + encodeURIComponent(conversationId) + '/read', { method: 'POST', body: payload });
    },

    /* 消息中心：左侧发消息人列表 */
    async getMessageThreads(params = {}) {
      const data = await request('/messages/conversations' + qs(params));
      const rows = Array.isArray(data) ? data : (data?.items || data?.records || []);
      return {
        items: rows.map(mapMessageThread).filter(item => item.id),
        hasMore: !!data?.hasMore,
      };
    },
    /* 消息中心：右侧该发消息人的消息 */
    async getThreadMessages(threadId, params = {}) {
      const data = await request('/messages/conversations/' + encodeURIComponent(threadId) + '/messages' + qs(params));
      const rows = Array.isArray(data) ? data : (data?.items || data?.records || []);
      return {
        items: rows.map(mapMessage),
        hasMore: !!data?.hasMore,
      };
    },
    async markMessageRead(id) { return request('/messages/' + encodeURIComponent(id) + '/read', { method: 'POST' }); },
    async markThreadRead(threadId) { return request('/messages/conversations/' + encodeURIComponent(threadId) + '/read', { method: 'POST' }); },
    /* 操作卡片完成收尾：用户已在业务界面完成操作后，移除该卡片所在的助手消息（服务端校验归属） */
    async retireSupportCard(conversationId, messageId) {
      return request('/support/conversations/' + encodeURIComponent(conversationId)
        + '/messages/' + encodeURIComponent(messageId) + '/card', { method: 'DELETE' });
    },
    async getUnreadCount() { return request('/messages/unread-count'); },
    /* 举报与意见反馈 */
    async submitReport(payload) { return request('/reports', { method: 'POST', body: payload }); },
    async submitFeedback(payload) { return request('/feedback', { method: 'POST', body: payload }); },

    async getCart() { return mapCart(await request('/cart')); },
    async addCartItem(item) { return mapCart(await request('/cart/items', { method: 'POST', body: item })); },
    async updateCartItem(itemId, patch) {
      return mapCart(await request('/cart/items/' + itemId, {
        method: 'PUT', body: { quantity: patch.quantity, selected: patch.selected },
      }));
    },
    async selectAllCart(selected) { return mapCart(await request('/cart/selected', { method: 'PUT', body: { selected } })); },
    async removeCartItem(itemId) { return mapCart(await request('/cart/items/' + itemId, { method: 'DELETE' })); },
    async removeSelectedCart() { return mapCart(await request('/cart/selected', { method: 'DELETE' })); },
    async reorder(orderNo) { return mapCart(await request('/cart/reorder/' + encodeURIComponent(orderNo), { method: 'POST' })); },

    async getAddresses() { return ((await request('/addresses')) || []).map(mapAddress); },
    async createAddress(a) {
      return mapAddress(await request('/addresses', { method: 'POST', body: {
        name: a.name, phone: a.phone, region: a.region, detail: a.detail, isDefault: !!a.def,
      } }));
    },
    async updateAddress(id, a) {
      return mapAddress(await request('/addresses/' + id, { method: 'PUT', body: {
        name: a.name, phone: a.phone, region: a.region, detail: a.detail, isDefault: !!a.def,
      } }));
    },
    async deleteAddress(id) { return request('/addresses/' + id, { method: 'DELETE' }); },
    async setDefaultAddress(id) { return ((await request('/addresses/' + id + '/default', { method: 'PUT' })) || []).map(mapAddress); },

    async getAvailableCoupons() { return ((await request('/coupons/available')) || []).map(mapTemplate); },
    async getMyCoupons(status = 'all') { return ((await request('/coupons/mine' + qs({ status }))) || []).map(mapUserCoupon); },
    async claimCoupon(templateId) { return mapUserCoupon(await request('/coupons/' + templateId + '/claim', { method: 'POST' })); },

    async getOrders(status) { return ((await request('/orders' + qs(status && status !== '全部' ? { status } : {}))) || []).map(mapOrder); },
    async getOrderDetail(orderNo) { return mapOrder(await request('/orders/' + encodeURIComponent(orderNo))); },
    async previewOrder(payload) { return mapOrder(await request('/orders/preview', { method: 'POST', body: payload })); },
    async createOrder(payload, key) {
      return mapOrder(await request('/orders', {
        method: 'POST', body: payload, headers: { 'Idempotency-Key': key || idempotencyKey() },
      }));
    },
    async cancelOrder(orderNo) { return mapOrder(await request('/orders/' + encodeURIComponent(orderNo) + '/cancel', { method: 'POST' })); },
    async receiveOrder(orderNo) { return mapOrder(await request('/orders/' + encodeURIComponent(orderNo) + '/receive', { method: 'POST' })); },
    /* 秒杀模拟支付：点击确认支付即按支付成功入账（不接真实支付渠道） */
    async payOrder(orderNo) {
      return request('/orders/' + encodeURIComponent(orderNo) + '/pay', { method: 'POST' });
    },

    /* 秒杀活动列表、提交受理、资格结果查询（轮询/手动复查） */
    async getSeckillActivities() {
      return ((await request('/seckill/activities')) || []).map(mapSeckillActivity);
    },
    async submitSeckill(activityId, productId, addressId) {
      return mapSeckillResult(await request(
        '/seckill/activities/' + encodeURIComponent(activityId)
        + '/products/' + encodeURIComponent(productId) + '/orders', {
          method: 'POST', body: { addressId },
        }));
    },
    async getSeckillResult(activityId, productId, qualificationId) {
      return mapSeckillResult(await request(
        '/seckill/activities/' + encodeURIComponent(activityId)
        + '/products/' + encodeURIComponent(productId)
        + '/qualifications/' + encodeURIComponent(qualificationId)));
    },

    /* 售后：申请/列表/详情/取消/填写退货物流。资格、金额、状态迁移全部由服务端判定 */
    async applyAfterSale(payload, key) {
      return mapAfterSale(await request('/aftersales', {
        method: 'POST', body: payload, headers: { 'Idempotency-Key': key || idempotencyKey() },
      }));
    },
    async getAfterSales(params = {}) {
      return toPage(await request('/aftersales' + qs(params)), params, mapAfterSale);
    },
    async getAfterSale(ticketNo) {
      return mapAfterSale(await request('/aftersales/' + encodeURIComponent(ticketNo)));
    },
    async cancelAfterSale(ticketNo) {
      return mapAfterSale(await request('/aftersales/' + encodeURIComponent(ticketNo) + '/cancel', { method: 'POST' }));
    },
    async submitAfterSaleReturn(ticketNo, payload) {
      return mapAfterSale(await request('/aftersales/' + encodeURIComponent(ticketNo) + '/return-shipment', {
        method: 'POST', body: payload,
      }));
    },

    async getFavorites() { return ((await request('/favorites')) || []).map(p => p.id ?? p.productId); },
    /* 收藏夹：商品返回完整对象，不用再按 id 逐个查 */
    async getFavoriteProducts() { return ((await request('/favorites/products')) || []).map(mapProduct); },
    async getFavoriteShops() { return ((await request('/favorites/shops')) || []).map(mapShop); },
    async toggleFavoriteShop(shopId) {
      const r = await request('/favorites/shops/' + encodeURIComponent(shopId) + '/toggle', { method: 'POST' });
      return !!(r && (r.favorited ?? r.favorite));
    },
    async toggleFavorite(productId) {
      const r = await request('/favorites/' + productId + '/toggle', { method: 'POST' });
      return !!(r && (r.favorited ?? r.favorite));
    },

    async login(phone, password) { return request('/auth/login', { method: 'POST', body: { phone, password } }); },
    async adminLogin(username, password) { return request('/auth/admin/login', { method: 'POST', body: { username, password } }); },
    async register(phone, password, nickname) { return request('/auth/register', { method: 'POST', body: { phone, password, nickname } }); },
    async getMe() { return request('/auth/me'); },
    async logout() { return request('/auth/logout', { method: 'POST' }); },
  };
})();
