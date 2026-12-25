/* 深星空 · 视觉方向提案 —— 工具逻辑（方案切换、首页预览、控件状态、同框对比、规范） */
(() => {
"use strict";
const $ = (s, r = document) => r.querySelector(s);
const $$ = (s, r = document) => [...r.querySelectorAll(s)];
const has = (st, k) => st.split(/\s+/).includes(k);
const disAttr = st => has(st, 'is-dis') ? ' disabled' : '';
const IC = (n, cls = 'ic') => `<svg class="${cls}" aria-hidden="true"><use href="#i-${n}"/></svg>`;
const sold = n => n >= 10000 ? (n / 10000).toFixed(1).replace('.0', '') + '万' : String(n);

/* ---------- 演示数据：沿用项目内置的示例商品、分类、轮播与优惠券 ---------- */
const CATS = [['全部', '所有商品'], ['服饰', '服装与配饰'], ['数码', '数码与配件'], ['家居', '家居用品'], ['美妆', '个护与美妆'], ['食品', '食品与饮品'], ['运动', '运动与健身']];
const SLIDES = [
  { t: '服饰精选', d: '浏览服饰分类商品', b: '去选购', sc: '#ff5000', g: '服' },
  { t: '数码精选', d: '浏览数码分类商品', b: '看数码', sc: '#35506b', g: '数' },
  { t: '食品精选', d: '浏览食品分类商品', b: '去选购', sc: '#5b6b34', g: '食' },
];
const PRODUCTS = [
  { id: 1, n: '纯棉宽松短袖T恤 男女同款', c: '服饰', p: 59, o: 99, s: 12800, h: 20, t: ['包邮'] },
  { id: 2, n: '防风连帽冲锋衣 秋冬加厚', c: '服饰', p: 259, o: 459, s: 5600, h: 210, t: ['包邮', '次日达'] },
  { id: 3, n: '无线蓝牙耳机 主动降噪', c: '数码', p: 169, o: 299, s: 23400, h: 215, t: ['包邮'] },
  { id: 4, n: '65W 氮化镓快充套装', c: '数码', p: 79, o: 129, s: 18900, h: 200, t: [] },
  { id: 5, n: '机械键盘 87键热插拔', c: '数码', p: 229, o: 329, s: 7300, h: 250, t: ['包邮'] },
  { id: 6, n: '智能手环 心率血氧监测', c: '数码', p: 129, o: 199, s: 9800, h: 160, t: [] },
  { id: 7, n: '全棉四件套 亲肤磨毛', c: '家居', p: 189, o: 359, s: 6100, h: 35, t: ['包邮', '次日达'] },
  { id: 8, n: '北欧风落地台灯', c: '家居', p: 119, o: 189, s: 3200, h: 45, t: ['包邮'] },
  { id: 9, n: '304 不锈钢保温杯 500ml', c: '家居', p: 49, o: 89, s: 31000, h: 190, t: [] },
  { id: 10, n: '氨基酸洁面乳 温和清洁', c: '美妆', p: 39, o: 69, s: 42000, h: 340, t: ['包邮'] },
  { id: 11, n: '保湿面霜 修护屏障', c: '美妆', p: 129, o: 219, s: 8800, h: 10, t: [] },
  { id: 12, n: '每日坚果礼盒 30 包装', c: '食品', p: 69, o: 109, s: 52000, h: 30, t: ['包邮'] },
  { id: 13, n: '云南小粒咖啡豆 454g', c: '食品', p: 59, o: 88, s: 15600, h: 25, t: [] },
  { id: 14, n: '轻量缓震跑鞋', c: '运动', p: 299, o: 499, s: 11200, h: 150, t: ['包邮'] },
  { id: 15, n: '加厚防滑瑜伽垫', c: '运动', p: 59, o: 99, s: 20500, h: 120, t: [] },
  { id: 16, n: '可调节哑铃 一对', c: '运动', p: 169, o: 259, s: 4300, h: 0, t: [] },
];
const COUPONS = [
  { t: '新人专享券', min: 99, off: 10 }, { t: '满减券', min: 199, off: 25 },
  { t: '大额满减券', min: 399, off: 60 }, { t: '数码品类券', min: 150, off: 20, cat: '数码' },
];
const byId = id => PRODUCTS.find(p => p.id === id);
const FLASH = [3, 9, 1, 2].map(id => { const p = byId(id); return { ...p, f: Math.round(p.p * .8), pct: 35 + (id * 13) % 60 }; });
const countOf = c => c === '全部' ? PRODUCTS.length : PRODUCTS.filter(p => p.c === c).length;

/* ---------- 状态名 ---------- */
const STATE = { '': '默认', 'is-hover': '悬停', 'is-active': '点击', 'is-focus': '焦点', 'is-dis': '禁用', 'is-load': '加载中', 'is-on': '选中', 'is-err': '错误', 'is-dead': '已失效' };

/* ---------- 通用控件：四套方案共用同一份结构，样式由各自的 CSS 决定 ---------- */
const G = {
  btn: (k, l, st = '', i = '') => `<button type="button" class="btn ${k} ${st}"${disAttr(st)}>${i ? IC(i) : ''}<span>${has(st, 'is-load') ? '处理中…' : l}</span></button>`,
  inp: (st = '', o = {}) => `<label class="inp ${st}">${o.ico ? IC(o.ico) : ''}<input type="text" placeholder="${o.ph || '收货人姓名'}"${has(st, 'is-focus') || has(st, 'is-err') ? ' value="王小明"' : ''}${disAttr(st)}></label>${has(st, 'is-err') ? '<em class="msg">请填写收货人姓名</em>' : ''}`,
  search: (st = '') => `<label class="inp search ${st}">${IC('search')}<input type="search" placeholder="搜索商品，试试“耳机”"${disAttr(st)}><button type="button" class="btn pri sm"${disAttr(st)}>搜索</button></label>`,
  sel: (st = '') => `<label class="inp sel ${st}"><select${disAttr(st)}><option>上海市 上海市 浦东新区</option><option>北京市 北京市 朝阳区</option></select>${IC('down', 'ic ev')}</label>`,
  ta: (st = '') => `<label class="inp ta ${st}"><textarea rows="3" placeholder="订单备注（选填）"${disAttr(st)}>${has(st, 'is-focus') ? '请工作日送货' : ''}</textarea></label>`,
  chip: (l, st = '') => `<button type="button" class="chip ${st}"${disAttr(st)}>${l}</button>`,
  opt: (l, st = '') => `<button type="button" class="chip opt ${st}"${disAttr(st)}>${l}</button>`,
  cks: (st = '', k = 0) => { const on = has(st, 'is-on'), n = 'rd' + k; return `<div class="cks"><label class="ck ${st}"><input type="checkbox"${on ? ' checked' : ''}${disAttr(st)}><i></i><span>设为默认地址</span></label><label class="ck ${st}"><input type="radio" name="${n}"${on ? ' checked' : ''}${disAttr(st)}><i class="rd"></i><span>在线支付</span></label></div>`; },
  stp: (st = '') => `<div class="stp ${st}"><button type="button" aria-label="减少"${disAttr(st)}>−</button><span class="num">1</span><button type="button" class="${has(st, 'is-hover') ? 'is-hover' : ''}" aria-label="增加"${disAttr(st)}>+</button></div>`,
  tabs: (st = '') => { const h = has(st, 'is-hover'), o = has(st, 'is-on'); return `<div class="tabs ${st}"><a href="#" class="${o ? '' : 'is-on'}">综合</a><a href="#" class="${h ? 'is-hover' : o ? 'is-on' : ''}">销量</a><a href="#">价格</a></div>`; },
};

const product = (p, st = '', o = {}) => {
  if (has(st, 'is-load')) return `<article class="card is-load"><div class="sk sq"></div><i class="sk w70"></i><i class="sk w45"></i></article>`;
  const dead = has(st, 'is-dis');
  const price = `<small>¥</small><b>${p.p}</b><s>¥${p.o}</s><span class="sd num">已售 ${sold(p.s)}</span>`;
  return `<article class="card ${st}">
    <div class="ph" style="--h:${p.h}"><b>${p.c[0]}</b><i>1:1</i>${dead ? '<span class="soldout">已售罄</span>' : ''}</div>
    <button type="button" class="btn ico fav${has(st, 'is-on') ? ' is-on' : ''}" data-act="fav" aria-label="收藏">${IC('heart')}</button>
    <h3 class="nm">${p.n}</h3>
    ${p.t.length ? `<div class="tg">${p.t.map(t => `<span class="tag">${t}</span>`).join('')}</div>` : ''}
    ${o.rail ? `<div class="rail"><div class="pr">${price}</div></div>` : `<div class="pr">${price}</div>`}
    <button type="button" class="btn ${o.add || 'sec'} add" data-act="add"${dead ? ' disabled' : ''}>加入购物车</button>
  </article>`;
};
const coupon = (c, st = '') => {
  const owned = has(st, 'is-dis'), dead = has(st, 'is-dead');
  return `<div class="cpn ${st}"><div class="cp-l"><b>¥${c.off}</b><small>满${c.min}可用</small></div><div class="cp-m"><b>${c.t}</b><span>${c.cat ? c.cat + '类商品' : '全场通用'}</span></div><button type="button" class="btn pri claim"${owned || dead ? ' disabled' : ''}>${dead ? '已过期' : owned ? '已领取' : '立即领取'}</button></div>`;
};
const flash = (f, st = '') => `<div class="fl ${st}"><div class="ph" style="--h:${f.h}"><b>${f.c[0]}</b><span class="tag red">限时</span></div><div class="nm">${f.n}</div><div class="pr"><small>¥</small><b>${f.f}</b><s>¥${f.o}</s></div><div class="bar"><i style="width:${f.pct}%"></i></div><span class="pct num">已抢 ${f.pct}%</span></div>`;
const bn = () => [['home', '首页', 'is-on'], ['grid', '分类', ''], ['cart', '购物车', ''], ['user', '我的', '']].map(([k, l, on]) => `<a href="#" class="${on}">${IC(k)}<span>${l}</span>${k === 'cart' ? '<i class="badge">3</i>' : ''}</a>`).join('');
const tags = () => '<span class="tag">包邮</span><span class="tag">次日达</span><span class="tag hl">限时</span><span class="badge">3</span>';

/* ---------- 每套方案 ---------- */
const chip = (c, on) => `<a class="chip${on ? ' is-on' : ''}" href="#" data-act="pick">${c[0]}</a>`;
const catBtn = (c, on) => `<button type="button" class="chip${on ? ' is-on' : ''}" data-act="pick">${c[0]}</button>`;
const catD = (c, on) => `<a class="aisle${on ? ' is-on' : ''}" href="#" data-act="pick"><span>${c[0]}</span><em class="num">${countOf(c[0])}</em></a>`;
const pane = (hd, body) => `<div class="panel"><div class="ph-hd"><b>${hd}</b></div><div class="pbody">${body}</div></div>`;

const SCHEMES = {
  a: {
    key: 'a', name: '纸间百货', tag: '编辑刊物', cls: 's-a', dot: '#161616', lt: '#fff',
    thesis: '把商城排成一本可以下单的生活月刊：宋体标题、发丝栏线、粗细双线报头和大片留白建立秩序，通篇只有墨黑、纸白和一点朱砂红。',
    lineage: 'Monocle 与《纽约时报》的版面传统，加上线装书“朱墨二色”的用色方式。',
    cues: ['报头下“粗 + 细”双线', '全部直角，只用 1px 栏线分区，没有卡片和阴影', '商品名用宋体、价格用衬线等宽数字', '朱砂红只出现在促销价、选中项和焦点环'],
    pal: [['#FFFFFF', '纸白 底'], ['#161616', '墨黑 字'], ['#DCDCD7', '栏线'], ['#A93626', '朱砂 强调'], ['#F4F4F1', '浅灰 交替带']],
    type: '思源宋体（标题 / 商品名 / 价格）+ 思源黑体（正文与控件）',
    shape: '直角 · 1px 发丝栏线 · 无阴影',
    best: '想做出格调与辨识度，客群偏文艺，商品适合“慢慢读”。',
    risk: '依赖高质量的商品摄影；宋体小字号在低分屏上偏弱，所以正文全部用黑体。',
    dials: [['视觉变化', 5], ['动效强度', 2], ['信息密度', 5], ['素材依赖', 8]],
    product: (p, st) => product(p, st, { add: 'txt' }),
    coupon, flash: (f, st) => flash(f, st), cat: chip,
    notes: ['首屏是“封面报道”：左侧活动图出血到页面左边缘，右侧依次是分类索引、宋体大标题、行动链接和领券列表。', '限时秒杀是首屏下方一条四栏的“价目表”，只列名称、朱砂色价格与进度，不放图片，栏与栏之间用细栏线分隔。', '商品区不用卡片：每个商品是一条带顶栏线的词条，悬停时标题加下划线，并在价格下方出现“加入购物车”文字按钮。'],
    resp: '≥1200px 四栏；900–1199px 三栏、活动图停止出血；<900px 首屏上下堆叠；<768px 顶部信息条收起、双栏、出现底部导航。',
    dividers: () => '<div class="hr"></div><div class="hr strong"></div><div class="hr dbl"></div><div class="hr dash"></div>',
    containers: () => `<div class="panel"><div class="ph-hd"><b>内容面板</b></div><div class="pbody">面板只有一条 2px 顶线，内容靠栏线分行。</div></div><div class="frame">全框容器：四周 1px 栏线，直角，无阴影。</div>`,
  },
  b: {
    key: 'b', name: '夜幕橱窗', tag: '装饰艺术', cls: 's-b', dot: '#0c1311', lt: '#c6a55c',
    thesis: '首页是夜里亮着灯的百货橱窗：墨绿近黑的丝绒底、黄铜色细线、对称的装饰边框，每件商品像被放进带角标的展台。华丽只留在边角，中间留给商品。',
    lineage: '二十世纪二三十年代百货公司与电影院的装饰艺术（Art Deco）内饰、烫金礼券包装；以老上海百货公司的装饰艺术立面为参照。',
    cues: ['切角 8px 的黄铜双线框', '展台卡四角的 L 形角标', '报头与标题两侧带菱形节点的对称细线', '高对比衬线大字，英文小标宽字距'],
    pal: [['#0C1311', '墨绿黑 底'], ['#121D19', '面板'], ['#C6A55C', '黄铜 线与按钮'], ['#F2EADA', '象牙白 字'], ['#E2655A', '石榴红 警示']],
    type: '思源宋体 Black（中文标题）+ Bodoni Moda（数字与英文标题）+ Josefin Sans 宽字距小标 + 思源黑体细体正文',
    shape: '2px 圆角 · 容器切角 · 双线框 · 无阴影',
    best: '强调礼赠、氛围和怀旧感，商品图在深色底上更突出。',
    risk: '深色底上的小字对比度要逐项核对；装饰只允许出现在框线上，否则会像酒店或婚礼网站。',
    dials: [['视觉变化', 6], ['动效强度', 3], ['信息密度', 4], ['素材依赖', 8]],
    product: (p, st) => product(p, st, { add: 'sec' }),
    coupon, flash: (f, st) => flash(f, st), cat: chip,
    notes: ['报头居中对称：两侧细线带菱形节点，下面是宽字距英文小标、分类导航和居中的搜索框。', '首屏是一个带切角双线框的横向舞台：左边活动图，右边宋体大标题和黄铜按钮，标题背后有极淡的放射线纹样。', '三个分类陈列窗、四张礼券式优惠券、展台卡式的商品；所有框体都是“外线 + 内线”的双线结构。'],
    resp: '≥1200px 四栏；900–1199px 三栏、舞台内边距收窄；<900px 舞台上下堆叠；<768px 报头紧凑、导航横向滚动、双栏、底部导航。',
    dividers: () => '<div class="hr"></div><div class="hr strong"></div><div class="hr orn"></div><div class="hr dash"></div>',
    containers: () => `<div class="panel"><div class="ph-hd"><b>陈列窗</b></div><div class="pbody">面板：外框 1px 黄铜线，内缩 5px 再走一圈细线。</div></div><div class="frame">强调框：切角 10px，四角有 L 形角标。</div>`,
  },
  c: {
    key: 'c', name: '明快卖场', tag: '平涂 POP', cls: 's-c', dot: '#1749e0', lt: '#fff',
    thesis: '像走进一家灯光明亮、价签醒目的杂货卖场：整条平涂的色带分区、圆头几何黑体的大字和胶囊按钮，让人一眼看清哪里有优惠、多少钱、下一步做什么。热情，但不廉价。',
    bgCoupon: 'yellow',
    lineage: '超市手绘 POP 价签的直白，加上 Bloomberg Businessweek 封面式的大色块排版。',
    cues: ['页面由整条色带组成：钴蓝报头、黄色领券带、白色商品区、浅灰目录带', '分类是排成一行的大胶囊，选中为蓝底', '主按钮带 3px 实心底边，按下时底边收起', '颜色各司其职：蓝管导航与操作，红管价格与促销，黄管提示'],
    pal: [['#FFFFFF', '纸白'], ['#141414', '墨黑'], ['#1749E0', '钴蓝 导航与操作'], ['#DD2A16', '朱红 价格与促销'], ['#FFD43B', '亮黄 提示']],
    type: '站酷庆科黄油体（标题）+ 思源黑体 500–900（正文、控件与价格）',
    shape: '卡片 16px 圆角 · 按钮胶囊 · 输入 14px · 悬停软阴影',
    best: '面向年轻家庭、重视促销转化的百货；价格与优惠最醒目。',
    risk: '色块用多会显闹，必须守住“只有三个区域上色”的规则；需要真实商品图来压住大面积色块。',
    dials: [['视觉变化', 6], ['动效强度', 5], ['信息密度', 5], ['素材依赖', 8]],
    product: (p, st) => product(p, st, { add: 'pri' }),
    coupon, flash: (f, st) => flash(f, st), cat: catBtn,
    notes: ['钴蓝色带里放品牌、账户入口、搜索胶囊和购物车；白色首屏左文右图，标题用黄油体大字，活动图没有图片时用深钴蓝底。', '分类胶囊紧随首屏；黄色色带专门放优惠券，每张券是白色圆角卡，金额用红色大数字。', '秒杀卡是带描边的“价签”，商品卡是浅灰色带上的白卡，悬停时上浮并出现软阴影。'],
    resp: '≥1200px 四栏；900–1199px 三栏、首屏左右收窄；<900px 首屏上下堆叠；<768px 报头分行、分类胶囊横向滚动、双栏、底部导航。',
    dividers: () => '<div class="hr"></div><div class="hr strong"></div><div class="hr dash"></div><div class="hr thick"></div>',
    containers: () => `<div class="panel"><div class="ph-hd"><b>内容面板</b></div><div class="pbody">白色圆角面板，靠所在色带衬出。</div></div><div class="frame">描边框：1.5px 墨黑描边，用于价签类卡片。</div>`,
  },
  d: {
    key: 'd', name: '精密货架', tag: '仓储拣选', cls: 's-d', dot: '#15181c', lt: '#ffc61a',
    thesis: '把选购做得像在整齐的仓储货架间拣货：浅钢灰底、石墨黑的装卸口式页头、等宽数字和清楚的库位标签。没有装饰，所有线条都在帮你比较价格和库存。',
    lineage: 'Vignelli 为纽约地铁做的导视系统、仓储货架上的价格条，以及 Dieter Rams 的功能诚实。',
    cues: ['页头下一条黄黑斜纹警戒带，全页只出现一次', '商品按“货架排”陈列，每个货位底部是一条黑色价格轨', '价格、销量、库存、倒计时统一等宽数字', '左侧常驻“通道”导航，滚动时吸顶'],
    pal: [['#ECEEF1', '钢灰 底'], ['#15181C', '石墨黑 页头与线'], ['#FFFFFF', '白 面板'], ['#FFC61A', '信号黄 价签'], ['#C0261F', '缺货红']],
    type: '思源黑体 400–900 + IBM Plex Mono（价格、销量、倒计时等数字）',
    shape: '统一 4px 圆角 · 1px 发丝线 · 无阴影',
    best: 'SKU 多、用户以快速比较价格和库存为主时效率最高，也最不受品类限制。',
    risk: '气质偏冷，缺少人情味；商品图质量差时会显得像后台系统。移动端要把通道导航收成横向标签。',
    dials: [['视觉变化', 4], ['动效强度', 1], ['信息密度', 8], ['素材依赖', 4]],
    product: (p, st) => product(p, st, { rail: true, add: 'sec' }),
    coupon, flash: (f, st) => flash(f, st), cat: catD,
    notes: ['石墨黑页头含品牌、搜索、购物车和账户入口，下方一条 6px 的黄黑警戒带。', '主体两栏：左侧是吸顶的“通道”导航（分类与件数），右侧依次是横幅、优惠券拣货单、秒杀货架和商品货架。', '每个货位是白色描边卡，底部是黑色价格轨，价格用等宽数字；促销价签用黄底。'],
    resp: '≥1200px 左通道 + 每排 5 个货位；900–1199px 通道导航收为顶部标签、每排 4 个；<900px 每排 3 个；<768px 双栏、底部导航。',
    dividers: () => '<div class="hr"></div><div class="hr strong"></div><div class="hr dash"></div><div class="hr hz"></div>',
    containers: () => pane('面板标题', '白色面板：1px 发丝线，顶部是 40px 高的标题条。') + `<div class="frame">强调框：1px 石墨黑边框，用于需要核对的信息。</div>`,
  },
};
for (const k in SCHEMES) SCHEMES[k].wins = () => SLIDES.map(s => `<a class="panel win" href="#"><div class="ph ph-win" style="--sc:${s.sc}"><b>${s.g}</b><i>4:3 活动图</i></div><b class="win-t">${s.t}</b><span class="win-s">${s.d}</span></a>`).join('');

/* ---------- 控件清单 ---------- */
function controlList(S) {
  return [
    { group: '按钮', items: [
      { name: '主按钮', desc: '加入购物车 / 立即领取 / 提交订单', states: ['', 'is-hover', 'is-active', 'is-focus', 'is-dis', 'is-load'], make: st => G.btn('pri', '加入购物车', st) },
      { name: '次按钮', desc: '查看详情 / 取消 / 再逛逛', states: ['', 'is-hover', 'is-active', 'is-focus', 'is-dis'], make: st => G.btn('sec', '查看详情', st) },
      { name: '文字按钮', desc: '页面内的轻量操作', states: ['', 'is-hover', 'is-active', 'is-focus', 'is-dis'], make: st => G.btn('txt', '查看全部', st) },
      { name: '图标按钮', desc: '搜索 / 关闭 / 收藏（最后一格为已收藏）', states: ['', 'is-hover', 'is-active', 'is-focus', 'is-dis', 'is-on'], make: st => G.btn('ico', '', st, 'heart') },
      { name: '危险操作', desc: '移出购物车 / 取消订单', states: ['', 'is-hover', 'is-active', 'is-focus', 'is-dis'], make: st => G.btn('dng', '移出购物车', st) },
    ] },
    { group: '输入', items: [
      { name: '文本输入', desc: '最后两格为错误提示与禁用', states: ['', 'is-hover', 'is-focus', 'is-dis', 'is-err'], make: st => G.inp(st) },
      { name: '搜索框', desc: '输入框与主按钮的组合', states: ['', 'is-focus', 'is-dis'], make: st => G.search(st), wide: true },
      { name: '下拉选择', desc: '省市区 / 排序方式', states: ['', 'is-focus', 'is-dis'], make: st => G.sel(st) },
      { name: '多行文本', desc: '订单备注 / 评价', states: ['', 'is-focus', 'is-dis'], make: st => G.ta(st), wide: true },
    ] },
    { group: '选择', items: [
      { name: '筛选片', desc: '分类与筛选条件', states: ['', 'is-hover', 'is-active', 'is-on', 'is-focus', 'is-dis'], make: st => G.chip('数码', st) },
      { name: '规格选项', desc: '颜色 / 尺码 / 套餐', states: ['', 'is-hover', 'is-on', 'is-focus', 'is-dis'], make: st => G.opt('黑色 / M', st) },
      { name: '复选与单选', desc: '第二格为勾选，之后是焦点与禁用', states: ['', 'is-on', 'is-focus', 'is-dis'], make: st => G.cks(st, Math.random()), probe: '.ck i' },
      { name: '数量步进器', desc: '第二格为加号悬停，第三格为最小值或最大值', states: ['', 'is-hover', 'is-active', 'is-dis'], make: st => G.stp(st) },
      { name: '排序标签页', desc: '第三格切换到“销量”，第四格为禁用', states: ['', 'is-hover', 'is-on', 'is-focus', 'is-dis'], make: st => G.tabs(st), probe: '.tabs a:first-child' },
    ] },
    { group: '卡片', items: [
      { name: '商品卡', desc: '悬停出现加入购物车；最后两格为已收藏与售罄', states: ['', 'is-hover', 'is-active', 'is-on', 'is-dis', 'is-load'], make: st => S.product(PRODUCTS[2], st), card: true },
      { name: '优惠券', desc: '后两格为已领取与已过期', states: ['', 'is-hover', 'is-dis', 'is-dead'], make: st => S.coupon(COUPONS[0], st), card: true, bg: S.bgCoupon },
      { name: '秒杀卡', desc: '价格、原价与已抢进度', states: ['', 'is-hover', 'is-active'], make: st => S.flash(FLASH[0], st), card: true },
    ] },
    { group: '容器与框体', items: [
      { name: '内容面板与强调框', desc: '两种容器的默认样式', states: [''], make: () => S.containers(), wide: true },
      { name: '色带', desc: '通栏的整条背景，用来给页面分区', states: [''], make: () => S.band(), wide: true },
      { name: '弹窗与抽屉', desc: '浮层的标题区与主体', states: [''], make: () => `<div class="modal"><div class="m-hd"><b>确认收货地址</b>${G.btn('ico', '', '', 'x')}</div><div class="m-bd">王小明 · 138****0000<br>上海市 上海市 浦东新区</div><div class="m-ft">${G.btn('sec', '取消')}<button type="button" class="btn pri">确认</button></div></div><div class="drawer"><div class="m-hd"><b>购物车</b>${G.btn('ico', '', '', 'x')}</div><div class="m-bd">共 3 件商品</div></div>`, wide: true },
      { name: '标签与徽标', desc: '包邮 / 次日达 / 限时 / 数量', states: [''], make: () => tags() },
    ] },
    { group: '分隔线', items: [
      { name: '全部分隔线', desc: '从上到下：细线、粗线、标志线、虚线', states: [''], make: () => S.dividers(), wide: true },
    ] },
    { group: '反馈', items: [
      { name: '提示条', desc: '操作后的轻提示', states: [''], make: () => '<div class="toast">已加入购物车</div>' },
      { name: '状态提示', desc: '成功 / 警告 / 错误', states: [''], make: () => '<div class="alert ok">优惠券已领取，下单时自动抵扣。</div><div class="alert warn">库存仅剩 2 件。</div><div class="alert err">商品加载失败，请检查网络后重试。</div>', wide: true },
      { name: '进度条', desc: '已抢进度与缺货', states: [''], make: () => '<div class="prog"><i style="width:74%"></i></div><div class="prog"><i style="width:18%"></i></div>' },
      { name: '骨架屏', desc: '商品加载中', states: [''], make: () => '<div class="sk sq"></div><i class="sk w80"></i><i class="sk w55"></i>' },
      { name: '空状态', desc: '没有结果时给出下一步', states: [''], make: () => `<div class="empty"><b>没有找到相关商品</b><span>换个关键词试试，或</span> ${G.btn('txt', '查看全部商品')}</div>`, wide: true },
    ] },
  ];
}
const band = {
  a: () => '<div class="band"><div class="band-in">交替带：浅灰 #F4F4F1，上下各一条细栏线</div></div>',
  b: () => '<div class="band"><div class="band-in">色带：比底色略亮一档的墨绿，上下各一条黄铜细线</div></div>',
  c: () => '<div class="band blue"><div class="band-in">钴蓝色带 · 白字</div></div><div class="band yellow"><div class="band-in" style="color:#141414">亮黄色带 · 墨黑字</div></div>',
  d: () => '<div class="band graphite"><div class="band-in">石墨黑色带 · 白字</div></div><div class="band steel"><div class="band-in" style="color:#1c2026">钢灰色带 · 墨字</div></div>',
};
for (const k in SCHEMES) SCHEMES[k].band = band[k];

/* ---------- 对比总览 ---------- */
function renderOverview() {
  const box = $('.ovs');
  box.innerHTML = Object.values(SCHEMES).map(S => `<article class="ov" style="--c:${S.dot};--t:${S.lt}">
    <div class="ov-hd"><span class="ov-k">${S.key.toUpperCase()}</span><h2>${S.name}</h2><span>${S.tag}</span></div>
    <p class="th">${S.thesis}</p>
    <dl><dt>参照</dt><dd>${S.lineage}</dd><dt>配色</dt><dd class="pal">${S.pal.map(([c]) => `<i style="--c:${c}" title="${c}"></i>`).join('')}</dd><dt>字体</dt><dd>${S.type}</dd><dt>造型</dt><dd>${S.shape}</dd><dt>适合</dt><dd>${S.best}</dd><dt>留意</dt><dd>${S.risk}</dd></dl>
    <div class="meters">${S.dials.map(([l, v]) => `<span>${l}<em><b class="f" style="width:${v * 10}%"></b><b></b></em>${v}/10</span>`).join('')}</div>
    <div class="acts"><button type="button" data-go="${S.key}" data-view="page">首页</button><button type="button" data-go="${S.key}" data-view="controls">控件状态</button><button type="button" data-go="${S.key}" data-view="spec">设计规范</button></div>
  </article>`).join('');
}
function renderCompare() {
  const rows = [
    ['按钮', '主 / 次 / 文字', S => `${G.btn('pri', '加入购物车')} ${G.btn('sec', '查看详情')} ${G.btn('txt', '查看全部')}`],
    ['输入框', '默认与焦点', S => `${G.inp()} ${G.inp('is-focus')}`],
    ['商品卡', '默认状态', S => S.product(PRODUCTS[2])],
    ['优惠券', '可领取', S => S.coupon(COUPONS[0])],
    ['容器', '面板与强调框', S => S.containers()],
    ['色带', '整条背景分区', S => S.band()],
    ['标签与分隔线', '默认状态', S => `${tags()}<div class="hr"></div><div class="hr strong"></div>${S.dividers().split('</div>').slice(2).join('</div>')}`],
  ];
  $('#cmp').innerHTML = `<table><thead><tr><th>控件</th>${Object.values(SCHEMES).map(S => `<th>${S.key.toUpperCase()} ${S.name}</th>`).join('')}</tr></thead><tbody>${rows.map(([n, d, fn]) => `<tr><td>${n}<small>${d}</small></td>${Object.values(SCHEMES).map(S => `<td><div class="s ${S.cls} cell tint"><div class="sw">${fn(S)}</div></div></td>`).join('')}</tr>`).join('')}</tbody></table>`;
}

/* ---------- 首页预览 ---------- */
const frame = $('#frame'), fitbox = $('#fitbox');
const VPW = { desktop: 1440, tablet: 834, phone: 390 };
let slide = 0, cart = 3, bLight = false;
function renderPage(k) {
  const S = SCHEMES[k];
  slide = 0; cart = 3;
  frame.className = 'frame s page ' + S.cls;
  frame.replaceChildren($('#page-' + k).content.cloneNode(true));
  frame.classList.toggle('light', k === 'b' && !!bLight);
  $$('[data-list]', frame).forEach(box => {
    const n = +box.dataset.n || 8;
    const map = {
      products: () => PRODUCTS.slice(0, n).map(p => S.product(p)).join(''),
      flash: () => FLASH.slice(0, n).map(f => S.flash(f)).join(''),
      coupons: () => COUPONS.map(c => S.coupon(c)).join(''),
      cats: () => CATS.map((c, i) => S.cat(c, i === 0)).join(''),
      wins: () => S.wins(),
      bn: () => bn(),
    };
    box.innerHTML = (map[box.dataset.list] || (() => ''))();
  });
  $('#page-notes').innerHTML = `<h2>${S.name} · 布局要点</h2><ul>${S.notes.map(t => `<li>${t}</li>`).join('')}<li><b>响应式：</b>${S.resp}</li></ul>${k === 'b' ? '<p><button type="button" class="note-btn" id="btheme">切换浅色主题（白昼橱窗）</button></p>' : ''}`;
  const bb = $('#btheme');
  if (bb) bb.addEventListener('click', () => { bLight = !bLight; frame.classList.toggle('light', bLight); });
  setSlide(0);
  fit();
}
function setSlide(i) {
  slide = (i + SLIDES.length) % SLIDES.length;
  const s = SLIDES[slide];
  $$('[data-slide]', frame).forEach(el => { const k = el.dataset.slide; el.textContent = k === 'b' ? s.b : s[k]; });
  const ph = $('.ph-hero', frame);
  if (ph) { ph.style.setProperty('--sc', s.sc); }
  $$('.a-dots i, .b-dots i, .c-dots i, .d-dots i', frame).forEach((d, j) => d.classList.toggle('on', j === slide));
}
function fit() {
  const w = VPW[document.body.dataset.vp], sc = tw.fit.checked ? Math.min(1, ($('.stage').clientWidth - 2) / w) : 1;
  frame.style.width = w + 'px';
  frame.style.transform = `scale(${sc})`;
  fitbox.style.width = w * sc + 'px';
  fitbox.style.height = frame.offsetHeight * sc + 'px';
}
function toast(msg) {
  const t = document.createElement('div');
  t.className = 'toast'; t.textContent = msg; t.setAttribute('role', 'status');
  frame.appendChild(t);
  setTimeout(() => t.remove(), 1800);
}
frame.addEventListener('click', e => {
  const b = e.target.closest('[data-act],[data-act] a');
  if (!b || b.disabled) return;
  const act = b.dataset.act || b.parentElement.dataset.act;
  if (act !== 'sort') e.preventDefault();
  if (act === 'add') { cart++; $$('[data-cart]', frame).forEach(c => c.textContent = cart); toast('已加入购物车'); }
  if (act === 'fav') { b.classList.toggle('is-on'); toast(b.classList.contains('is-on') ? '已收藏' : '已取消收藏'); }
  if (b.classList.contains('claim')) { b.disabled = true; b.textContent = '已领取'; b.closest('.cpn').classList.add('is-dis'); toast('优惠券已领取'); }
  if (act === 'pick') { $$(':scope > .is-on', b.parentElement).forEach(x => x.classList.remove('is-on')); b.classList.add('is-on'); }
  if (act === 'slide') setSlide(+b.dataset.i);
  if (act === 'prev') setSlide(slide - 1);
  if (act === 'next') setSlide(slide + 1);
  if (act === 'sort') $$(':scope > a', b).forEach(x => x.classList.toggle('is-on', x === b));
});

/* ---------- 控件状态表 ---------- */
const col = c => { const m = c.match(/[\d.]+/g); if (!m) return c; const [r, g, b, a = 1] = m.map(Number); return a === 0 ? 'none' : a < 1 ? `rgba(${r},${g},${b},${a.toFixed(2)})` : '#' + [r, g, b].map(v => Math.round(v).toString(16).padStart(2, '0')).join(''); };
function probe(el) {
  const cs = getComputedStyle(el), o = [];
  const bg = col(cs.backgroundColor); if (bg !== 'none' && bg !== 'rgba(0,0,0,0)') o.push('底 ' + bg);
  o.push('字 ' + col(cs.color));
  if (parseFloat(cs.borderTopWidth) > 0 && cs.borderTopStyle !== 'none') o.push(`边 ${cs.borderTopWidth} ${col(cs.borderTopColor)}`);
  const r = parseFloat(cs.borderTopLeftRadius); if (r > 0) o.push('角 ' + (r > 40 ? '胶囊' : Math.round(r) + 'px'));
  if (cs.boxShadow !== 'none') o.push('影 ' + cs.boxShadow.replace(/rgba?\(([^)]+)\)/g, (m, x) => '(' + x.replace(/ /g, '') + ')').slice(0, 64));
  if (cs.outlineStyle !== 'none' && parseFloat(cs.outlineWidth) > 0) o.push(`焦点框 ${cs.outlineWidth} ${col(cs.outlineColor)} 偏移 ${cs.outlineOffset}`);
  if (cs.opacity !== '1') o.push('不透明度 ' + cs.opacity);
  return o.join(' · ');
}
function renderControls(k) {
  const S = SCHEMES[k], root = $('#controls');
  root.innerHTML = `<p class="sec-d" style="margin:0 0 4px">${S.name} · 每个控件的全部状态。格子下方是该状态实际渲染出的计算值（底色、文字色、边框、圆角、阴影、焦点框），可直接对照右侧“设计规范”里的规格表。</p>`;
  controlList(S).forEach(g => {
    const sec = document.createElement('section');
    sec.className = 'cs';
    sec.innerHTML = `<h2>${g.group}</h2>`;
    g.items.forEach(it => {
      const row = document.createElement('div');
      row.className = 'cs-row';
      row.innerHTML = `<div class="cs-l"><b>${it.name}</b><p>${it.desc}</p></div><div class="cs-r${it.wide ? ' wide' : ''}${it.card ? ' cards' : ''}"></div>`;
      const r = $('.cs-r', row);
      it.states.forEach(st => {
        const cell = document.createElement('div');
        cell.className = `s ${S.cls} cell${it.card ? ' tint' : ''}${it.bg ? ' bg-' + it.bg : ''}`;
        cell.innerHTML = `<div class="sw">${it.make(st)}</div><span class="st">${STATE[st]}</span>`;
        if (it.probe) cell.dataset.probe = it.probe;
        r.appendChild(cell);
      });
      sec.appendChild(row);
    });
    root.appendChild(sec);
  });
  // 读取计算值需要等样式生效；用例内直接同步计算，保证截图与导出也能看到
  $$('.cell', root).forEach(cell => {
    const sw = $('.sw', cell);
    const t = (cell.dataset.probe ? $(cell.dataset.probe, sw) : null) || sw.firstElementChild;
    if (!t) return;
    try { cell.insertAdjacentHTML('beforeend', `<code class="cv">${probe(t)}</code>`); }
    catch (err) { cell.insertAdjacentHTML('beforeend', `<code class="cv">${err.message}</code>`); }
  });
}

/* ---------- 设计规范 ---------- */
function renderSpec(k) { $('#spec').innerHTML = $('#spec-' + k).innerHTML; }

/* ---------- 路由 ---------- */
function go(k, view, vp) {
  const b = document.body;
  if (k) b.dataset.scheme = k;
  if (view) b.dataset.view = view;
  if (vp) b.dataset.vp = vp;
  const key = b.dataset.scheme;
  $$('.bar-schemes button').forEach(x => x.setAttribute('aria-pressed', x.dataset.go === key));
  $$('.bar-views button').forEach(x => x.setAttribute('aria-pressed', x.dataset.view === b.dataset.view));
  $$('.bar-vp button').forEach(x => x.setAttribute('aria-pressed', x.dataset.vp === b.dataset.vp));
  history.replaceState(null, '', `#${key}/${b.dataset.view}` + (b.dataset.view === 'page' ? '/' + b.dataset.vp : ''));
  if (b.dataset.view === 'page') renderPage(key); else frame.replaceChildren();
  if (b.dataset.view === 'controls') renderControls(key);
  if (b.dataset.view === 'spec') renderSpec(key);
  window.scrollTo(0, 0);
}
function parseHash() {
  const [k, view, vp] = location.hash.replace(/^#/, '').split('/');
  return [SCHEMES[k] ? k : 'a', ['compare', 'page', 'controls', 'spec'].includes(view) ? view : 'compare', VPW[vp] ? vp : 'desktop'];
}
$('.bar-schemes').innerHTML = Object.values(SCHEMES).map(S => `<button type="button" data-go="${S.key}"><span class="swx">${S.pal.slice(0, 3).map(([c]) => `<i style="--c:${c}"></i>`).join('')}</span>${S.key.toUpperCase()} ${S.name}</button>`).join('');
document.addEventListener('click', e => {
  const b = e.target.closest('[data-go],[data-view],[data-vp]');
  if (!b) return;
  const [k, view, vp] = parseHash();
  go(b.dataset.go || k, b.dataset.view || view, b.dataset.vp || vp);
});
addEventListener('hashchange', () => { const [k, v, p] = parseHash(); go(k, v, p); });
new ResizeObserver(() => { if (document.body.dataset.view === 'page') fit(); }).observe(frame);

/* ---------- Tweaks ---------- */
const tw = { fit: $('#tw-fit'), grid: $('#tw-grid'), zoom: $('#tw-zoom'), reduce: $('#tw-reduce') };
$('#tw-fab').addEventListener('click', () => { document.body.dataset.tw = document.body.dataset.tw === '1' ? '0' : '1'; });
tw.fit.addEventListener('change', fit);
tw.grid.addEventListener('change', () => {
  $$('.gridov', frame).forEach(x => x.remove());
  if (tw.grid.checked) { const g = document.createElement('div'); g.className = 'gridov'; g.innerHTML = '<i></i>'.repeat(12); frame.appendChild(g); }
});
tw.zoom.addEventListener('change', () => { document.body.dataset.zoom = tw.zoom.checked ? '1' : '0'; fit(); });
tw.reduce.addEventListener('change', () => { document.body.dataset.reduce = tw.reduce.checked ? '1' : '0'; });

/* ---------- 启动 ---------- */
renderOverview();
renderCompare();
const [k0, v0, p0] = parseHash();
go(k0, v0, p0);
if (document.fonts && document.fonts.ready) document.fonts.ready.then(() => { if (document.body.dataset.view === 'page') fit(); });
})();
