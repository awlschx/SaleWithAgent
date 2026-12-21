/* 管理员控制台 API 客户端：使用独立管理员账号签发的 typ=ADMIN JWT。 */
(function () {
  const ADMIN_JWT_KEY = 'sg_admin_jwt';
  const ADMIN_INFO_KEY = 'sg_admin_info';

  const getAdminJwt = () => { try { return sessionStorage.getItem(ADMIN_JWT_KEY) || ''; } catch (e) { return ''; } };
  const setAdminJwt = token => { try { sessionStorage.setItem(ADMIN_JWT_KEY, token || ''); } catch (e) {} };
  const getAdminInfo = () => {
    try {
      const raw = sessionStorage.getItem(ADMIN_INFO_KEY);
      return raw ? JSON.parse(raw) : null;
    } catch (e) { return null; }
  };
  const setAdminInfo = info => {
    try {
      if (info) sessionStorage.setItem(ADMIN_INFO_KEY, JSON.stringify(info));
      else sessionStorage.removeItem(ADMIN_INFO_KEY);
    } catch (e) {}
  };
  const clearAdminSession = () => {
    try {
      sessionStorage.removeItem(ADMIN_JWT_KEY);
      sessionStorage.removeItem(ADMIN_INFO_KEY);
      sessionStorage.removeItem('sg_admin_token');
    } catch (e) {}
  };

  const qs = params => {
    const search = new URLSearchParams();
    Object.entries(params || {}).forEach(([key, value]) => {
      if (value !== undefined && value !== null && value !== '') search.append(key, value);
    });
    const text = search.toString();
    return text ? '?' + text : '';
  };

  const parseError = (body, status) => {
    if (body && typeof body === 'object') {
      if (body.message) return body.message;
      if (body.msg) return body.msg;
      if (body.error) return body.error;
    }
    return '请求失败（HTTP ' + status + '）';
  };

  async function perform(path, options = {}, requireAdmin = true) {
    const jwt = getAdminJwt();
    if (requireAdmin && !jwt) throw new Error('请先使用管理员账号登录');
    const headers = {
      Accept: 'application/json',
      ...(jwt ? { Authorization: 'Bearer ' + jwt } : {}),
      ...(options.headers || {}),
    };
    if (options.body !== undefined) headers['Content-Type'] = 'application/json';
    const res = await fetch('/api' + path, {
      method: options.method || 'GET',
      headers,
      body: options.body !== undefined ? JSON.stringify(options.body) : undefined,
      credentials: 'same-origin',
    });
    const text = await res.text();
    let body = null;
    if (text) {
      try { body = JSON.parse(text); } catch (e) { body = text; }
    }
    if (!res.ok) {
      const message = res.status === 401
        ? '管理员登录状态已失效或没有管理权限，请重新登录'
        : parseError(body, res.status);
      const error = new Error(message);
      error.status = res.status;
      throw error;
    }
    if (body && typeof body === 'object' && 'code' in body) {
      if (body.code !== 200 && body.code !== 0) {
        const error = new Error(parseError(body, res.status));
        error.code = body.code;
        throw error;
      }
      return body.data;
    }
    return body;
  }

  const request = (path, options = {}) => perform(path, options, true);

  async function login(username, password) {
    const data = await perform('/auth/admin/login', {
      method: 'POST', body: { username, password },
    }, false);
    if (!data || !data.token) throw new Error('管理员登录响应缺少 token');
    setAdminJwt(data.token);
    setAdminInfo({ id: data.id, username: data.username, nickname: data.nickname, role: data.role });
    return data;
  }

  async function me() {
    const data = await request('/admin/auth/me');
    setAdminInfo(data);
    return data;
  }

  async function logout() {
    try {
      await request('/admin/auth/logout', { method: 'POST' });
    } finally {
      clearAdminSession();
    }
  }

  const newRequestId = () => globalThis.crypto?.randomUUID?.()
    || 'admin-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 10);

  window.AdminAPI = {
    getAdminJwt,
    setAdminJwt,
    getAdminInfo,
    setAdminInfo,
    clearAdminSession,
    login,
    me,
    logout,
    newRequestId,
    overview: () => request('/admin/seckill/monitor/overview'),
    activities: params => request('/admin/seckill/activities' + qs(params)),
    activity: id => request('/admin/seckill/activities/' + encodeURIComponent(id)),
    products: params => request('/products' + qs(params)),
    createActivity: payload => request('/admin/seckill/activities', { method: 'POST', body: payload }),
    freezeActivity: (id, requestId) => request(
      '/admin/seckill/activities/' + encodeURIComponent(id) + '/freeze',
      { method: 'POST', body: { requestId } }),
    unfreezeActivity: (id, requestId) => request(
      '/admin/seckill/activities/' + encodeURIComponent(id) + '/unfreeze',
      { method: 'POST', body: { requestId } }),
    adjustStock: (activityId, productId, payload) => request(
      '/admin/seckill/activities/' + encodeURIComponent(activityId)
      + '/products/' + encodeURIComponent(productId) + '/stock/adjust',
      { method: 'POST', body: payload }),
    reconcile: activityId => request(
      '/admin/seckill/reconcile/activities/' + encodeURIComponent(activityId), { method: 'POST' }),
    diffs: (status = 'OPEN', limit = 100) => request('/admin/seckill/reconcile/diffs' + qs({ status, limit })),
    resolveDiff: (diffId, payload) => request(
      '/admin/seckill/reconcile/diffs/' + encodeURIComponent(diffId) + '/resolve',
      { method: 'POST', body: payload }),
    afterSales: params => request('/admin/aftersales' + qs(params)),
    afterSale: ticketNo => request('/admin/aftersales/' + encodeURIComponent(ticketNo)),
    approveAfterSale: (ticketNo, payload) => request(
      '/admin/aftersales/' + encodeURIComponent(ticketNo) + '/approve', { method: 'POST', body: payload || {} }),
    rejectAfterSale: (ticketNo, payload) => request(
      '/admin/aftersales/' + encodeURIComponent(ticketNo) + '/reject', { method: 'POST', body: payload || {} }),
    confirmAfterSaleReturn: (ticketNo, payload) => request(
      '/admin/aftersales/' + encodeURIComponent(ticketNo) + '/confirm-return', { method: 'POST', body: payload || {} }),
  };

  window.AdminUtil = {
    fmtTime(value) {
      if (value == null || value === '') return '-';
      const d = new Date(value);
      if (Number.isNaN(d.getTime())) return String(value);
      const pad = n => String(n).padStart(2, '0');
      return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate())
        + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());
    },
    toApiDateTime(value) {
      if (!value) return null;
      return value.length === 16 ? value + ':00' : value;
    },
    jsonPretty(value) {
      if (value == null || value === '') return '-';
      try {
        const parsed = typeof value === 'string' ? JSON.parse(value) : value;
        return JSON.stringify(parsed, null, 2);
      } catch (e) {
        return String(value);
      }
    },
    numberOrNull(value) {
      if (value === '' || value == null) return null;
      const n = Number(value);
      return Number.isFinite(n) ? n : null;
    },
  };
})();
