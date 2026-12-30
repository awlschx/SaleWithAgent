/* 服务端驱动的页面状态与用例编排。这里不持久化业务数据，也不伪造接口失败后的成功状态。 */
const readSessionToken = () => { try { return sessionStorage.getItem('sg_token') || ''; } catch (e) { return ''; } };
const Store = Vue.reactive({
  cart: [], cartCount: 0, cartSelectedAmount: 0,
  favs: [], orders: [], addrs: [], coupons: [], couponPool: [], flash: [], banners: [],
  /* 首页点击具体秒杀商品的「立即抢购」后，由提交页定位并高亮该活动商品 */
  seckillFocus: null,
  user: null, token: readSessionToken(), authReady: false,
  poolLoading: false, poolError: false,
  catalogTotal: 0, catalogPage: 1, catalogSize: 8, catalogView: [], catalogHasMore: false,
  catalogLoading: false, catalogError: '',
  catalogSort: 'def', catalogAsc: true,
  route: { name: 'home' }, cartOpen: false, co: null, rv: null, help: null, msg: '', q: '', cat: '',
  /* Agent 操作卡片点击后的一次性界面预置（由目标页面消费并清空，不持久化业务数据） */
  uiPreset: null,
  /* 已点击、等待对应业务写操作完成的聊天操作卡片上下文（可同时存在多个，完成后按最近匹配移除） */
  operationCards: [],
  pending: { cart: false, coupon: false, address: false, favorite: false },
});

/* 业务写 API → 操作类型；与 api.js request() 成功后广播的 sg:api-write-success 对应。
   操作完成后移除对应聊天卡片，覆盖全部 UI 交接 action 以及历史遗留卡片。 */
const OPERATION_PATH_RULES = [
  ['POST', /^\/cart\/items$/, 'add_cart_item'],
  ['PUT', /^\/cart\/items\/[^/]+$/, 'update_cart_item'],
  ['DELETE', /^\/cart\/items\/[^/]+$/, 'remove_cart_item'],
  ['PUT', /^\/cart\/selected$/, 'select_all_cart'],
  ['DELETE', /^\/cart\/selected$/, 'remove_selected_cart'],
  ['POST', /^\/cart\/reorder\/[^/]+$/, 'reorder'],
  ['POST', /^\/orders$/, 'create_order'],
  ['POST', /^\/orders\/[^/]+\/cancel$/, 'cancel_order'],
  ['POST', /^\/orders\/[^/]+\/receive$/, 'receive_order'],
  ['POST', /^\/orders\/[^/]+\/pay$/, 'pay_order'],
  ['POST', /^\/orders\/[^/]+\/reviews$/, 'create_review'],
  ['POST', /^\/reviews\/[^/]+\/useful$/, 'review_useful'],
  ['POST', /^\/aftersales$/, 'apply_after_sale'],
  ['POST', /^\/aftersales\/[^/]+\/cancel$/, 'cancel_after_sale'],
  ['POST', /^\/aftersales\/[^/]+\/return-shipment$/, 'submit_after_sale_return'],
  ['POST', /^\/addresses$/, 'create_address'],
  ['PUT', /^\/addresses\/[^/]+\/default$/, 'set_default_address'],
  ['PUT', /^\/addresses\/[^/]+$/, 'update_address'],
  ['DELETE', /^\/addresses\/[^/]+$/, 'delete_address'],
  ['POST', /^\/coupons\/[^/]+\/claim$/, 'claim_coupon'],
  ['POST', /^\/favorites\/shops\/[^/]+\/toggle$/, 'toggle_favorite_shop'],
  ['POST', /^\/favorites\/[^/]+\/toggle$/, 'toggle_favorite'],
  ['POST', /^\/seckill\/activities\/[^/]+\/products\/[^/]+\/orders$/, 'submit_seckill'],
  ['POST', /^\/reports$/, 'submit_report'],
  ['POST', /^\/feedback$/, 'submit_feedback'],
];

