/* 通用工具 */
const Comps = {}; // 组件注册表，由 app.js 统一注册
const pad = n => String(n).padStart(2, '0');
const sold = s => (s >= 1e4 ? (s / 1e4).toFixed(1) + ' 万' : s);
const stars = n => '★'.repeat(n) + '☆'.repeat(5 - n);
const fmtTime = t => { const d = new Date(t); return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`; };
const day = t => fmtTime(t).slice(0, 10);
/* 支付倒计时：向上取整到秒，避免刚创建时因毫秒误差显示 14:59 而不是 15:00 */
const fmtCountdown = ms => {
  const total = Math.max(0, Math.ceil(Number(ms || 0) / 1000));
  const h = Math.floor(total / 3600);
  const m = Math.floor((total % 3600) / 60);
  const s = total % 60;
  return h > 0 ? `${h}:${pad(m)}:${pad(s)}` : `${pad(m)}:${pad(s)}`;
};
