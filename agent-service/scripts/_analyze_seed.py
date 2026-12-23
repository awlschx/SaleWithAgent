import re, collections, sys

p = sys.argv[1]
s = open(p, encoding="utf-8").read()
rows = re.findall(r"\('([^']*)',\s*'([^']*)',\s*'([^']*)',\s*([0-9.]+),", s)
print("rows", len(rows))
cats = collections.Counter(r[2] for r in rows)
print(cats)
print("SORTED CATS", sorted(set(r[2] for r in rows)))
prices = [float(r[3]) for r in rows]
print("price min/max", min(prices), max(prices))
for c, _ in cats.most_common():
    names = [r[0] for r in rows if r[2] == c][:8]
    print(c, "EXAMPLES:", " / ".join(names))
for c, _ in cats.most_common():
    specs = [r[1] for r in rows if r[2] == c][:4]
    print(c, "SPECS:", specs)
