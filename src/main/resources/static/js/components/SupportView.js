/* 官方客服：独立会话页。真实接口不可用时，仅以明确标注的本地演示数据预览交互。 */
const SUPPORT_AGENT_AVATAR = 'img/support-avatar.png';

const SUPPORT_QUICK_PROMPTS = [
  { icon: 'bag', label: '挑选商品', text: '推荐一款 300 元以内的蓝牙耳机' },
  { icon: 'box', label: '查询订单', text: '我最近的订单发货了吗？' },
  { icon: 'refund', label: '退货退款', text: '签收后多久可以申请退货退款？' },
  { icon: 'ticket', label: '领取优惠', text: '现在有哪些优惠券可以领？' },
  { icon: 'cart', label: '查看购物车', text: '查看我购物车里的商品' },
  { icon: 'price', label: '试算到手价', text: '购物车里选中的商品用哪张券最省？' },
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
      quotesById: {},
      ctxMenu: null,
    };
  },
  computed: {
    guest() { return !Store.user && !Store.token; },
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
    quoteTarget: {
      get() { return this.quotesById[this.activeId] || null; },
      set(value) { if (this.activeId) this.quotesById[this.activeId] = value; },
    },
    sending() { return !!this.sendingById[this.activeId]; },
    canSend() {
      return !!this.activeConversation && !this.sending && !this.messagesLoading && !this.messagesError
        && !!this.currentDraft.trim() && this.currentDraft.length <= 500;
    },
  },
  mounted() {
    this.previousTitle = document.title;
    document.title = '官方客服 - 深星空';
    try { this.collapsed = localStorage.getItem('sg_support_sidebar') === 'collapsed'; } catch (e) {}
    this.onGlobalClose = () => this.closeMessageMenu();
    this.onGlobalKeydown = (event) => {
      if (event.key !== 'Escape') return;
      if (this.ctxMenu) this.closeMessageMenu();
      else if (this.mobileListOpen) this.closeMobileList();
    };
    this.onOperationCardRemoved = (event) => this.removeCardMessage(event && event.detail);
    this.mobileLayout = matchMedia('(max-width: 760px)');
    this.mobileLayout.addEventListener('change', this.closeMobileList);
    document.addEventListener('click', this.onGlobalClose);
    document.addEventListener('keydown', this.onGlobalKeydown);
    window.addEventListener('scroll', this.onGlobalClose, true);
    window.addEventListener('sg:operation-card-removed', this.onOperationCardRemoved);
    if (!this.guest) {
      /* 编辑多行、引用消息或旋转设备时仅让原本在底部的用户跟随新高度。 */
      if (typeof ResizeObserver !== 'undefined') {
        this.chatResize = new ResizeObserver(() => {
          if (this.stickToBottom && !this.messagesLoading && this.messages.length) this.scrollToLatest(false);
        });
        this.chatResize.observe(this.$refs.chatScroll);
      }
      this.loadConversations();
    }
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
    this.mobileLayout.removeEventListener('change', this.closeMobileList);
    this.chatResize?.disconnect();
    window.removeEventListener('scroll', this.onGlobalClose, true);
    window.removeEventListener('sg:operation-card-removed', this.onOperationCardRemoved);
    document.title = this.previousTitle || '深星空';
  },
  methods: {
    formatBubble(text) {
      return renderSupportBubbleHtml(text);
    },
    openMobileList() {
      this.mobileListOpen = true;
      this.$nextTick(() => this.$refs.closeList?.focus());
    },
    closeMobileList() {
      if (!this.mobileListOpen) return;
      this.mobileListOpen = false;
      this.$nextTick(() => this.$refs.openList?.focus());
    },
    pickPrompt(promptText) {
      if (!this.activeConversation || this.sending || this.messagesLoading) return;
      const draft = this.currentDraft.trim();
      const keepDraft = draft && !this.quickPrompts.some(q => q.text === draft);
      const text = keepDraft ? draft + '\n' + promptText : promptText;
      if (text.length > 500) { toast('请先缩短输入内容'); return; }
      this.currentDraft = text;
      this.$refs.composer?.focus();
      this.$nextTick(() => {
        this.resizeComposer();
        this.$refs.composer?.setSelectionRange(text.length, text.length);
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
      this.closeMobileList();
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
        this.$nextTick(() => { if (this.messages.length) this.scrollToLatest(false); });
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
        this.$nextTick(() => { if (this.messages.length) this.scrollToLatest(false); });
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
      if (this.activeId && !this.messagesLoading && !this.sending) this.loadMessages(this.activeId, true);
    },
    isUser(message) { return String(message.senderType).toUpperCase() === 'USER'; },
    agentAvatar(conversation) {
      return (conversation && conversation.avatar) || SUPPORT_AGENT_AVATAR;
    },
    messageStatus(message) {
      if (this.sending && message.status === 'AWAITING_REPLY') return '已发送';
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
      if (date.toDateString() === new Date().toDateString()) return '今天';
      return `${date.getMonth() + 1} 月 ${date.getDate()} 日`;
    },
  },
  template: `<div class="w svc svc-support">
  <section v-if="guest" class="svc-guest" aria-labelledby="support-greeting">
    <span class="svc-portrait"><img :src="agentAvatar()" alt=""></span>
    <p class="svc-caption">深星空智能客服</p>
    <h1 id="support-greeting">你好，需要什么帮助？</h1>
    <p>登录后可挑选商品、查询订单或咨询退换货。</p>
    <div class="svc-links">
      <a class="svc-primary" href="#/login/support">登录后咨询 <s-icon name="next"/></a>
      <a class="svc-secondary" href="#/">返回商城</a>
    </div>
  </section>
  <section v-else class="svc-frame" :class="{ 'is-narrow': collapsed, 'is-open': mobileListOpen }" aria-label="官方客服">
    <button v-if="mobileListOpen" class="svc-mask" tabindex="-1" aria-label="关闭对话列表" @click="closeMobileList"></button>
    <aside id="support-conversation-list" class="svc-side" aria-label="客服对话列表">
      <div class="svc-side-head">
        <h2>我的对话 <small v-if="!loadingConversations && !conversationError">{{ conversations.length }} / {{ conversationLimit }}</small></h2>
        <button class="svc-icon svc-fold" type="button" :aria-expanded="!collapsed" :aria-label="collapsed ? '展开对话列表' : '收起对话列表'" :title="collapsed ? '展开对话列表' : '收起对话列表'" @click="toggleSidebar">
          <s-icon name="sidebar"/>
        </button>
        <button ref="closeList" class="svc-icon svc-mobile" type="button" aria-label="关闭对话列表" @click="closeMobileList"><s-icon name="close"/></button>
      </div>
      <button class="svc-new" type="button" :disabled="creatingConversation || loadingConversations || !!conversationError || conversations.length >= conversationLimit" :title="conversations.length >= conversationLimit ? '已达到 8 个对话上限' : '新建对话'" aria-label="新建客服对话" @click="createConversation">
        <s-icon name="add"/><span>{{ conversations.length >= conversationLimit ? '已达到对话上限' : (creatingConversation ? '正在创建…' : '新建对话') }}</span>
      </button>
      <nav class="svc-list" aria-label="历史对话" @scroll="onConversationsScroll">
        <div v-if="loadingConversations && !conversations.length" class="svc-placeholder" aria-label="加载会话">
          <span v-for="i in 3" :key="i" class="skel"></span>
        </div>
        <button v-for="c in conversations" :key="c.id" type="button" class="svc-thread" :class="{ 'is-active':activeId===c.id }"
          :aria-current="activeId===c.id ? 'page' : undefined" :aria-label="c.name + (c.unread ? '，' + c.unread + ' 条未读' : '')" :title="c.name" @click="selectConversation(c.id)">
          <span class="svc-symbol"><s-icon name="message"/><b v-if="c.unread">{{ c.unread > 99 ? '99+' : c.unread }}</b></span>
          <span class="svc-preview">
            <span><strong>{{ c.name }}</strong><time>{{ formatListTime(c.updatedAt) }}</time></span>
            <small v-if="sendingById[c.id]" class="svc-ink">正在回复…</small>
            <small v-else-if="drafts[c.id]" class="svc-ink">草稿 · {{ drafts[c.id] }}</small>
            <small v-else>{{ c.lastMessage || '开始新的咨询' }}</small>
          </span>
        </button>
        <div v-if="conversationError" class="svc-side-note">无法加载对话</div>
        <div v-else-if="!loadingConversations && !conversations.length" class="svc-side-note">暂无历史对话</div>
      </nav>
      <div class="svc-side-links">
        <a href="#/messages" title="消息中心" aria-label="消息中心"><s-icon name="bell"/><span>消息中心</span></a>
        <button type="button" title="意见反馈" aria-label="意见反馈" @click="S.help='feedback'"><s-icon name="feedback"/><span>意见反馈</span></button>
      </div>
    </aside>
    <section class="svc-dialog" aria-label="与官方客服对话" :inert="mobileListOpen">
      <header class="svc-head">
        <button ref="openList" class="svc-icon svc-mobile" type="button" aria-label="打开对话列表" aria-controls="support-conversation-list" :aria-expanded="mobileListOpen" @click="openMobileList">
          <s-icon name="history"/>
        </button>
        <h1>{{ activeConversation?.name || '官方客服' }}</h1>
        <span class="svc-role">{{ demo ? '离线演示' : 'AI 助手' }}</span>
        <div class="svc-head-actions">
          <button class="svc-icon svc-mobile" type="button" aria-label="新建对话" :disabled="loadingConversations || creatingConversation || !!conversationError || conversations.length >= conversationLimit" @click="createConversation"><s-icon name="add"/></button>
          <button class="svc-icon" type="button" title="刷新聊天记录" aria-label="刷新聊天记录" :disabled="!activeId || messagesLoading || sending" @click="refreshMessages">
            <s-icon name="refresh" :class="{ 'svc-spin': messagesLoading }"/>
          </button>
        </div>
      </header>
      <div v-if="demo" class="svc-demo" role="status">服务暂不可用。这里是本地演示，消息不会发送给客服。</div>
      <div class="svc-body">
        <div ref="chatScroll" class="svc-messages" role="log" aria-live="polite" aria-relevant="additions" aria-label="聊天记录" @scroll="onMessagesScroll">
          <div v-if="messagesLoading || (loadingConversations && !activeId)" class="svc-state"><span class="svc-spin svc-loader"></span>正在同步对话…</div>
          <div v-else-if="conversationError || messagesError" class="svc-state">
            <h2>暂时无法加载对话</h2><p>{{ conversationError || messagesError }}</p>
            <button type="button" class="svc-secondary" @click="conversationError ? loadConversations() : refreshMessages()">重新加载</button>
          </div>
          <div v-else-if="!activeConversation" class="svc-state">
            <h2>还没有对话</h2>
            <button type="button" class="svc-primary" :disabled="creatingConversation" @click="createConversation">新建对话</button>
          </div>
          <div v-else-if="!messages.length" class="svc-welcome">
            <span class="svc-portrait"><img :src="agentAvatar(activeConversation)" alt=""></span>
            <h2>你好，需要什么帮助？</h2>
            <p>选一个问题开始，也可以直接输入。</p>
            <div class="svc-prompts">
              <button v-for="qp in quickPrompts" :key="qp.label" type="button" :title="qp.text" @click="pickPrompt(qp.text)">
                <s-icon :name="qp.icon"/>{{ qp.label }}<s-icon name="next"/>
              </button>
            </div>
          </div>
          <template v-else>
            <button v-if="hasMoreById[activeId]" :disabled="olderLoading" class="svc-more" type="button" @click="loadOlder">{{ olderLoading ? '正在加载…' : '查看更早的消息' }}</button>
            <template v-for="(message, index) in messages" :key="message.id || message.clientMessageId">
              <div v-if="showDay(index)" class="svc-day">{{ dayLabel(message.createdAt) }}</div>
              <article class="svc-message" :class="{ 'is-mine': isUser(message) }" @contextmenu.prevent="openMessageMenu($event, message)">
                <img v-if="!isUser(message)" class="svc-avatar" :src="agentAvatar(activeConversation)" alt="智能客服">
                <div class="svc-content">
                  <div v-if="message.content || message.streaming" class="svc-bubble">
                    <div v-if="message.content" class="sb-rich" v-html="formatBubble(message.content)"></div>
                    <div v-else-if="message.streaming" class="svc-thinking" role="status">
                      <span class="svc-dots" aria-hidden="true"><i></i><i></i><i></i></span>
                      {{ message.streamingStatus || '正在思考…' }}
                    </div>
                  </div>
                  <section v-if="!message.streaming && message.uiAction" class="svc-operation">
                    <p class="svc-badge"><s-icon name="link"/>请在对应页面提交</p>
                    <h3>{{ actionTitle(message.uiAction) }}</h3>
                    <p>{{ actionDesc(message.uiAction) }}</p>
                    <button class="svc-primary" type="button" @click.stop="openUiAction(message.uiAction, message)">{{ actionButton(message.uiAction) }}<s-icon name="next"/></button>
                  </section>
                  <section v-if="!message.streaming && message.approval" class="svc-operation support-approval-card">
                    <p class="svc-badge"><s-icon name="shield"/>请核对后确认</p>
                    <h3>{{ message.approval.title || '确认执行该操作' }}</h3>
                    <p>{{ message.approval.summary }}</p>
                    <div v-if="message.approval.status === 'pending'" class="svc-links">
                      <button class="svc-primary" type="button" :disabled="sending || !!message._approvalSubmitting" @click.stop="resolveApproval(message, 'confirm')">{{ message._approvalSubmitting === 'confirm' ? '提交中…' : '确认执行' }}</button>
                      <button class="svc-secondary" type="button" :disabled="sending || !!message._approvalSubmitting" @click.stop="resolveApproval(message, 'cancel')">{{ message._approvalSubmitting === 'cancel' ? '取消中…' : '取消' }}</button>
                    </div>
                    <p v-else>{{ message.approval.status === 'approved' ? '已确认执行' : '已取消该操作' }}</p>
                  </section>
                  <div v-if="!message.streaming" class="svc-meta">
                    <time :title="formatFullTime(message.createdAt)">{{ formatTime(message.createdAt) }}</time>
                    <template v-if="isUser(message)">
                      <span :class="{'svc-failed': message.status==='FAILED'}">{{ messageStatus(message) }}</span>
                      <button v-if="message.status==='FAILED' || message.status==='AWAITING_REPLY' && !sending" type="button" :disabled="sending" class="svc-ink" @click="retry(message)">{{ message.status==='FAILED' ? '重试' : '查看回复' }}</button>
                    </template>
                    <template v-if="message.content">
                      <button type="button" class="svc-tool" aria-label="复制消息" title="复制消息" @click.stop="copyMessage(message)"><s-icon name="copy"/></button>
                      <button type="button" class="svc-tool" aria-label="引用消息" title="引用消息" @click.stop="quoteMessage(message)"><s-icon name="quote"/></button>
                    </template>
                  </div>
                </div>
              </article>
            </template>
          </template>
        </div>
        <button v-if="showLatest && messages.length" class="svc-latest" type="button" @click="scrollToLatest(true)"><s-icon name="latest"/>最新消息</button>
      </div>
      <form v-if="activeConversation && !messagesError && !conversationError" class="svc-form" @submit.prevent="send">
        <div class="svc-quick" v-if="messages.length" aria-label="快捷咨询">
          <button v-for="qp in quickPrompts" :key="qp.label" type="button" :disabled="sending || messagesLoading" :title="qp.text" @click="pickPrompt(qp.text)">
            <s-icon :name="qp.icon"/>{{ qp.label }}
          </button>
        </div>
        <div v-if="quoteTarget" class="svc-quote">
          <b>引用 {{ quoteTarget.name }}</b>
          <span>{{ shortText(quoteTarget.content, 60) }}</span>
          <button class="svc-icon" type="button" @click.stop="cancelQuote" aria-label="取消引用"><s-icon name="close"/></button>
        </div>
        <div class="svc-compose">
          <textarea ref="composer" v-model="currentDraft" rows="1" maxlength="500" :disabled="messagesLoading" placeholder="输入商品、订单号或想咨询的问题…" aria-label="发送给官方客服的消息" @keydown="onComposerKeydown" @input="resizeComposer"></textarea>
          <span v-if="currentDraft.length >= 380">{{ currentDraft.length }}/500</span>
          <button class="svc-send" type="submit" :disabled="!canSend" :aria-label="sending ? '正在回复' : '发送消息'">
            <span v-if="sending" class="svc-spin svc-loader"></span>
            <s-icon v-else name="send"/>
          </button>
        </div>
        <small>Enter 发送，Shift + Enter 换行</small>
      </form>
    </section>
  </section>
  <div v-if="ctxMenu" class="svc-context" :style="{ left: ctxMenu.x + 'px', top: ctxMenu.y + 'px' }" @click.stop @contextmenu.prevent>
    <button type="button" @click="copyMessage(ctxMenu.message)"><s-icon name="copy"/>复制文本</button>
    <button type="button" @click="quoteMessage(ctxMenu.message)"><s-icon name="quote"/>引用回复</button>
  </div>
</div>`,
};
