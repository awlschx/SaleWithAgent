/* 纯 Node 回归：实际分类、目录请求乱序、加载更多、排序与轮播。 */
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const root = path.resolve(__dirname, '../../src/main/resources/static');
const requests = [];
let categoryRows = [
  { name: '手机', desc: '182 件商品' },
  { name: '耳机', desc: '99 件商品' },
  { name: '台灯', desc: '36 件商品' },
  { name: '运动鞋', desc: '82 件商品' },
];
const ok = data => Response.json({ code: 200, data });
const ctx = vm.createContext({
  Vue: { reactive: value => value },
  window: { addEventListener() {} },
  AbortController, URLSearchParams, setTimeout, clearTimeout,
  fetch: async input => {
    const url = new URL(input, 'http://store.test');
    if (url.pathname === '/api/categories') return ok(categoryRows);
    if (url.pathname === '/api/banners') return ok([{ id: 1, linkType: 'category', linkTarget: '数码' }]);
    assert.equal(url.pathname, '/api/products');
    return new Promise((resolve, reject) => requests.push({
      params: Object.fromEntries(url.searchParams),
      resolve: data => resolve(ok(data)),
      reject,
    }));
  },
});
for (const file of ['utils.js', 'api.js', 'data.js', 'store.js', 'components/HomeView.js', 'components/Thumb.js']) {
  vm.runInContext(fs.readFileSync(path.join(root, 'js', file), 'utf8'), ctx, { filename: file });
}
const { Store, Catalog, Comps, SLIDES, productArt } = vm.runInContext('({ Store, Catalog, Comps, SLIDES, productArt })', ctx);
const page = (id, n = 1) => ({ items: [{ id }], page: n, total: 2, hasMore: n === 1 });

(async () => {
  const home = { ...Comps.HomeView.data(), ...Comps.HomeView.methods, $nextTick() {} };
  await home.loadCategories();
  assert.equal(home.categories.map(c => c.name).join(','), '手机,耳机,台灯,运动鞋');
  home.pick(home.categories[0].name);
  const first = Catalog.load();
  home.openBanner({ lt: 'CATEGORY', lv: '数码' });
  const second = Catalog.load();
  assert.equal(requests[0].params.cat, '手机');
  assert.equal(requests[1].params.cat, '耳机');
  requests[1].resolve(page(5));
  await second;
  requests[0].resolve(page(1));
  await first;
  assert.equal(Store.catalogView[0].id, 5);

  const more = Catalog.loadMore();
  await Catalog.loadMore();
  assert.equal(requests.length, 3);
  assert.equal(requests[2].params.cat, '耳机');
  assert.equal(requests[2].params.page, '2');
  requests[2].resolve(page(6, 2));
  await more;
  assert.equal(Store.catalogView.map(p => p.id).join(','), '5,6');
  assert.equal(Store.catalogHasMore, false);

  const sort = Comps.HomeView.methods.setSort;
  sort('sales');
  assert.equal(requests[3].params.order, 'desc');
  sort('price');
  assert.equal(requests[4].params.order, 'asc');
  sort('price');
  assert.equal(requests[5].params.order, 'desc');
  requests[3].reject(new Error('stale'));
  requests[4].resolve(page(7));
  await new Promise(setImmediate);
  assert.equal(Store.catalogLoading, true);
  assert.equal(Store.catalogError, '');
  requests[5].resolve(page(8));
  await new Promise(setImmediate);
  assert.equal(Store.catalogView[0].id, 8);
  assert.equal(Store.catalogLoading, false);

  home.openBanner({ lt: 'CATEGORY', lv: '已下架分类' });
  assert.equal(home.categoryPickerOpen, true);
  assert.equal(Store.cat, '耳机');
  home.clearFilters();
  const all = Catalog.load();
  assert.equal(requests[6].params.cat, undefined);
  requests[6].resolve(page(1));
  await all;

  categoryRows = null;
  await home.loadCategories();
  assert.equal(home.categoriesFailed, true);
  categoryRows = [{ name: '数码' }, { name: '耳机' }];
  await home.loadCategories();
  assert.equal(home.categoriesFailed, false);
  assert.equal(home.bannerCategory('数码'), '数码');

  await Catalog.loadBanners();
  assert.equal(Store.banners.length, 0);
  Store.token = 'test';
  await Catalog.loadBanners();
  assert.equal(Store.banners.length, 1);
  for (const file of [...SLIDES.map(s => s.art), ...productArt.map(([, key]) => 'catalog/' + key)]) {
    assert.ok(fs.existsSync(path.join(root, 'img', file + '.webp')), file);
  }
  assert.equal(Comps.Thumb.computed.art.call({ photo: 'uploaded.jpg', p: { n: '耳机' } }), '');
  console.log('OK 商品分类、目录、分页、排序、轮播与示意图');
})().catch(error => { console.error(error); process.exitCode = 1; });