const OPERATION_CARD_ACTIONS = {
  create_order: ['cart_checkout', 'buy_now'],
  pay_order: ['order_pay'],
  receive_order: ['order_receive'],
  create_review: ['order_review'],
  apply_after_sale: ['after_sale_apply'],
  cancel_after_sale: ['after_sale_cancel'],
  submit_after_sale_return: ['after_sale_return'],
  create_address: ['address_create'],
  update_address: ['address_edit'],
  delete_address: ['address_delete'],
  set_default_address: ['address_set_default'],
  claim_coupon: ['coupon_claim'],
  toggle_favorite: ['favorite_add', 'favorite_remove'],
  toggle_favorite_shop: ['favorite_shop_remove'],
  add_cart_item: ['cart_add', 'cart_manage'],
  update_cart_item: ['cart_update_quantity', 'cart_set_selected', 'cart_manage'],
  select_all_cart: ['cart_select_all', 'cart_manage'],
  remove_cart_item: ['cart_remove', 'cart_manage'],
  remove_selected_cart: ['cart_delete_selected', 'cart_manage'],
  reorder: ['order_reorder'],
  review_useful: ['review_useful'],
  submit_seckill: ['seckill_join'],
  submit_report: ['help_report'],
  submit_feedback: ['help_feedback'],
};

const detectWriteOperation = (method, path) => {
  const m = String(method || '').toUpperCase();
  const p = String(path || '').split('?')[0];
  for (const [ruleMethod, rulePath, operation] of OPERATION_PATH_RULES) {
    if (ruleMethod === m && rulePath.test(p)) return operation;
  }
  return '';
};

const handleWriteSuccess = (event) => {
  try {
    const cards = Array.isArray(Store.operationCards) ? Store.operationCards : [];
    if (!cards.length) return;
    const detail = event.detail || {};
    const operation = detectWriteOperation(detail.method, detail.path);
    if (!operation) return;
    const allowed = OPERATION_CARD_ACTIONS[operation] || [];
    const now = Date.now();
    for (let i = cards.length - 1; i >= 0; i--) {
      const card = cards[i];
      if (!card) { cards.splice(i, 1); continue; }
      if (now - (card.openedAt || 0) > 2 * 60 * 60 * 1000) { cards.splice(i, 1); continue; }
      if (!allowed.includes(card.action)) continue;
      cards.splice(i, 1);
      if (card.messageId && card.conversationId && !String(card.conversationId).startsWith('demo')) {
        API.retireSupportCard(card.conversationId, card.messageId)
          .catch(e => console.warn('移除操作卡片失败', e));
      }
      try {
        window.dispatchEvent(new CustomEvent('sg:operation-card-removed', { detail: card }));
      } catch (e) { /* 本地视图移除失败仍已请求服务端移除 */ }
      return;
    }
  } catch (e) {
    console.warn('操作卡片收尾失败', e);
  }
};
window.addEventListener('sg:api-write-success', handleWriteSuccess);

/* 清理旧版本遗留在浏览器中的令牌和私有业务数据。 */
const clearLegacyStorage = () => {
  try {
    ['sg_token', 'sg_user', 'sg_cart', 'sg_favs', 'sg_orders', 'sg_addrs', 'sg_coupons']
      .forEach(k => localStorage.removeItem(k));
  } catch (e) {}
};
clearLegacyStorage();

const toast = m => { Store.msg = m; clearTimeout(toast.t); toast.t = setTimeout(() => (Store.msg = ''), 2200); };
const go = h => { location.hash = h; };
const errorMessage = (action, e) => toast(action + '失败：' + (e.message || '请稍后重试'));

