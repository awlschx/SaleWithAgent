/* 官方客服：独立会话页。真实接口不可用时，仅以明确标注的本地演示数据预览交互。 */
const SUPPORT_AGENT_AVATAR = 'img/support-avatar.png';

const SUPPORT_QUICK_PROMPTS = [
  { tag: '智能导购', label: '推荐 300 元内耳机', text: '推荐一款 300 元以内的蓝牙耳机' },
  { tag: '订单查询', label: '查最近订单状态', text: '帮我查一下最近的订单状态' },
  { tag: '售后政策', label: '退货退款时效规则', text: '签收后多久可以申请退货退款？' },
  { tag: '领券助手', label: '查看可领优惠券', text: '看看现在有什么可领的优惠券' },
  { tag: '购物车', label: '查看我的购物车', text: '查看我购物车里的商品' },
];

/* 纯前端无依赖安全富文本渲染：先全量转义 HTML，再识别【引用】、列表、加粗与单号代码片段 */
function escapeSupportHtml(raw) {
  return String(raw || '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function formatInlineSupportHtml(escapedLine) {
  return escapedLine
    .replace(/`([^`\n]+)`/g, '<code class="sb-code">$1</code>')
    .replace(/\*\*([^*\n]+)\*\*/g, '<strong>$1</strong>');
}

function renderSupportBubbleHtml(rawText) {
  if (!rawText) return '';
  const normalized = String(rawText).replace(/\r\n/g, '\n');
  const lines = normalized.split('\n');
  const out = [];
  let idx = 0;

  if (lines.length && lines[0].startsWith('【引用】')) {
    const quoteBody = escapeSupportHtml(lines[0].slice(4).trim());
    if (quoteBody) {
      out.push('<div class="sb-quote"><span>引用</span>' + quoteBody + '</div>');
    }
    idx = 1;
  }

  let listType = '';
  const closeList = () => {
    if (listType) {
      out.push('</' + listType + '>');
      listType = '';
    }
  };

  for (; idx < lines.length; idx++) {
    const rawLine = lines[idx];
    const trimmed = rawLine.trim();
    if (!trimmed) {
      closeList();
      continue;
    }
    const escaped = escapeSupportHtml(rawLine);
    const headingMatch = escaped.match(/^\s*#{1,4}\s+(.+)$/);
    if (headingMatch) {
      closeList();
      out.push('<div class="sb-h">' + formatInlineSupportHtml(headingMatch[1]) + '</div>');
      continue;
    }
    const ulMatch = escaped.match(/^\s*[-*•]\s+(.+)$/);
    if (ulMatch) {
      if (listType !== 'ul') { closeList(); listType = 'ul'; out.push('<ul class="sb-list">'); }
      out.push('<li>' + formatInlineSupportHtml(ulMatch[1]) + '</li>');
      continue;
    }
    const olMatch = escaped.match(/^\s*\d+[.)、]\s+(.+)$/);
    if (olMatch) {
      if (listType !== 'ol') { closeList(); listType = 'ol'; out.push('<ol class="sb-list sb-ol">'); }
      out.push('<li>' + formatInlineSupportHtml(olMatch[1]) + '</li>');
      continue;
    }
    closeList();
    out.push('<p class="sb-p">' + formatInlineSupportHtml(escaped) + '</p>');
  }
  closeList();
  return out.join('');
}

const SUPPORT_CONVERSATION_LIMIT = 8;
const SupportDemo = (() => {
  const now = Date.now();
  const conversations = [
    {
      id: 'demo-official', name: '官方客服小星', role: '综合咨询', status: 'ONLINE',
      avatar: '', unread: 0, updatedAt: now - 1000 * 60 * 3,
      lastMessage: '您好，请问有什么可以帮您？',
    },
  ];
  const messages = {
    'demo-official': [
      { id: 'demo-m1', clientMessageId: '', senderType: 'AGENT', contentType: 'TEXT', content: '您好，这里是深星空官方客服。请问有什么可以帮您？', createdAt: now - 1000 * 60 * 18, status: 'READ' },
      { id: 'demo-m2', clientMessageId: '', senderType: 'USER', contentType: 'TEXT', content: '你好，我想了解订单相关的问题。', createdAt: now - 1000 * 60 * 16, status: 'READ' },
      { id: 'demo-m3', clientMessageId: '', senderType: 'AGENT', contentType: 'TEXT', content: '可以的。您可以直接描述遇到的问题，我会为您整理处理思路。', createdAt: now - 1000 * 60 * 15, status: 'READ' },
      { id: 'demo-m4', clientMessageId: '', senderType: 'USER', contentType: 'TEXT', content: '好的，谢谢你。', createdAt: now - 1000 * 60 * 5, status: 'READ' },
      { id: 'demo-m5', clientMessageId: '', senderType: 'AGENT', contentType: 'TEXT', content: '不客气。您好，请问有什么可以帮您？', createdAt: now - 1000 * 60 * 3, status: 'READ' },
    ],
  };
  const clone = value => JSON.parse(JSON.stringify(value));
  const wait = (value, delay = 240) => new Promise(resolve => setTimeout(() => resolve(clone(value)), delay));
  const syncConversation = (id, message) => {
    const conversation = conversations.find(item => item.id === id);
    if (!conversation) return;
    conversation.lastMessage = message.content;
    conversation.updatedAt = message.createdAt;
  };
  return {
    async createSupportConversation() {
      if (conversations.length >= SUPPORT_CONVERSATION_LIMIT) throw new Error('最多可同时拥有 8 个客服对话');
      const number = conversations.length + 1;
      const id = 'demo-conversation-' + number;
      conversations.unshift({ id, name: '客服对话 ' + number, role: '综合咨询', status: 'ONLINE',
        avatar: '', unread: 0, updatedAt: Date.now(), lastMessage: '' });
      return wait(id);
    },
    getSupportConversations(params = {}) {
      const page = Math.max(1, Number(params.page) || 1);
      const size = Math.max(1, Number(params.size) || 20);
      const start = (page - 1) * size;
      const rows = conversations.slice(start, start + size);
      return wait({ items: rows, hasMore: start + size < conversations.length, total: conversations.length });
    },
    getSupportMessages(id) { return wait({ items: messages[id] || [], hasMore: false, nextCursor: null }); },
    sendSupportMessage(id, payload) {
      const message = {
        id: 'demo-local-' + payload.clientMessageId,
        clientMessageId: payload.clientMessageId,
        senderType: 'USER', contentType: 'TEXT', content: payload.content,
        createdAt: Date.now(), status: 'DEMO',
      };
      messages[id] = [...(messages[id] || []), message];
      syncConversation(id, message);
      return wait(message, 420);
    },
    markSupportConversationRead(id) {
      const conversation = conversations.find(item => item.id === id);
      if (conversation) conversation.unread = 0;
      return wait({ success: true }, 80);
    },
  };
})();

/* 正在进行的 SSE 流：按会话保存 AbortController，离开页面时统一取消 */
const supportStreams = new Map();

/* Agent 写操作只下发“打开现有业务界面”的 action；卡片文案来自 Python 注册表（action.card），这里只注册前端界面适配器。
   每个 action 的 handler 只负责打开页面/弹窗/预置展示参数，不调用任何写接口；最终提交由用户在业务界面点击。 */
const SUPPORT_UI_ACTION_HANDLERS = {
  async cart_checkout() {
    await Cart.load();
    const items = Cart.sel().map(({ id, spec, qty, n }) => ({ id, spec, qty, n }));
    if (!items.length) {
      toast('购物车没有选中的商品，请先在购物车勾选');
      Store.cartOpen = true;
      return false;
    }
    Store.cartOpen = false;
    Store.co = { items, fromCart: true, key: idempotencyKey(), submitting: false };
    return true;
  },
  buy_now(p) {
    if (!p.productId) { toast('缺少商品信息，请重新咨询'); return false; }
    Store.uiPreset = { kind: 'buy_now', productId: p.productId, spec: p.spec || '', quantity: p.quantity || 1 };
    go('#/item/' + encodeURIComponent(p.productId));
    return true;
  },
  order_cancel(p) { return openOrderDetail(p); },
  order_pay(p) { return openOrderDetail(p); },
  order_receive(p) { return openOrderDetail(p); },
  order_review(p) {
    if (!p.orderNo) { toast('缺少订单号，请重新咨询'); return false; }
    Store.uiPreset = {
      kind: 'order_review', orderNo: p.orderNo,
      productId: p.productId ?? null, spec: p.spec ?? null,
    };
    go('#/me/orders/' + encodeURIComponent(p.orderNo));
    return true;
  },
  order_reorder(p) { return openOrderDetail(p); },
  after_sale_apply(p) {
    if (!p.orderNo) { toast('缺少订单号，请重新咨询'); return false; }
    Store.uiPreset = {
      kind: 'after_sale_apply', orderNo: p.orderNo,
      afterSaleType: p.afterSaleType || '', items: p.items || [],
    };
    go('#/me/orders/' + encodeURIComponent(p.orderNo));
    return true;
  },
  after_sale_cancel(p) { return openAfterSale(p, 'after_sale_cancel'); },
  after_sale_return(p) { return openAfterSale(p, 'after_sale_return'); },
  address_create() {
    Store.uiPreset = { kind: 'address_create' };
    go('#/me/address');
    return true;
  },
  address_edit(p) {
    Store.uiPreset = { kind: 'address_edit', addressId: p.addressId ?? null };
    go('#/me/address');
    return true;
  },
  address_delete(p) {
    if (p.addressId == null) { toast('缺少地址信息，请重新咨询'); return false; }
    Store.uiPreset = { kind: 'address_delete', addressId: p.addressId };
    go('#/me/address');
    return true;
  },
  address_set_default(p) {
    if (p.addressId == null) { toast('缺少地址信息，请重新咨询'); return false; }
    Store.uiPreset = { kind: 'address_set_default', addressId: p.addressId };
    go('#/me/address');
    return true;
  },
  async coupon_claim(p) {
    await Promise.allSettled([Coupons.loadAvailable(), Coupons.loadMine()]);
    Store.uiPreset = {
      kind: 'coupon_claim',
      couponTemplateId: p.couponTemplateId ?? null,
      couponTitle: p.couponTitle || '',
    };
    go('#/me/coupons');
    return true;
  },
  favorite_add(p) {
    if (!p.productId) { toast('缺少商品信息，请重新咨询'); return false; }
    Store.uiPreset = { kind: 'favorite_add', productId: p.productId };
    go('#/item/' + encodeURIComponent(p.productId));
    return true;
  },
  favorite_remove(p) {
    Store.uiPreset = { kind: 'favorite_remove', productId: p.productId ?? null };
    go('#/favorites/goods');
    return true;
  },
  favorite_shop_remove() { go('#/favorites/shops'); return true; },
  cart_add(p) {
    if (!p.productId) { toast('缺少商品信息，请重新咨询'); return false; }
    Store.uiPreset = {
      kind: 'cart_add', productId: p.productId,
      spec: p.spec || '', quantity: p.quantity || 1,
    };
    go('#/item/' + encodeURIComponent(p.productId));
    return true;
  },
  async cart_manage(p) {
    await Cart.load();
    Store.uiPreset = {
      kind: 'cart_manage',
      productId: p.productId ?? null,
      spec: p.spec ?? null,
    };
    Store.cartOpen = true;
    return true;
  },
  review_useful(p) {
    if (!p.productId) { toast('缺少商品信息，请重新咨询'); return false; }
    Store.uiPreset = { kind: 'review_useful', productId: p.productId, reviewId: p.reviewId ?? null };
    go('#/item/' + encodeURIComponent(p.productId));
    return true;
  },
  seckill_join() { go('#/seckill'); return true; },
  help_report() { Store.help = 'report'; return true; },
  help_feedback() { Store.help = 'feedback'; return true; },
};

function openOrderDetail(p) {
  if (!p.orderNo) { toast('缺少订单号，请重新咨询'); return false; }
  go('#/me/orders/' + encodeURIComponent(p.orderNo));
  return true;
}

function openAfterSale(p, kind) {
  if (!p.ticketNo) { toast('缺少售后单号，请重新咨询'); return false; }
  Store.uiPreset = { kind, ticketNo: p.ticketNo };
  go('#/me/aftersales');
  return true;
}

Comps.SupportView = {
  data() {
    return {
      quickPrompts: SUPPORT_QUICK_PROMPTS,
      conversations: [],
      activeId: '',
      messagesById: {},
      loadedById: {},
      drafts: {},
      sendingById: {},
      collapsed: false,
      mobileListOpen: false,
      loadingConversations: true,
      creatingConversation: false,
      conversationLimit: SUPPORT_CONVERSATION_LIMIT,
      conversationError: '',
      conversationsPage: 1,
      hasMoreConversations: false,
      messagesLoading: false,
      messagesError: '',
      demo: false,
      stickToBottom: true,
      showLatest: false,
      listRequest: 0,
      messageRequest: 0,
      previousTitle: '',
      olderCursor: {},
      hasMoreById: {},
      olderLoading: false,
      quoteTarget: null,
      ctxMenu: null,
    };
  },
  computed: {
    activeConversation() {
      return this.conversations.find(item => item.id === this.activeId) || null;
    },
    messages() {
      return this.messagesById[this.activeId] || [];
    },
    currentDraft: {
      get() { return this.drafts[this.activeId] || ''; },
      set(value) { if (this.activeId) this.drafts[this.activeId] = value; },
    },
    sending() { return !!this.sendingById[this.activeId]; },
    canSend() {
      return !!this.activeConversation && !this.sending && !this.messagesLoading
        && !!this.currentDraft.trim() && this.currentDraft.length <= 500;
    },
  },
  mounted() {
    this.previousTitle = document.title;
    document.title = '官方客服 - 深星空';
    try { this.collapsed = localStorage.getItem('sg_support_sidebar') === 'collapsed'; } catch (e) {}
    this.onGlobalClose = () => this.closeMessageMenu();
    this.onGlobalKeydown = (event) => { if (event.key === 'Escape') this.closeMessageMenu(); };
    this.onOperationCardRemoved = (event) => this.removeCardMessage(event && event.detail);
    document.addEventListener('click', this.onGlobalClose);
    document.addEventListener('keydown', this.onGlobalKeydown);
    window.addEventListener('scroll', this.onGlobalClose, true);
    window.addEventListener('sg:operation-card-removed', this.onOperationCardRemoved);
    this.loadConversations();
  },
  beforeUnmount() {
    this.listRequest += 1;
    this.messageRequest += 1;
    for (const controller of supportStreams.values()) {
      try { controller.abort(); } catch (e) {}
    }
    supportStreams.clear();
    document.removeEventListener('click', this.onGlobalClose);
    document.removeEventListener('keydown', this.onGlobalKeydown);
    window.removeEventListener('scroll', this.onGlobalClose, true);
    window.removeEventListener('sg:operation-card-removed', this.onOperationCardRemoved);
    document.title = this.previousTitle || '深星空';
  },
  methods: {
    formatBubble(text) {
      return renderSupportBubbleHtml(text);
    },
    streamStageTag(status) {
      const s = String(status || '');
      if (s.includes('确认')) return '等待确认';
      if (s.includes('核对回复') || s.includes('整理') || s.includes('重新')) return '安全校验';
      if (s.includes('处理操作')) return '执行操作';
      if (s.includes('检索') || s.includes('查询') || s.includes('核算') || s.includes('核对') || s.includes('工具')) return '工具调用';
      return '智能路由';
    },
    pickPrompt(promptText, sendNow = false) {
      if (!this.activeConversation || this.sending || this.messagesLoading) return;
      this.currentDraft = promptText;
      this.$nextTick(() => {
        this.resizeComposer();
        if (sendNow) this.send();
        else this.$refs.composer?.focus();
      });
    },
    canUseDemo(error) {
      return !error || error.status == null || error.status === 404 || error.status === 405;
    },
    async createConversation() {
      if (this.creatingConversation || this.loadingConversations || this.conversations.length >= this.conversationLimit) return;
      this.creatingConversation = true;
      try {
        const id = await (this.demo ? SupportDemo : API).createSupportConversation();
        await this.loadConversations(true, id);
      } catch (error) {
        toast(error.message || '创建对话失败，请重试');
        if (error.code === 40018) await this.loadConversations();
      } finally {
        this.creatingConversation = false;
      }
    },
    async loadConversations(reset = true, preferredId = this.activeId) {
      if (!reset && (this.loadingConversations || !this.hasMoreConversations)) return;
      const requestId = ++this.listRequest;
      if (reset) { this.conversationsPage = 1; this.conversations = []; }
      this.loadingConversations = true;
      this.conversationError = '';
      try {
        const params = { page: this.conversationsPage, size: 20 };
        let res;
        try {
          res = await API.getSupportConversations(params);
          this.demo = false;
        } catch (error) {
          if (!this.canUseDemo(error)) throw error;
          this.demo = true;
          res = await SupportDemo.getSupportConversations(params);
        }
        if (requestId !== this.listRequest) return;
        const rows = res.items || [];
        this.conversations = reset ? rows : this.mergeConversations(this.conversations, rows);
        this.hasMoreConversations = !!res.hasMore && rows.length > 0;
        const activeStillExists = this.conversations.some(item => item.id === preferredId);
        const nextId = activeStillExists ? preferredId : (this.conversations[0]?.id || '');
        this.activeId = nextId;
        if (nextId && (reset || !this.loadedById[nextId])) await this.selectConversation(nextId, reset);
        else if (!nextId) this.messagesError = '';
      } catch (error) {
        if (requestId !== this.listRequest) return;
        this.conversationError = error.message || '官方客服会话加载失败，请稍后重试';
        if (reset) { this.conversations = []; this.activeId = ''; this.hasMoreConversations = false; }
      } finally {
        if (requestId === this.listRequest) this.loadingConversations = false;
      }
    },
    mergeConversations(list, rows) {
      const seen = new Set(list.map(item => item.id));
      return [...list, ...rows.filter(item => !seen.has(item.id))];
    },
    onConversationsScroll(event) {
      const el = event.target;
      if (!el || !this.hasMoreConversations || this.loadingConversations) return;
      if (el.scrollTop + el.clientHeight >= el.scrollHeight - 40) {
        this.conversationsPage += 1;
        this.loadConversations(false);
      }
    },
    async selectConversation(id, force = false) {
      if (!id) return;
      const changed = this.activeId !== id;
      this.activeId = id;
      this.mobileListOpen = false;
      this.showLatest = false;
      this.stickToBottom = true;
      if (changed) this.messagesError = '';
      await this.loadMessages(id, force && !this.loadedById[id]);
      this.$nextTick(() => this.resizeComposer());
    },
    async loadMessages(id, force = false) {
      if (!id) return;
      if (!force && this.loadedById[id]) {
        this.messageRequest += 1;
        this.messagesLoading = false;
        this.messagesError = '';
        this.markRead(id);
        this.$nextTick(() => this.scrollToLatest(false));
        return;
      }
      const requestId = ++this.messageRequest;
      this.messagesLoading = true;
      this.messagesError = '';
      try {
        const service = this.demo ? SupportDemo : API;
        const data = await service.getSupportMessages(id, { limit: 5 });
        if (requestId !== this.messageRequest || this.activeId !== id) return;
        this.messagesById[id] = data.items || [];
        this.loadedById[id] = true;
        this.olderCursor[id] = data.nextCursor || '';
        this.hasMoreById[id] = !!data.hasMore;
        this.stickToBottom = true;
        this.$nextTick(() => this.scrollToLatest(false));
        this.markRead(id);
      } catch (error) {
        if (requestId !== this.messageRequest || this.activeId !== id) return;
        this.messagesError = error.message || '聊天记录加载失败，请稍后重试';
      } finally {
        if (requestId === this.messageRequest) this.messagesLoading = false;
      }
    },
    async markRead(id) {
      const conversation = this.conversations.find(item => item.id === id);
      if (!conversation || !conversation.unread) return;
      const rows = this.messagesById[id] || [];
      const lastReadMessageId = rows[rows.length - 1]?.id || '';
      try {
        const service = this.demo ? SupportDemo : API;
        await service.markSupportConversationRead(id, { lastReadMessageId });
        conversation.unread = 0;
      } catch (e) {}
    },
    toggleSidebar() {
      this.collapsed = !this.collapsed;
      try { localStorage.setItem('sg_support_sidebar', this.collapsed ? 'collapsed' : 'expanded'); } catch (e) {}
    },
    async sendContent(content, approvalId = '') {
      const conversationId = this.activeId;
      if (!conversationId) return;
      const clientMessageId = idempotencyKey();
      const message = {
        id: 'local-' + clientMessageId,
        clientMessageId,
        approvalId: approvalId || '',
        senderType: 'USER', contentType: 'TEXT', content,
        createdAt: Date.now(), status: 'SENDING',
      };
      this.messagesById[conversationId] = [...(this.messagesById[conversationId] || []), message];
      this.stickToBottom = true;
      this.showLatest = false;
      this.$nextTick(() => {
        this.resizeComposer();
        this.scrollToLatest(true);
      });
      await this.dispatchMessage(conversationId, message, message.approvalId);
    },
    async send() {
      if (!this.canSend) return;
      const quoted = this.quoteTarget && this.quoteTarget.content
        ? '【引用】' + this.shortText(this.quoteTarget.content, 50) + '\n'
        : '';
      const content = quoted + this.currentDraft.trim();
      this.quoteTarget = null;
      this.currentDraft = '';
      await this.sendContent(content);
    },
    async resolveApproval(message, choice) {
      const appr = message && message.approval;
      if (!appr || appr.status !== 'pending' || message._approvalSubmitting) return;
      if (this.sendingById[this.activeId]) return;
      if (!Auth.require()) return;
      message._approvalSubmitting = choice;
      const text = choice === 'confirm' ? '确认执行' : '取消';
      try {
        await this.sendContent(text, appr.id);
      } catch (e) {
        toast(e.message || '提交确认失败，请重试');
      } finally {
        if (appr.status === 'pending') message._approvalSubmitting = '';
      }
    },
    refreshAfterWrite(action) {
      const jobs = [];
      const name = String(action || '');
      if (name.startsWith('favorite_')) jobs.push(Fav.load());
      else if (name === 'coupon_claim') jobs.push(Coupons.loadMine(), Coupons.loadAvailable());
      else if (name.startsWith('cart_')) jobs.push(Cart.load());
      else if (name.startsWith('order_')) jobs.push(Orders.load());
      else if (name.startsWith('address_')) jobs.push(Addr.load());
      if (jobs.length) Promise.allSettled(jobs).catch(() => {});
    },
    async retry(message) {
      if (this.sending || !['FAILED', 'AWAITING_REPLY'].includes(message.status)) return;
      this.stickToBottom = true;
      await this.dispatchMessage(this.activeId, message);
    },
    uiActionMeta(action) {
      const card = (action && action.card) || {};
      return {
        title: card.title || '操作入口',
        desc: card.description || '打开对应业务界面完成操作，最终确认由您在界面中点击。',
        button: card.buttonText || '打开界面',
      };
    },
    actionTitle(action) { return this.uiActionMeta(action).title; },
    actionDesc(action) { return this.uiActionMeta(action).desc; },
    actionButton(action) { return this.uiActionMeta(action).button; },
    async openUiAction(action, message) {
      if (!action || !action.action) return;
      if (!Auth.require()) return;
      const handler = SUPPORT_UI_ACTION_HANDLERS[action.action];
      if (!handler) { toast('暂不支持该操作入口'); return; }
      try {
        const ok = await handler(action.params || {}, action);
        if (ok === false) return;
        const cards = Array.isArray(Store.operationCards) ? Store.operationCards.slice() : [];
        const messageId = message && message.id != null ? String(message.id) : '';
        const next = cards.filter(card => !(messageId && card.messageId === messageId));
        next.push({
          conversationId: this.activeId,
          messageId,
          action: action.action,
          actionId: action.action_id || '',
          openedAt: Date.now(),
        });
        Store.operationCards = next.slice(-10);
      } catch (e) {
        toast(e.message || '打开操作界面失败，请稍后重试');
      }
    },
    removeCardMessage(detail) {
      if (!detail || !detail.messageId) return;
      const rows = this.messagesById[detail.conversationId];
      if (!rows) return;
      const row = rows.find(item => String(item.id) === String(detail.messageId));
      if (!row) return;
      /* 只移除卡片，保留 Agent 回复正文与会话预览 */
      row.uiAction = null;
      row.approval = null;
    },
    async dispatchMessage(conversationId, message, approvalId = '') {
      this.sendingById[conversationId] = true;
      message.status = 'SENDING';
      const boundApprovalId = approvalId || message.approvalId || '';
      const demoMode = this.demo;
      const getRows = () => (
        this.messagesById[conversationId] || (this.messagesById[conversationId] = [])
      );
      const placeholderId = 'stream-' + message.clientMessageId;
      const findPlaceholder = () => getRows().find(item => item.id === placeholderId);
      const ensureReply = () => {
        const existing = findPlaceholder();
        if (existing) return existing;
        getRows().push({
          id: placeholderId,
          clientMessageId: '',
          senderType: 'AGENT',
          contentType: 'TEXT',
          content: '',
          createdAt: Date.now(),
          status: 'SENT',
          streaming: true,
          streamingStatus: '正在思考…',
        });
        return getRows()[getRows().length - 1];
      };
      let persistedReply = null;
      try {
        if (demoMode) {
          const res = await SupportDemo.sendSupportMessage(conversationId, {
            clientMessageId: message.clientMessageId,
            contentType: 'TEXT',
            content: message.content,
          }, message.clientMessageId);
          const saved = res || {};
          const rows = getRows();
          const index = rows.findIndex(item => item.clientMessageId === message.clientMessageId);
          const nextMessage = { ...message, ...saved, clientMessageId: message.clientMessageId, status: 'DEMO' };
          if (index >= 0) rows.splice(index, 1, nextMessage);
          return;
        }

        const scrollIfNeeded = () => {
          if (this.activeId === conversationId && this.stickToBottom) {
            this.$nextTick(() => { if (this.activeId === conversationId) this.scrollToLatest(false); });
          }
        };
        const syncConversation = (text, at) => {
          const conversation = this.conversations.find(item => item.id === conversationId);
          if (!conversation) return;
          if (text) conversation.lastMessage = text;
          if (at) conversation.updatedAt = at;
        };

        let liveAction = null;
        let liveApproval = null;
        const updateApprovalRow = (resolution) => {
          if (!resolution || !resolution.id) return;
          const row = getRows().find(item => item.approval && String(item.approval.id) === String(resolution.id));
          if (!row) return;
          row.approval = null;
          row._approvalSubmitting = '';
          const realId = row.id != null && !String(row.id).startsWith('stream-') && !String(row.id).startsWith('local-');
          if (realId && !String(conversationId).startsWith('demo')) {
            API.retireSupportCard(conversationId, row.id).catch(() => {});
          }
          scrollIfNeeded();
        };
        const onEvent = (name, data) => {
          data = data || {};
          if (name === 'meta') {
            const saved = data.userMessage;
            if (!saved) return;
            const rows = getRows();
            const index = rows.findIndex(item => item.clientMessageId === message.clientMessageId);
            if (index >= 0) {
              rows.splice(index, 1, {
                ...message, ...saved, clientMessageId: message.clientMessageId,
                status: 'AWAITING_REPLY',
              });
            }
          } else if (name === 'start') {
            const reply = ensureReply();
            reply.content = '';
            reply.streaming = true;
            reply.streamingStatus = '正在思考…';
            scrollIfNeeded();
          } else if (name === 'tool') {
            const reply = ensureReply();
            const hints = {
              search_products: '正在检索商品…',
              get_product_detail: '正在查询商品详情…',
              list_my_orders: '正在查询订单…',
              get_order_detail: '正在查询订单详情…',
              preview_order: '正在核算订单金额…',
              search_after_sale_policy: '正在查询售后政策…',
              precheck_after_sale: '正在核对售后资格…',
              list_my_after_sales: '正在查询售后进度…',
              get_after_sale_detail: '正在查询售后详情…',
              get_my_coupons: '正在查询优惠券…',
              list_available_coupons: '正在查询可领取优惠券…',
              get_cart: '正在查询购物车…',
            };
            reply.streamingStatus = String(data.name || '').startsWith('write:')
              ? '正在处理操作…' : (hints[data.name] || '正在调用工具…');
            if (data.task_id) {
              reply.taskHints = { ...reply.taskHints, [data.task_id]: reply.streamingStatus };
              reply.streamingStatus = Object.values(reply.taskHints).join(' ');
            }
            scrollIfNeeded();
          } else if (name === 'progress') {
            const reply = ensureReply();
            reply.streamingStatus = data.stage === 'verifying' ? '正在核对回复…' : '正在整理回复…';
            scrollIfNeeded();
          } else if (name === 'token') {
            const reply = ensureReply();
            if (data.text) {
              reply.streamingStatus = '';
              reply.content += String(data.text);
              scrollIfNeeded();
            }
          } else if (name === 'reset') {
            const reply = ensureReply();
            reply.content = '';
            reply.streamingStatus = '正在重新生成…';
            scrollIfNeeded();
          } else if (name === 'approval') {
            liveApproval = data;
            const reply = ensureReply();
            reply.approval = data;
            reply.streamingStatus = '等待您的确认…';
            scrollIfNeeded();
          } else if (name === 'approval_resolved') {
            updateApprovalRow(data);
          } else if (name === 'persisted') {
            const reply = data.reply;
            if (!reply) return;
            persistedReply = reply;
            const rows = getRows();
            const index = rows.findIndex(item => item.id === placeholderId);
            const user = rows.find(item => item.clientMessageId === message.clientMessageId);
            if (user) user.status = 'SENT';
            const finalMessage = { ...reply, streaming: false, streamingStatus: '' };
            if (liveApproval && !finalMessage.approval) finalMessage.approval = liveApproval;
            if (index >= 0) rows.splice(index, 1);
            const savedIndex = rows.findIndex(item => item.id === reply.id);
            if (savedIndex >= 0) rows.splice(savedIndex, 1, finalMessage);
            else rows.splice(index >= 0 ? index : rows.length, 0, finalMessage);
            syncConversation(reply.content, reply.createdAt || Date.now());
            scrollIfNeeded();
          } else if (name === 'done') {
            if (data.status === 'AWAITING_REPLY') {
              toast('消息已收到，稍后可查看回复');
              return;
            }
            if (data.ui_action) liveAction = data.ui_action;
            if (data.approval && data.approval.status === 'pending') liveApproval = data.approval;
            const placeholder = findPlaceholder() || (!persistedReply && data.content ? ensureReply() : null);
            if (placeholder) {
              placeholder.streaming = false;
              placeholder.streamingStatus = '';
              if (!persistedReply && data.content != null && data.content !== '') {
                placeholder.content = String(data.content);
              }
              if (liveAction) placeholder.uiAction = liveAction;
              if (liveApproval) placeholder.approval = liveApproval;
            }
            if (persistedReply) {
              const row = getRows().find(item => String(item.id) === String(persistedReply.id));
              if (row && liveAction && !row.uiAction) row.uiAction = liveAction;
              if (row && liveApproval && !row.approval) row.approval = liveApproval;
            }
            if (data.approval_resolution) updateApprovalRow(data.approval_resolution);
            if (data.write_result && data.write_result.action) this.refreshAfterWrite(data.write_result.action);
            if (!persistedReply && data.content) syncConversation(String(data.content), Date.now());
            scrollIfNeeded();
          } else if (name === 'error') {
            toast(data.message || '回答中断，请重试');
            const placeholder = findPlaceholder();
            if (placeholder) placeholder.streamingStatus = '';
          }
        };

        const controller = new AbortController();
        supportStreams.set(conversationId, controller);
        await API.streamSupportMessage(conversationId, {
          clientMessageId: message.clientMessageId,
          contentType: 'TEXT',
          content: message.content,
          ...(boundApprovalId ? { approvalId: boundApprovalId } : {}),
        }, { onEvent, signal: controller.signal });

        const user = getRows().find(item => item.clientMessageId === message.clientMessageId);
        if (!persistedReply && user?.status === 'SENDING') user.status = 'FAILED';
        const leftover = findPlaceholder();
        if (leftover && leftover.streaming) {
          leftover.streaming = false;
          leftover.streamingStatus = '';
          if (!leftover.content) leftover.content = '连接已中断，可查看原消息的回复';
        }
      } catch (error) {
        if (error && error.name === 'AbortError') return;
        const rows = getRows();
        const uiMessage = rows.find(item => item.clientMessageId === message.clientMessageId);
        const userPending = !!uiMessage && uiMessage.status === 'SENDING';
        if (userPending) uiMessage.status = 'FAILED';
        const placeholder = findPlaceholder();
        if (placeholder) {
          placeholder.streaming = false;
          placeholder.streamingStatus = '';
          if (!placeholder.content) placeholder.content = '连接已中断，可查看原消息的回复';
        }
        toast(error.message || '消息发送失败，请点击重试');
      } finally {
        this.sendingById[conversationId] = false;
        supportStreams.delete(conversationId);
      }
    },

    shortText(text, max = 60) {
      if (!text) return '';
      const trimmed = String(text).replace(/\s+/g, ' ').trim();
      return trimmed.length > max ? trimmed.slice(0, max) + '…' : trimmed;
    },
    messageSenderName(message) {
      if (this.isUser(message)) return '我';
      return this.activeConversation ? this.activeConversation.name : '官方客服';
    },
    async copyMessage(message) {
      const text = message && message.content ? String(message.content) : '';
      if (!text) return;
      try {
        if (navigator.clipboard && navigator.clipboard.writeText) {
          await navigator.clipboard.writeText(text);
        } else {
          const holder = document.createElement('textarea');
          holder.value = text;
          holder.setAttribute('readonly', '');
          holder.style.position = 'fixed';
          holder.style.opacity = '0';
          document.body.appendChild(holder);
          holder.select();
          document.execCommand('copy');
          document.body.removeChild(holder);
        }
        toast('已复制到剪贴板');
      } catch (e) {
        toast('复制失败，请手动选中文字');
      }
      this.closeMessageMenu();
    },
    quoteMessage(message) {
      if (!message || !message.content) return;
      this.quoteTarget = { content: String(message.content), name: this.messageSenderName(message) };
      this.closeMessageMenu();
      this.$nextTick(() => { if (this.$refs.composer) this.$refs.composer.focus(); });
    },
    cancelQuote() {
      this.quoteTarget = null;
    },
    openMessageMenu(event, message) {
      if (!message || !message.content) return;
      const width = 124;
      const height = 82;
      const x = Math.min(event.clientX, window.innerWidth - width - 8);
      const y = Math.min(event.clientY, window.innerHeight - height - 8);
      this.ctxMenu = { message, x: Math.max(8, x), y: Math.max(8, y) };
    },
    closeMessageMenu() {
      if (this.ctxMenu) this.ctxMenu = null;
    },
    onComposerKeydown(event) {
      if (event.key !== 'Enter' || event.shiftKey || event.isComposing || event.keyCode === 229) return;
      event.preventDefault();
      this.send();
    },
    resizeComposer() {
      const input = this.$refs.composer;
      if (!input) return;
      input.style.height = 'auto';
      input.style.height = Math.min(input.scrollHeight, 118) + 'px';
    },
    onMessagesScroll() {
      const element = this.$refs.chatScroll;
      if (!element) return;
      const distance = element.scrollHeight - element.scrollTop - element.clientHeight;
      this.stickToBottom = distance < 72;
      this.showLatest = distance >= 160;
      if (element.scrollTop < 48 && this.hasMoreById[this.activeId] && !this.olderLoading) {
        this.loadOlder();
      }
    },
    async loadOlder() {
      const id = this.activeId;
      const cursor = this.olderCursor[id];
      if (!id || !cursor || this.olderLoading || this.messagesLoading) return;
      const element = this.$refs.chatScroll;
      const beforeHeight = element ? element.scrollHeight : 0;
      const beforeTop = element ? element.scrollTop : 0;
      this.olderLoading = true;
      try {
        const service = this.demo ? SupportDemo : API;
        const data = await service.getSupportMessages(id, { cursor, limit: 5 });
        if (this.activeId !== id) return;
        const rows = this.messagesById[id] || [];
        const seen = new Set(rows.map(item => item.id));
        const older = (data.items || []).filter(item => !seen.has(item.id));
        this.messagesById[id] = [...older, ...rows];
        this.olderCursor[id] = data.nextCursor || '';
        this.hasMoreById[id] = !!data.hasMore;
        this.$nextTick(() => {
          if (!element) return;
          element.scrollTop = element.scrollHeight - beforeHeight + beforeTop;
        });
      } catch (error) {
        toast(error.message || '更早的消息加载失败');
      } finally {
        this.olderLoading = false;
      }
    },
    scrollToLatest(smooth = true) {
      const element = this.$refs.chatScroll;
      if (!element) return;
      const reduceMotion = matchMedia('(prefers-reduced-motion: reduce)').matches;
      element.scrollTo({ top: element.scrollHeight, behavior: smooth && !reduceMotion ? 'smooth' : 'auto' });
      this.stickToBottom = true;
      this.showLatest = false;
    },
    refreshMessages() {
      if (this.activeId && !this.messagesLoading) this.loadMessages(this.activeId, true);
    },
    isUser(message) { return String(message.senderType).toUpperCase() === 'USER'; },
    agentAvatar(conversation) {
      return (conversation && conversation.avatar) || SUPPORT_AGENT_AVATAR;
    },
    statusText(status) { return ({ ONLINE: '在线服务中', BUSY: '繁忙', OFFLINE: '离线' })[status] || '离线'; },
    messageStatus(message) {
      return ({ SENDING: '发送中', FAILED: '发送失败', AWAITING_REPLY: '已发送，回复待确认', DEMO: '仅本地演示', READ: '已读', SENT: '已送达' })[message.status] || '已送达';
    },
    formatTime(timestamp) {
      if (!timestamp) return '';
      const date = new Date(timestamp);
      return Number.isNaN(date.getTime()) ? '' : `${pad(date.getHours())}:${pad(date.getMinutes())}`;
    },
    formatFullTime(timestamp) {
      if (!timestamp) return '';
      const date = new Date(timestamp);
      if (Number.isNaN(date.getTime())) return '';
      return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} `
        + `${pad(date.getHours())}:${pad(date.getMinutes())}`;
    },
    formatListTime(timestamp) {
      const date = new Date(timestamp);
      if (!timestamp || Number.isNaN(date.getTime())) return '';
      const today = new Date();
      const sameDay = date.toDateString() === today.toDateString();
      if (sameDay) return this.formatTime(timestamp);
      return `${pad(date.getMonth() + 1)}-${pad(date.getDate())}`;
    },
    showDay(index) {
      const current = this.messages[index];
      if (!current || !current.createdAt) return false;
      if (index === 0) return true;
      const previous = this.messages[index - 1];
      if (!previous || !previous.createdAt) return true;
      return new Date(current.createdAt).toDateString() !== new Date(previous.createdAt).toDateString();
    },
    dayLabel(timestamp) {
      if (!timestamp) return '';
      const date = new Date(timestamp);
      if (Number.isNaN(date.getTime())) return '';
      return `${pad(date.getMonth() + 1)}-${pad(date.getDate())} `
        + `${pad(date.getHours())}:${pad(date.getMinutes())}`;
    },
  },
  template: `<div class="w pg support-page">
  <div class="crumb"><a @click="go('#/')">首页</a> / 帮助中心 / <span>官方智能客服</span></div>
  <section class="support-shell" :class="{ collapsed, 'mobile-open': mobileListOpen }" aria-label="官方客服会话">
    <button v-if="mobileListOpen" class="support-list-mask" aria-label="关闭客服列表" @click="mobileListOpen=false"></button>
    <aside id="support-conversation-list" class="support-sidebar" aria-label="用户接触过的官方客服列表">
      <div class="support-side-head">
        <div class="support-side-title">
          <span class="support-brand-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="M4 13v-2a8 8 0 0 1 16 0v2"></path><path d="M4 13a2 2 0 0 1 2-2h1v6H6a2 2 0 0 1-2-2v-2ZM20 13a2 2 0 0 0-2-2h-1v6h1a2 2 0 0 0 2-2v-2ZM17 17c0 2-2 3-5 3"></path></svg></span>
          <div class="support-side-heading"><h2>官方客服</h2><p v-if="!loadingConversations && !conversationError">{{ conversations.length }} / {{ conversationLimit }} 个对话</p></div>
        </div>
        <button class="support-icon-btn support-collapse" type="button" :aria-expanded="!collapsed" :aria-label="collapsed ? '展开客服列表' : '收起客服列表'" :title="collapsed ? '展开客服列表' : '收起客服列表'" @click="toggleSidebar">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="m14 7-5 5 5 5"></path><path d="M20 4v16"></path></svg>
        </button>
      </div>

      <button class="support-new-conversation" type="button" :disabled="creatingConversation || loadingConversations || !!conversationError || conversations.length >= conversationLimit" :title="conversations.length >= conversationLimit ? '已达到 8 个对话上限' : '新建对话'" aria-label="新建客服对话" @click="createConversation">
        <span aria-hidden="true">＋</span><span class="support-new-label">{{ conversations.length >= conversationLimit ? '已达到对话上限' : (creatingConversation ? '正在创建…' : '新建对话') }}</span>
      </button>
      <div v-if="loadingConversations" class="support-list support-list-state" aria-label="正在加载客服列表">
        <div v-for="i in 4" :key="i" class="support-conversation-skeleton"><i></i><span><b></b><b></b></span></div>
      </div>
      <div v-else-if="conversationError" class="support-list-state support-side-message">
        <p>{{ conversationError }}</p><button type="button" @click="loadConversations">重新加载</button>
      </div>
      <div v-else-if="!conversations.length" class="support-list-state support-side-message">
        <p>暂无官方客服会话</p><span>您接触过的客服会显示在这里</span>
      </div>
      <nav v-else class="support-list" aria-label="切换官方客服会话" @scroll="onConversationsScroll">
        <button v-for="conversation in conversations" :key="conversation.id" type="button" class="support-conversation" :class="{ on: activeId===conversation.id }" :aria-current="activeId===conversation.id ? 'page' : undefined" :aria-label="collapsed ? conversation.name + '，' + conversation.role + (conversation.unread ? '，' + conversation.unread + ' 条未读消息' : '') : undefined" :title="collapsed ? conversation.name : ''" @click="selectConversation(conversation.id)">
          <span class="support-avatar">
            <img class="support-avatar-img" :src="agentAvatar(conversation)" alt="">
            <i class="support-presence" :class="conversation.status"></i>
            <b v-if="conversation.unread" :aria-label="conversation.unread + ' 条未读消息'">{{ conversation.unread > 99 ? '99+' : conversation.unread }}</b>
          </span>
          <span class="support-conversation-main">
            <span class="support-conversation-top"><strong>{{ conversation.name }}</strong><time>{{ formatListTime(conversation.updatedAt) }}</time></span>
            <span class="support-conversation-role">{{ conversation.role }} · 多 Agent 协同</span>
            <span class="support-conversation-last">{{ conversation.lastMessage || '暂无聊天记录' }}</span>
          </span>
        </button>
      </nav>
      <div class="support-list-more" v-if="hasMoreConversations">{{ loadingConversations ? '正在加载更多会话…' : '向下滚动加载更多' }}</div>
      <div class="support-list-more" v-else-if="conversations.length">已展示全部会话</div>
      <div class="support-side-foot"><i></i><span>深星空多 Agent 智能客服</span></div>
    </aside>

    <section class="support-chat" aria-label="官方客服对话区">
      <header class="support-chat-head">
        <button class="support-icon-btn support-mobile-list" type="button" aria-label="打开客服列表" aria-controls="support-conversation-list" :aria-expanded="mobileListOpen" @click="mobileListOpen=true">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="M4 6h16M4 12h16M4 18h16"></path></svg>
        </button>
        <template v-if="activeConversation">
          <span class="support-avatar support-header-avatar"><img class="support-avatar-img" :src="agentAvatar(activeConversation)" alt=""><i class="support-presence" :class="activeConversation.status"></i></span>
          <div class="support-agent-heading">
            <div><h2>{{ activeConversation.name }}</h2><span class="support-official-badge">官方智能体</span><span v-if="demo" class="support-demo-badge">演示模式</span></div>
            <p><i class="support-presence" :class="activeConversation.status"></i>{{ statusText(activeConversation.status) }}<span>·</span>导购 / 订单 / 售后 / 优惠券 / 账户全覆盖</p>
          </div>
        </template>
        <div v-else class="support-agent-heading"><h2>官方客服</h2><p>选择左侧客服开始会话</p></div>
        <button class="support-icon-btn support-refresh" type="button" title="刷新聊天记录" aria-label="刷新聊天记录" :disabled="!activeId || messagesLoading" @click="refreshMessages">
          <svg :class="{ spinning: messagesLoading }" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="M20 11a8 8 0 1 0-2.34 5.66"></path><path d="M20 4v7h-7"></path></svg>
        </button>
      </header>

      <div v-if="demo" class="support-demo-banner" role="status">当前为离线演示模式，消息仅保留在本地浏览器，不会提交到服务端。</div>

      <div class="support-chat-body">
        <div ref="chatScroll" class="support-messages" role="log" aria-live="polite" aria-relevant="additions" aria-label="用户与官方客服的聊天记录" @scroll="onMessagesScroll">
          <div v-if="messagesLoading" class="support-message-state"><span class="support-loader"></span><p>正在同步聊天记录…</p></div>
          <div v-else-if="messagesError" class="support-message-state"><p>{{ messagesError }}</p><button type="button" @click="refreshMessages">重新加载</button></div>
          <div v-else-if="!activeConversation" class="support-message-state support-empty-chat">
            <span class="support-empty-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" aria-hidden="true"><path d="M21 11.5a8.4 8.4 0 0 1-9 8.5 9.7 9.7 0 0 1-4-.9L3 21l1.8-4.4A8.3 8.3 0 0 1 3 11.5a8.4 8.4 0 0 1 9-8.5 8.4 8.4 0 0 1 9 8.5Z"></path></svg></span>
            <h3>官方客服，为您解答</h3><p>从左侧客服列表中选择会话，即可查看历史沟通记录并继续咨询。</p>
          </div>
          <div v-else-if="!messages.length" class="support-message-state support-empty-chat">
            <span class="support-empty-icon"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" aria-hidden="true"><path d="M12 3l1.9 4.7L18.6 9.6l-4.7 1.9L12 16.2l-1.9-4.7L5.4 9.6l4.7-1.9L12 3z" stroke-linejoin="round"/><path d="M19 16l.9 2.1 2.1.9-2.1.9-.9 2.1-.9-2.1-2.1-.9 2.1-.9.9-2.1z"/></svg></span>
            <h3>您好，我是深星空智能客服</h3>
            <p>支持商品导购检索、订单与金额核算、售后政策解答与资格预检，您可以直接点击下方常见问题开始：</p>
            <div class="support-welcome-grid">
              <button v-for="qp in quickPrompts" :key="qp.label" type="button" class="support-welcome-card" @click="pickPrompt(qp.text)">
                <span class="swc-tag">{{ qp.tag }}</span>
                <b>{{ qp.text }}</b>
              </button>
            </div>
          </div>
          <template v-else>
            <div v-if="olderLoading" class="support-history-note">正在加载更早的消息…</div>
            <div v-else-if="hasMoreById[activeId]" class="support-history-note">↑ 向上滚动加载更早的消息</div>
            <div v-else class="support-history-note">已显示最早的历史消息</div>
            <template v-for="(message, index) in messages" :key="message.id || message.clientMessageId">
              <div v-if="showDay(index)" class="support-day"><span>{{ dayLabel(message.createdAt) }}</span></div>
              <div class="support-message" :class="{ mine: isUser(message) }" @contextmenu.prevent="openMessageMenu($event, message)">
                <span v-if="!isUser(message)" class="support-avatar support-message-avatar"><img class="support-avatar-img" :src="agentAvatar(activeConversation)" alt=""></span>
                <div class="support-message-content">
                  <div class="support-message-meta"><span>{{ isUser(message) ? '我' : activeConversation.name }}</span><time :title="formatFullTime(message.createdAt)">{{ formatTime(message.createdAt) }}</time></div>
                  <div class="support-bubble" :class="{ 'is-thinking': message.streaming && !message.content }">
                    <div v-if="message.content" class="sb-rich" v-html="formatBubble(message.content)"></div>
                    <span v-if="message.streaming && message.content" class="support-stream-cursor" aria-hidden="true">▍</span>
                    <div v-if="message.streaming && !message.content" class="support-thinking">
                      <span class="support-dots" aria-hidden="true"><i></i><i></i><i></i></span>
                      <span class="support-stage-pill">{{ streamStageTag(message.streamingStatus) }}</span>
                      <span class="support-stream-hint">{{ message.streamingStatus || '正在思考…' }}</span>
                    </div>
                  </div>
                  <div v-if="!message.streaming && message.uiAction" class="support-action-card">
                    <div class="sac-badge"><svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true"><path d="M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6"/><path d="M15 3h6v6M10 14 21 3" stroke-linecap="round" stroke-linejoin="round"/></svg>界面直达 · 需您确认提交</div>
                    <div class="support-action-head">{{ actionTitle(message.uiAction) }}</div>
                    <div class="support-action-desc">{{ actionDesc(message.uiAction) }}</div>
                    <button type="button" class="support-action-btn" @click.stop="openUiAction(message.uiAction, message)"><span>{{ actionButton(message.uiAction) }}</span><span aria-hidden="true">→</span></button>
                  </div>
                  <div v-if="!message.streaming && message.approval" class="support-approval-card" :class="message.approval.status">
                    <div class="sap-badge"><svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true"><path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"/></svg>安全门禁 · 需您二次确认</div>
                    <div class="support-action-head">{{ message.approval.title || '确认执行该操作' }}</div>
                    <div class="support-approval-summary">{{ message.approval.summary }}</div>
                    <div v-if="message.approval.status === 'pending'" class="support-approval-actions">
                      <button type="button" class="support-approval-confirm" :disabled="!!message._approvalSubmitting" @click.stop="resolveApproval(message, 'confirm')">{{ message._approvalSubmitting === 'confirm' ? '提交中…' : '确认执行' }}</button>
                      <button type="button" class="support-approval-cancel" :disabled="!!message._approvalSubmitting" @click.stop="resolveApproval(message, 'cancel')">{{ message._approvalSubmitting === 'cancel' ? '取消中…' : '取消' }}</button>
                    </div>
                    <div v-else class="support-approval-status">{{ message.approval.status === 'approved' ? '✓ 已确认执行' : '已取消该操作' }}</div>
                  </div>
                  <div v-if="!message.streaming && message.content" class="support-msg-actions">
                    <button type="button" class="support-msg-act" @click.stop="copyMessage(message)">复制</button>
                    <button type="button" class="support-msg-act" @click.stop="quoteMessage(message)">引用</button>
                  </div>
                  <div v-if="isUser(message)" class="support-message-status" :class="message.status">
                    <span>{{ messageStatus(message) }}</span><button v-if="message.status==='FAILED' || message.status==='AWAITING_REPLY'" type="button" :disabled="sending" @click="retry(message)">{{ message.status==='FAILED' ? '重试' : '查看回复' }}</button>
                  </div>
                </div>
              </div>
            </template>
          </template>
        </div>
        <button v-if="showLatest" class="support-latest" type="button" @click="scrollToLatest(true)">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="m6 9 6 6 6-6"></path></svg>回到最新消息
        </button>
      </div>

      <form class="support-composer" @submit.prevent="send">
        <div class="support-quick-bar" v-if="activeConversation && messages.length && !sending" aria-label="快捷咨询指令">
          <button v-for="qp in quickPrompts" :key="qp.label" type="button" class="support-quick-chip" @click="pickPrompt(qp.text)">{{ qp.label }}</button>
        </div>
        <div v-if="quoteTarget" class="support-quote-bar">
          <span class="support-quote-label">引用 {{ quoteTarget.name }}</span>
          <span class="support-quote-text">{{ shortText(quoteTarget.content, 60) }}</span>
          <button type="button" class="support-quote-close" @click.stop="cancelQuote" aria-label="取消引用">✕</button>
        </div>
        <div class="support-input-wrap">
          <textarea ref="composer" v-model="currentDraft" rows="1" maxlength="500" :disabled="!activeConversation || messagesLoading" :placeholder="activeConversation ? '输入您想咨询的商品、订单号或售后问题…' : '请先选择官方客服会话'" aria-label="发送给官方客服的消息" @keydown="onComposerKeydown" @input="resizeComposer"></textarea>
          <span v-if="currentDraft.length >= 380">{{ currentDraft.length }}/500</span>
        </div>
        <div class="support-composer-foot">
          <span>Enter 发送 · Shift + Enter 换行 · 右键或悬停消息可复制/引用</span>
          <button class="support-send" type="submit" :disabled="!canSend">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="m22 2-7 20-4-9-9-4 20-7Z"></path><path d="M22 2 11 13"></path></svg>{{ sending ? '响应中…' : '发送' }}
          </button>
        </div>
      </form>
    </section>
  </section>
  <div v-if="ctxMenu" class="support-ctx-menu" :style="{ left: ctxMenu.x + 'px', top: ctxMenu.y + 'px' }" @click.stop @contextmenu.prevent>
    <button type="button" @click="copyMessage(ctxMenu.message)">复制文本</button>
    <button type="button" @click="quoteMessage(ctxMenu.message)">引用回复</button>
  </div>
</div>`,
};
