"""Offline index from the immutable v27 payload and the bilingual extension. Never calls a translation service.

timing.tsv stores line id and cumulative Unicode offsets before ~sl~ boundaries,
extracted from the original dialogue-script JSONL using context.source_row.
No unaligned Turkish fragment or English prefix is indexed.
"""
import gzip, hashlib, json, re, sqlite3, sys, tempfile, unicodedata
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parent
ASSET = ROOT.parents[1] / 'frontend/modules/ps5-translator/android/src/main/assets/gta'
DIGEST = 'c22f277c431a18eb349c5c31583d4f2a1ab8ca9d21cc230f474ef83ed4f0bef2'
QUOTE = str.maketrans("’‘“”", "''\"\"")

def normalize(s):
    s = unicodedata.normalize('NFKC', s).replace('\xad','').translate(QUOTE)
    return re.sub(r' +([,.!?;:%])', r'\1', ' '.join(s.split()))

def package_key(s):
    # Mirror GtaMatch.packageKey. Keep amounts, signs, questions and word boundaries.
    s = normalize(s).lower()
    return ' '.join(re.sub(r'[.,](?![0-9])|(?<=[A-Za-z])[.,](?=[0-9])', ' ', s).split())

def add_package(db, lines):
    compressed = b''.join(p.read_bytes() for p in sorted((ROOT/'pack').glob('*.bin')))
    data = gzip.decompress(compressed)
    assert hashlib.sha256(data).hexdigest() == '585170cdb44327493f7da23b4798cd3a136334f21cd064fd182fa964adf6e3c3'
    rows = [(package_key(s),s,t) for _,s,t in lines]
    for row in data.split(b'\n'):
        if row:
            s,t = json.loads(row)
            assert s.strip() and t.strip()
            rows.append((package_key(s),s,t))
    assert len(rows) == len({s for _,s,_ in rows}) == 458915
    db.execute('CREATE TABLE pack(k TEXT NOT NULL,en TEXT NOT NULL,tr TEXT NOT NULL,PRIMARY KEY(k,en)) WITHOUT ROWID')
    db.executemany('INSERT INTO pack VALUES(?,?,?)', sorted(rows))
    print('Package',len(rows),'sources,',len(rows)-len(lines),'additional')
    return [k for k,_,_ in rows]

def key(s):
    # In sync with GtaMatch.aliasKey. Preserve digits, signs and questions.
    s = normalize(s).lower()
    if len(s) >= 12 and not any(c.isdigit() for c in s):
        s = re.sub(r'(?<=[a-z]),(?= )', '', s)
        s = re.sub(r"\b(you|they)'re\b",r"\1re",s)
        s = re.sub(r"\b(i|you|we|they|should|would|could)'ve\b",r"\1ve",s)
        s = re.sub(r"\b(do|does|did|is|are|was|were|have|has|had|should|would|could)n't\b",r"\1nt",s)
        if '?' not in s:
            s = s.rstrip('.,!')
    return s

def aligned(parts, tr):
    # A split is allowed only at complete sentences. Exclude abbreviations,
    # merged clauses, shifted punctuation, ambiguous counts and abnormal lengths.
    if not all(re.fullmatch(r'[^.!?]+[.!?]', x) for x in parts): return []
    targets = re.findall(r'[^.!?]+[.!?]', tr)
    if ''.join(targets) != tr or len(parts) != len(targets): return []
    pairs = list(zip(parts, map(str.strip, targets)))
    for src, dst in pairs:
        if not dst or src[-1] != dst[-1] or not .48 <= len(dst)/len(src) <= 1.95: return []
        if len(src.split()) < 3 or len(dst.split()) < 2 or len(src) < 14: return []
        if re.findall(r'\d+',src) != re.findall(r'\d+',dst): return []
        if src[-2:].lower() in ('r.','s.') and len(src.split()[-1])<4: return []
        if src.endswith(('...','-')) or not dst[0].isupper(): return []
    return pairs

