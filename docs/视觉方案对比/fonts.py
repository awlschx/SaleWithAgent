# -*- coding: utf-8 -*-
"""把页面里实际用到的字抽出来，给每款开源字体做子集，内联成 fonts.css（base64 woff2）。
用法：python fonts.py <src目录> <字体目录> <输出fonts.css> <缓存目录>
字体均为 SIL OFL 授权：Noto Serif SC / Noto Sans SC / ZCOOL QingKe HuangYou / Bodoni Moda / Josefin Sans / IBM Plex Mono。
"""
import sys, base64, hashlib, pathlib, subprocess, tempfile

SRC, FONTS, OUT, CACHE = (pathlib.Path(p) for p in sys.argv[1:5])
CACHE.mkdir(parents=True, exist_ok=True)

# 1) 语料：模板与脚本里出现过的所有字符（样式表里的文字只有 content 生成符，固定补入）+ 基础拉丁 + 常用符号
corpus = set()
for p in sorted(SRC.iterdir()):
    if p.suffix in ('.html', '.js'):
        corpus |= set(p.read_text(encoding='utf-8'))
corpus |= set('→')
corpus |= {chr(c) for c in range(32, 127)}
corpus |= set('“”‘’·—–…×°¥→←↑↓◆◇■□▲△▼▽○●√≈≤≥≠∞、。，；：？！（）【】《》「」『〕％＋－＝／＼')
corpus -= {'\n', '\r', '\t'}
key = hashlib.sha1(''.join(sorted(corpus)).encode('utf-8')).hexdigest()[:10]
final = CACHE / f'fonts-{key}.css'
print(f'[fonts] 语料 {len(corpus)} 字，指纹 {key}')

FACES = [
    ('Noto Serif SC', 'NotoSerifSC-SemiBold.otf', '600'),
    ('Noto Serif SC', 'NotoSerifSC-Black.otf', '900'),
    ('Noto Sans SC', 'NotoSansSC-VF.ttf', '100 900'),
    ('ZCOOL QingKe HuangYou', 'ZCOOLQingKeHuangYou-Regular.ttf', '400'),
    ('Bodoni Moda', 'BodoniModa-VF.ttf', '400 900'),
    ('Josefin Sans', 'JosefinSans-VF.ttf', '100 700'),
    ('IBM Plex Mono', 'IBMPlexMono-Regular.ttf', '400'),
    ('IBM Plex Mono', 'IBMPlexMono-SemiBold.ttf', '600'),
]

if final.exists():
    OUT.write_bytes(final.read_bytes())
    print(f'[fonts] 命中缓存 {final.name}')
    sys.exit(0)

with tempfile.TemporaryDirectory() as tmp:
    text = pathlib.Path(tmp) / 'corpus.txt'
    text.write_text(''.join(sorted(corpus)), encoding='utf-8')
    css = ['/* 字体子集：仅包含本页用到的字符，全部内联，可离线打开 */']
    for family, name, weight in FACES:
        src = FONTS / name
        sub = CACHE / f"{pathlib.Path(name).stem}-{key}.woff2"
        if not sub.exists():
            subprocess.run([sys.executable, '-m', 'fontTools.subset', str(src), f'--text-file={text}',
                            '--flavor=woff2', f'--output-file={sub}', '--layout-features=*', '--no-hinting'], check=True)
        b64 = base64.b64encode(sub.read_bytes()).decode('ascii')
        css.append(f'@font-face{{font-family:"{family}";font-style:normal;font-weight:{weight};font-display:block;'
                   f'src:url(data:font/woff2;base64,{b64}) format("woff2")}}')
        print(f'[fonts] {name}: {len(b64) * 3 // 4096} KB')
OUT.write_text('\n'.join(css), encoding='utf-8')
final.write_bytes(OUT.read_bytes())
print(f'[fonts] 写出 {OUT}')
