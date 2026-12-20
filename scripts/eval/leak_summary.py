import json, glob, collections, statistics as st, sys
rows = []
for f in sorted(glob.glob("C:/Users/mikel.ciordiavillanu/GIT/ai-platform-portfolio/scripts/eval/results/leak-v2-*.json")):
    rows += json.load(open(f, encoding="utf-8"))
cells = collections.defaultdict(list)
for r in rows:
    cells[(r["model"], r["thinking"], r["rule12"])].append(r)
print("modelo nivel r12 | n fuga% | longitud | razon.tok | latencia | calidad% | out+razon tok")
for k, v in sorted(cells.items()):
    n = len(v)
    print(k, n, f"fuga {sum(x['leak'] for x in v)}/{n}", f"len {st.mean(x['chars'] for x in v):.0f}",
          f"th {st.mean(x['thoughtTokens'] for x in v):.0f}", f"lat {st.mean(x['latency'] for x in v):.1f}",
          f"cal {sum(x['quality'] for x in v)}/{n}", f"billed {st.mean(x['thoughtTokens']+x['outTokens'] for x in v):.0f}")
if len(sys.argv) > 1:
    print("\nPor caso (fuga/n):")
    cs = sorted({r["case"] for r in rows})
    for k, v in sorted(cells.items()):
        print(k, {c: f"{sum(x['leak'] for x in v if x['case']==c)}/{sum(1 for x in v if x['case']==c)}" for c in cs})
    print("\nFugas con 0 razonamiento vs >0:")
    for k, v in sorted(cells.items()):
        l = [x for x in v if x["leak"]]
        print(k, "fugas", len(l), "con th=0:", sum(1 for x in l if x["thoughtTokens"] == 0),
              "| no fuga con th=0:", sum(1 for x in v if not x["leak"] and x["thoughtTokens"] == 0), "de", sum(1 for x in v if not x["leak"]))
