const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const now = Date.now();
const ctx = vm.createContext({
  Comps: {}, AbortController, setTimeout, clearTimeout,
  fetch: async () => Response.json({ code: 200, data: [false, true].map(admissionEnabled => ({
    id: 1, status: 1, startAt: now - 1000, endAt: now + 60000, admissionEnabled,
    products: [{ productId: 2, poolStock: 3 }],
  })) }),
});
for (const file of ['api.js', 'components/HomeView.js', 'components/SeckillView.js']) {
  const source = fs.readFileSync(path.join(__dirname, '../../src/main/resources/static/js', file), 'utf8');
  vm.runInContext(source, ctx);
}
(async () => {
  const activities = await vm.runInContext('API.getSeckillActivities()', ctx);
  const home = { now, ...ctx.Comps.HomeView.methods, seckillActivities: activities };
  const page = { now, ...ctx.Comps.SeckillView.methods };
  const products = ctx.Comps.HomeView.computed.seckillProducts.call(home);
  for (const [i, enabled] of [false, true].entries()) {
    const a = activities[i], p = a.products[0];
    assert.equal(home.canSkBuy(products[i]), enabled);
    assert.equal(page.canSubmit(a, p), enabled);
    assert.equal(home.skButtonText(products[i]), enabled ? '立即抢购' : '暂未开放');
    assert.equal(page.productBtnText(a, p), enabled ? '立即抢购' : '暂未开放');
  }
  console.log('OK 秒杀受理状态贯穿接口、首页和活动页');
})().catch(error => { console.error(error); process.exitCode = 1; });