let catalogRequest = 0;
const Catalog = {
  // 从已加载的目录打开商品，返回时保留追加的分页和浏览位置。
  position: null,
  remember(id) {
    if (Store.route.name === 'home' && !Store.catalogLoading) {
      this.position = { id: String(id), top: window.scrollY, cat: Store.cat, q: Store.q };
    }
  },
  /* 契约过渡：后端 GET /api/products 暂不支持 q/cat/sort/page 参数，返回完整目录。
     完整数据已在客户端时，关键词/分类/排序属于纯展示层视图变换（不涉及价格、
     权限等业务规则）；后端实现查询参数后，serverPaged 为真，此函数即被绕过。 */
  localView(list) {
    let view = list;
    if (Store.q) view = view.filter(p => p.n.includes(Store.q) || p.c.includes(Store.q));
    if (Store.cat) view = view.filter(p => p.c === Store.cat);
    if (Store.catalogSort === 'sales') view = [...view].sort((a, b) => b.s - a.s);
    if (Store.catalogSort === 'price') view = [...view].sort((a, b) => (a.p - b.p) * (Store.catalogAsc ? 1 : -1));
    return view;
  },
  async load(append = false) {
    if (append && Store.catalogLoading) return;
    const request = ++catalogRequest;
    const page = append ? Store.catalogPage + 1 : 1;
    Store.catalogLoading = true;
    Store.catalogError = '';
    try {
      const result = await API.getProducts({
        page, size: Store.catalogSize, q: Store.q,
        cat: Store.cat,
        sort: Store.catalogSort,
        order: Store.catalogSort === 'sales' ? 'desc' : Store.catalogSort === 'price' ? (Store.catalogAsc ? 'asc' : 'desc') : '',
      });
      if (request !== catalogRequest) return;
      if (result.serverPaged) {
        applyProducts(append ? [...PRODUCTS, ...result.items] : result.items);
        /* 加载更多要把新一页接在后面，直接覆盖会导致第一页消失、按钮永远不消失 */
        Store.catalogView = append ? [...Store.catalogView, ...result.items] : result.items;
        Store.catalogTotal = result.total;
        Store.catalogPage = result.page;
        Store.catalogHasMore = result.hasMore;
      } else {
        applyProducts(result.items);
        Store.catalogView = this.localView(PRODUCTS);
        Store.catalogTotal = Store.catalogView.length;
        Store.catalogPage = 1;
        Store.catalogHasMore = false;
      }
    } catch (e) {
      if (request !== catalogRequest) return;
      if (!append) { applyProducts([]); Store.catalogView = []; Store.catalogTotal = 0; Store.catalogHasMore = false; }
      Store.catalogError = e.message || '商品加载失败';
    } finally {
      if (request === catalogRequest) Store.catalogLoading = false;
    }
  },
  loadMore() {
    return this.load(true);
  },
  async loadFlash() {
    try {
      const result = await API.getFlashProducts({ page: 1, size: 5 });
      Store.flash = result.items;
    } catch (e) {
      Store.flash = [];
    }
  },
  /* 轮播配置：接口失败保持空数组，由视图回退到内置 SLIDES，首页顶部不会空 */
  async loadBanners() {
    // /api/banners 要求用户身份。访客展示本地主题，并忽略切换身份前的响应。
    const token = Store.token;
    if (!token) { Store.banners = []; return; }
    try {
      const banners = await API.getBanners();
      if (token === Store.token) Store.banners = banners;
    } catch (e) {
      if (token !== Store.token) return;
      /* 回退会掩盖错误，这里必须留下痕迹，否则"接口没生效"看起来像"样式问题" */
      console.warn('[banners] 加载失败，已回退到内置 SLIDES：', e.message);
      Store.banners = [];
    }
  },
};

const Cart = {
  count: () => Store.cartCount,
  sel: () => Store.cart.filter(i => i.on),
  apply(cart) {
    Store.cart = (cart?.items || []).map(i => ({ ...i }));
    Store.cartCount = cart?.totalQuantity || 0;
    Store.cartSelectedAmount = cart?.selectedAmount || 0;
  },
  /* 下单成功后本地先移除已下单商品：清购物车已改为异步消费者，服务端可能还没删完；
     不立即 Cart.load()，避免把旧数据又拉回来。下次进入购物车会从服务端刷新。 */
  removeLocal(items) {
    const keys = new Set((items || []).map(i => i.id + '|' + i.spec));
    Store.cart = Store.cart.filter(i => !keys.has(i.k));
    Store.cartCount = Store.cart.reduce((n, i) => n + i.qty, 0);
    Store.cartSelectedAmount = Store.cart.filter(i => i.on)
      .reduce((s, i) => s + (i.price || 0) * i.qty, 0);
  },
  async load() {
    if (!Store.user) { this.apply(null); return; }
    this.apply(await API.getCart());
  },
  async add(id, qty, spec) {
    if (!Auth.require()) return false;
    /* 契约过渡：ProductsVO 暂无 specs 字段时以中性标签提交，
       后端提供真实规格列表后（mapProduct 已支持 p.specs）自动替换。 */
    return this._write(() => API.addCartItem({ productId: id, spec: spec || '默认', quantity: qty, selected: true }), '已加入购物车');
  },
  async update(item, patch) {
    if (!item?.rid || Store.pending.cart) return false;
    return this._write(() => API.updateCartItem(item.rid, {
      quantity: patch.quantity ?? item.qty, selected: patch.selected ?? item.on,
    }));
  },
  async remove(item) {
    if (!item?.rid) return false;
    return this._write(() => API.removeCartItem(item.rid), '商品已移出购物车');
  },
  async selectAll(on) {
    if (!Store.cart.length) return false;
    return this._write(() => API.selectAllCart(on));
  },
  async deleteSelected() {
    if (!Store.cart.some(i => i.on)) return false;
    return this._write(() => API.removeSelectedCart(), '选中商品已删除');
  },
  async _write(operation, success) {
    if (Store.pending.cart) return false;
    Store.pending.cart = true;
    try {
      this.apply(await operation());
      if (success) toast(success);
      return true;
    } catch (e) {
      errorMessage('购物车操作', e);
      return false;
    } finally {
      Store.pending.cart = false;
    }
  },
};

