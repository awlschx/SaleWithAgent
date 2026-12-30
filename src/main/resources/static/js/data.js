/* 纯展示与导航配置。商品、规格、优惠券、评价等动态业务数据只能来自后端。 */
const CATEGORY_ICONS = new Map([
  ['数码', 'tech'], ['耳机', 'tech'], ['家居', 'room'], ['台灯', 'room'],
  ['服饰', 'wear'], ['美妆', 'beauty'], ['食品', 'food'], ['运动', 'sport'], ['运动鞋', 'sport'],
]);
const SLIDES = [
  { t: '听见，自在一刻', d: '从通勤到独处，挑一副适合你的耳机', b: '探索数码', art: 'studio', cat: '数码', alternateCat: '耳机' },
  { t: '为日常，留一盏灯', d: '柔和光影与温暖器物，点亮家的每个角落', b: '选购家居', art: 'room', cat: '家居', alternateCat: '台灯' },
  { t: '轻装，自由开跑', d: '从一双跑鞋开始，找到自己的节奏', b: '探索运动', art: 'run', cat: '运动', alternateCat: '运动鞋' },
];

/* 保留原引用，供现有组件按 ID 查找当前已加载的商品。 */
const PRODUCTS = [];
const byId = id => PRODUCTS.find(p => String(p.id) === String(id));

function applyProducts(list) {
  PRODUCTS.splice(0, PRODUCTS.length, ...(Array.isArray(list) ? list : []));
}
