/* Hash 路由只负责页面导航；前端守卫不是安全边界，接口仍必须由后端鉴权。 */
const parseRoute = () => {
  const [a, rawId, rawSub] = location.hash.slice(2).split('/');
  if ((a === 'me' || a === 'seckill' || a === 'favorites') && !Store.user && (Store.authReady || !Store.token)) {
    Auth.go(location.hash);
    return;
  }
  let id = rawId;
  let orderNo = '';
  try { id = decodeURIComponent(rawId); } catch (e) {}
  try { orderNo = rawSub ? decodeURIComponent(rawSub) : ''; } catch (e) { orderNo = rawSub || ''; }
  const previous = Store.route;
  const position = Catalog.position;
  if (a !== 'item' && !(previous.name === 'detail' && !a && previous.id === position?.id)) {
    Catalog.position = null;
  }
  Store.route = a === 'login' ? { name: 'login' }
    : a === 'support' ? { name: 'support' }
    : a === 'messages' ? { name: 'messages' }
    : a === 'favorites' ? { name: 'favorites', tab: ['goods', 'shops'].includes(rawId) ? rawId : 'goods' }
    : a === 'item' && id ? { name: 'detail', id }
    : a === 'seckill' ? { name: 'seckill' }
    : a === 'me' ? { name: 'me', tab: ['orders', 'address', 'coupons', 'aftersales'].includes(rawId) ? rawId : 'orders',
      ...(rawId === 'orders' && orderNo ? { orderNo } : {}) }
    : { name: 'home' };
  scrollTo(0, 0);
};
addEventListener('hashchange', parseRoute);
parseRoute();