const Coupons = {
  owned: c => Store.coupons.some(x => String(x.cid) === String(c.id) && !x.used && x.exp > Date.now()),
  async loadAvailable() {
    if (Store.poolLoading) return;
    Store.poolLoading = true;
    Store.poolError = false;
    try { Store.couponPool = await API.getAvailableCoupons(); }
    catch (e) { Store.couponPool = []; Store.poolError = true; }
    finally { Store.poolLoading = false; }
  },
  async loadMine() {
    if (!Store.user) { Store.coupons = []; return; }
    Store.coupons = await API.getMyCoupons('all');
  },
  async claim(c) {
    if (!Auth.require() || Store.pending.coupon) return false;
    Store.pending.coupon = true;
    try {
      const coupon = await API.claimCoupon(c.id);
      Store.coupons.push(coupon);
      toast('领取成功，已放入我的优惠券');
      return true;
    } catch (e) {
      errorMessage('领取优惠券', e);
      return false;
    } finally {
      Store.pending.coupon = false;
    }
  },
};

const Addr = {
  async load() {
    if (!Store.user) { Store.addrs = []; return; }
    Store.addrs = await API.getAddresses();
  },
  async save(a) {
    if (Store.pending.address) return null;
    Store.pending.address = true;
    try {
      const saved = a.id ? await API.updateAddress(a.id, a) : await API.createAddress(a);
      await this.load();
      return saved.id;
    } catch (e) {
      errorMessage('保存地址', e);
      return null;
    } finally {
      Store.pending.address = false;
    }
  },
  async del(id) {
    if (Store.pending.address) return;
    Store.pending.address = true;
    try { await API.deleteAddress(id); await this.load(); toast('地址已删除'); }
    catch (e) { errorMessage('删除地址', e); }
    finally { Store.pending.address = false; }
  },
  async setDefault(id) {
    if (Store.pending.address) return;
    Store.pending.address = true;
    try { Store.addrs = await API.setDefaultAddress(id); toast('默认地址已更新'); }
    catch (e) { errorMessage('设置默认地址', e); }
    finally { Store.pending.address = false; }
  },
};

const Orders = {
  async load() {
    if (!Store.user) { Store.orders = []; return; }
    Store.orders = await API.getOrders('全部');
  },
  async create(payload, key) {
    const order = await API.createOrder(payload, key);
    if (!Store.orders.some(x => x.no === order.no)) Store.orders.unshift(order);
    return order;
  },
  /* 预结算：只算金额，不落库；和下单共用同一份 payload */
  async preview(payload) {
    return API.previewOrder(payload);
  },
  async cancel(o) {
    const updated = await API.cancelOrder(o.no);
    await Promise.allSettled([this.load(), Coupons.loadMine()]);
    return updated;
  },
  async receive(o) {
    const updated = await API.receiveOrder(o.no);
    await this.load();
    return updated;
  },
  /* 秒杀模拟支付：成功/已支付都会刷新订单列表；LATE_PAYMENT_REFUND 由调用方提示
     支付已经成功时，列表刷新失败不能反向显示为支付失败 */
  async pay(o) {
    const result = await API.payOrder(o.no);
    await this.load().catch(() => {});
    return result;
  },
  async reorder(o) {
    const cart = await API.reorder(o.no);
    Cart.apply(cart);
    return cart;
  },
};