def build(out):
    out.mkdir(exist_ok=True, parents=True)
    raw = gzip.decompress(b''.join((ASSET/f'{n:02d}.bin').read_bytes() for n in range(28)))
    assert hashlib.sha256(raw).hexdigest() == DIGEST
    with tempfile.TemporaryDirectory() as tmp:
        p = Path(tmp)/'seed'
        p.write_bytes(raw)
        db = sqlite3.connect(p)
        lines = list(db.execute('select id,en,tr from lines order by id'))
        names = defaultdict(set)
        for i,name in db.execute("""select distinct unit, name from context join speakers using(wave)
                where kind='dialogue' and confidence='high' and name!=''"""):
            if re.fullmatch(r"[A-Z][a-zA-Z.' -]{1,30}",name) and name.lower() not in ('unknown','none','in spanish'):
                names[i].update((name,name.split()[0]))
        db.close()
        bounds = {}
        for row in (ROOT/'timing.tsv').read_text().splitlines():
            i,*cuts = map(int,row.split())
            bounds[i] = cuts
        assert len(lines)==115891 and len(bounds)==10930
        entries = {}
        ambiguous = set()
        speakers = defaultdict(set)
        sources = []
        def add(s,t,kind):
            sources.append((s,t))
            k=key(s)
            if k in entries and entries[k][0]!=t: ambiguous.add(k)
            else: entries.setdefault(k,(t,kind))
            return k
        for i,s,t in lines:
            k=add(s,t,'normalized')
            for name in names[i]:
                if ':' not in s: speakers[k].add(name.lower())
            if i in bounds:
                offsets=[0]+bounds[i]+[len(s)]
                parts=[s[a:b].strip() for a,b in zip(offsets,offsets[1:])]
                assert all(parts)
                add(' '.join(parts),t,'joined')
                for part,target in aligned(parts,t): add(part,target,'segment')
        # Manually reviewed crops from the reference conversation. These are
        # explicit translations, never a match against the longer parent text.
        assert lines[111026][1] == "It's condemned Mami. No one gonna live in that."
        assert lines[111027][1].startswith("Walk away mami! You do not want to mess with M7.")
        for src,tgt in [
            ("It's condemned Mami.", "Mami, o ev oturulacak durumda değil."),
            ("No one gonna live in that.", "Orada kimse yaşamaz."),
            ("Walk away mami!", "Uzak dur Mami!"),
            ("You do not want to mess with M7.", "M7'ye bulaşmak istemezsin."),
            ("Walk away mami! You do not want to mess with M7.", "Uzak dur Mami! M7'ye bulaşmak istemezsin."),
        ]:
            if key(src) not in entries: add(src,tgt,'reviewed')
        # A dropped final question mark is recoverable only for long, unique questions.
        # A written period/exclamation is never redirected to this fallback.
        for k,(t,kind) in list(entries.items()):
            if len(k)>=16 and k.endswith('?') and k.count('?')==1 and k not in ambiguous:
                bare=k[:-1]
                if bare not in entries and bare not in ambiguous and not any(c.isdigit() for c in bare):
                    entries[bare]=(t,'missing_question')
        # A real question can lose its last mark in OCR and land on a
        # statement with a different translation. Reject that derived key,
        # also for a dropped comma or apostrophe. Exact originals still win.
        for src,tgt in sources:
            s = normalize(src)
            for variant in (s.rstrip('.,!?…'), s.replace("'", "", 1), s.replace(",", "", 1)):
                if s == variant: continue
                k = key(variant)
                if k in entries and entries[k][0] != tgt:
                    ambiguous.add(k)
        # Keep a negative entry to prevent a subsequent fuzzy lookup from
        # resurrecting an ambiguous key.
        for k in ambiguous: entries[k]=('', 'conflict')
        side = Path(tmp)/'index.db'
        db=sqlite3.connect(side)
        db.execute('CREATE TABLE aliases(en TEXT PRIMARY KEY,tr TEXT NOT NULL,kind TEXT NOT NULL,names TEXT NOT NULL) WITHOUT ROWID')
        db.executemany('INSERT INTO aliases VALUES(?,?,?,?)', ((k,*v,'|'.join(sorted(speakers.get(k,())))) for k,v in sorted(entries.items())))
        package_keys = add_package(db,lines)
        db.commit()
        print('Index',db.execute('select kind,count(*) from aliases group by kind').fetchall(),'conflicts',len(ambiguous))
        assert db.execute('pragma integrity_check').fetchone()==('ok',)
        db.close()
        # Negative-only bitsets. Non-ASCII keys always fall back to SQLite.
        bits=bytearray(4*131072)
        def mark(s, n):
            if not s.isascii(): return
            h=0
            for c in s: h=(31*h+ord(c))&0xfffff
            bits[n*131072+h//8] |= 1 << (h%8)
        for _,s,_ in lines:
            mark(s,0)
            mark(' '.join(s.lower().replace('’',"'").replace('‘',"'").replace('l','i').replace('rn','m').split()).rstrip('.,!?'),2)
        for k in entries: mark(k,1)
        for k in package_keys: mark(k,3)
        payload=side.read_bytes()
        (out/'gta28.bin').write_bytes(gzip.compress(payload,compresslevel=6,mtime=0))
        (out/'gta28.bits').write_bytes(bits)
        (out/'gta28.sha').write_text(hashlib.sha256(payload).hexdigest()+'\n'+hashlib.sha256(bits).hexdigest())
        print('Index bytes',len(payload),'packed',(out/'gta28.bin').stat().st_size)

if __name__ == '__main__': build(Path(sys.argv[1]))
