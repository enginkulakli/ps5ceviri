import csv, statistics, re
rows = list(csv.reader(open('result.tsv'), delimiter='\t'))
assert len(rows) == 400 and len({tuple(r[:2]) for r in rows}) == 400
def tokens(s):
    return set(re.findall(r'\w+', s.replace('I','ı').replace('İ','i').lower()))
for start, end in [(0,200),(0,70),(70,200)]:
    for mode in '01':
        scores, times = [], []
        for i, m, source, ref, result, us in rows:
            if m != mode or not start <= int(i) < end:
                continue
            a, b = tokens(ref), tokens(result)
            scores.append(2*len(a & b)/(len(a)+len(b)))
            times.append(int(us)/1000)
        print('BENCH',start,end,mode, 'F1', round(statistics.mean(scores),4),
              'ms p50',statistics.median(times),'p95',sorted(times)[int(.95*len(times)+.999)-1])