const Fav = {
  async load() {
    if (!Store.user) { Store.favs = []; return; }
    Store.favs = await API.getFavorites();
  },
  async toggle(id) {
    if (!Auth.require() || Store.pending.favorite) return;
    Store.pending.favorite = true;
    try {
      const on = await API.toggleFavorite(id);
      const index = Store.favs.findIndex(x => String(x) === String(id));
      if (on && index < 0) Store.favs.push(id);
      if (!on && index >= 0) Store.favs.splice(index, 1);
    } catch (e) {
      errorMessage('收藏操作', e);
    } finally {
      Store.pending.favorite = false;
    }
  },
};

const Auth = {
  require(target = '') {
    if (Store.user) return true;
    toast(Store.token && !Store.authReady ? '正在校验登录状态' : '请先登录');
    if (Store.authReady || !Store.token) {
      const item = Store.route.name === 'detail' && /^[1-9]\d*$/.test(Store.route.id) ? '/item/' + Store.route.id : '';
      const next = /^#\/(seckill|favorites\/(goods|shops)|me\/(orders|aftersales|address|coupons))$/.test(target) ? target.slice(1) : item;
      go('#/login' + next);
    }
    return false;
  },
  go(h) { if (this.require(h)) go(h); },
  apply(data, phone) {
    const d = data || {};
    const token = d.token || d.accessToken || Store.token;
    const u = d.user || d.login || d;
    if (!token || (u.id ?? u.userId) == null) throw new Error('认证响应缺少 token 或用户信息');
    Store.token = token;
    Store.user = {
      id: u.id ?? u.userId,
      phone: u.phone ?? phone ?? '',
      nickname: u.nickname ?? u.nickName ?? u.username ?? '',
    };
    try { sessionStorage.setItem('sg_token', token); } catch (e) {}
  },
  async login(phone, password) {
    const data = await API.login(phone, password);
    this.apply(data, phone);
    await this.reload();
    return data;
  },
  /* 管理员独立登录：与用户 sg_token 分开存储，避免用户/管理员 token 混用 */
  async adminLogin(username, password) {
    const data = await API.adminLogin(username, password);
    const token = data && data.token;
    if (!token) throw new Error('管理员登录响应缺少 token');
    try {
      sessionStorage.setItem('sg_admin_jwt', token);
      sessionStorage.setItem('sg_admin_info', JSON.stringify({
        id: data.id, username: data.username, nickname: data.nickname, role: data.role,
      }));
    } catch (e) {}
    return data;
  },
  async register(phone, password, nickname) {
    /* 注册只创建账号；即使接口返回 token，也不在这里写入登录态。 */
    return API.register(phone, password, nickname);
  },
  clearPrivateState() {
    Store.user = null;
    Store.token = '';
    Store.cartOpen = false;
    Store.co = null;
    Store.rv = null;
    Store.uiPreset = null;
    Store.operationCards = [];
    Cart.apply(null);
    Store.favs = [];
    Store.orders = [];
    Store.addrs = [];
    Store.coupons = [];
    try {
      sessionStorage.removeItem('sg_token');
      sessionStorage.removeItem('sg_seckill_attempt');
    } catch (e) {}
    clearLegacyStorage();
  },
  onUnauthorized() {
    if (!Store.user && !Store.token) return;
    this.clearPrivateState();
    Store.authReady = true;
    toast('登录状态已失效，请重新登录');
    go('#/login');
  },
  async reload() {
    const token = Store.token;
    const user = Store.user;
    this.clearPrivateState();
    Store.token = token;
    Store.user = user;
    try { sessionStorage.setItem('sg_token', token); } catch (e) {}
    await Promise.allSettled([Cart.load(), Addr.load(), Coupons.loadMine(), Orders.load(), Fav.load()]);
  },
  async logout() {
    try { await API.logout(); } catch (e) {}
    finally {
      this.clearPrivateState();
      go('#/');
      toast('已退出登录');
    }
  },
};

const bootstrap = async () => {
  const availableCoupons = Coupons.loadAvailable();
  if (Store.token) {
    try {
      const me = await API.getMe();
      Auth.apply({ token: Store.token, user: me?.user || me?.login || me });
    } catch (e) {
      Auth.clearPrivateState();
    }
  }
  Store.authReady = true;
  const tasks = [availableCoupons];
  if (Store.user) tasks.push(Cart.load(), Addr.load(), Coupons.loadMine(), Orders.load(), Fav.load());
  await Promise.allSettled(tasks);
};
