// 构建脚本：把 src 下的样式、脚本、规范模板与字体子集内联成一个可离线打开的 index.html
// 用法：node build.mjs            完整构建（含字体子集）
//       node build.mjs --no-fonts 跳过字体，仅用于快速检查版式
import fs from 'node:fs';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const root = __dirname;
const src = path.join(root, 'src');
const noFonts = process.argv.includes('--no-fonts');
const read = f => fs.readFileSync(path.join(src, f), 'utf8');

let html = read('shell.html');
for (const k of ['a', 'b', 'c', 'd']) html = html.replace(`<!--INC:spec-${k}-->`, () => read(`spec-${k}.html`));

let fonts = '';
if (!noFonts) {
  const tmp = process.env.TEMP || process.env.TMP || '.';
  const py = process.env.SF_PY || path.join(tmp, 'sf-fontenv', 'Scripts', 'python.exe');
  const fontsCss = path.join(tmp, 'sf-fonts-cache', 'fonts.css');
  execFileSync(py, [path.join(root, 'fonts.py'), src, path.join(tmp, 'sf-fonts'), fontsCss, path.join(tmp, 'sf-fonts-cache')], { stdio: 'inherit' });
  fonts = fs.readFileSync(fontsCss, 'utf8');
}

const css = ['shell.css', 'a.css', 'b.css', 'c.css', 'd.css'].map(read).join('\n');
html = html.replace('<!--FONTS-->', () => `<style>\n${fonts}\n</style>`)
           .replace('<!--CSS-->', () => `<style>\n${css}\n</style>`)
           .replace('<!--JS-->', () => `<script>\n${read('app.js')}\n</script>`);

const out = path.join(root, 'index.html');
fs.writeFileSync(out, html, 'utf8');
console.log(`[build] ${out}  ${(Buffer.byteLength(html) / 1048576).toFixed(2)} MB${noFonts ? '（未内联字体）' : ''}`);
