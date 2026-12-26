/* 纯展示与导航配置。商品、规格、优惠券、评价等动态业务数据只能来自后端。 */
const CATS = [
  { n: '全部', s: '全站精选好物' }, { n: '服饰', s: '服装与日常配饰' },
  { n: '数码', s: '声学与数码配件' }, { n: '家居', s: '器物与居家美学' },
  { n: '美妆', s: '个护与香氛美妆' }, { n: '食品', s: '风味咖啡与茶食' },
  { n: '运动', s: '户外与运动装备' },
];
const SLIDES = [
  { t: '当季服饰新选', d: '利落剪裁与舒适肌理，探索自在日常穿搭', b: '浏览服饰', bg: 'linear-gradient(135deg, #c94e2c, #df6842)', cat: '服饰' },
  { t: '声学与桌面数码', d: '沉浸降噪与效率装备，点亮专注时刻', b: '探索数码', bg: 'linear-gradient(135deg, #1f4237, #2f5c4e)', cat: '数码' },
  { t: '风味咖啡与轻食', d: '产地甄选烘焙风味，随时开启灵感补给', b: '选购食品', bg: 'linear-gradient(135deg, #3b4b5e, #51657d)', cat: '食品' },
];

/* 保留原引用，供现有组件按 ID 查找当前已加载的商品。 */
const PRODUCTS = [];
const byId = id => PRODUCTS.find(p => String(p.id) === String(id));

function applyProducts(list) {
  PRODUCTS.splice(0, PRODUCTS.length, ...(Array.isArray(list) ? list : []));
}
