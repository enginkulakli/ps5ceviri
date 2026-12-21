"""Build from the two LeonidaPedia ZIPs, prepared JSONL files and ordered Google results."""
import gzip,json,sqlite3,hashlib,re,zipfile,sys,shutil
from pathlib import Path
def key(x):
    return ' '.join(x.lower().replace('’',"'").replace('‘',"'").replace('l','i').replace('rn','m').split()).rstrip('.,!?')
def records(package,part):
    with zipfile.ZipFile(Path.home()/'Downloads'/('gta6-data-'+package+'.zip')) as z:
        with z.open(part+'.jsonl') as f:yield from map(json.loads,f)
def build(root,translation):
    en=list(map(json.loads,(root/'english.jsonl').open()))
    tr=list(map(json.loads,gzip.open(translation)))
    assert len(en)==len(tr)==115891 and sum(map(len,en))==5131729 and all(t.strip() for t in tr)
    path=root/'gta.sqlite'
    path.unlink(missing_ok=True)
    db=sqlite3.connect(path)
    db.executescript("""
    PRAGMA foreign_keys=ON;
    CREATE TABLE lines(id INTEGER PRIMARY KEY,en TEXT UNIQUE,tr TEXT NOT NULL,visual TEXT NOT NULL);
    CREATE TABLE context(unit INTEGER REFERENCES lines(id),kind TEXT,label TEXT,wave TEXT,conversation TEXT,speaker TEXT,position INTEGER,source_row INTEGER,choice INTEGER);
    CREATE TABLE speakers(wave TEXT,line_id TEXT,name TEXT,listener TEXT,mission TEXT,conversation TEXT,position INTEGER,confidence TEXT);
    """)
    db.executemany('insert into lines values(?,?,?,?)',((i,x,tr[i],key(x)) for i,x in enumerate(en)))
    for s in records('dialogue-script','speakers'):
        db.execute('insert into speakers values(?,?,?,?,?,?,?,?)',tuple(s.get(k) for k in ('wave','line_id','speaker_name','listener','mission','conversation','line_in_conversation','confidence')))
    contexts=list(map(json.loads,(root/'context.jsonl').open()))
    byrow={c['row']:c for c in contexts if c['kind']=='dialogue'}
    for i,x in enumerate(records('dialogue-script','lines')):
        if i in byrow:
            assert x['language']=='american'
            db.execute('insert into context values(?,?,?,?,?,?,?,?,?)',(byrow[i]['unit'],'dialogue',x['label'],x['wave'],x['key'],x['speaker'],None,i,None))
    messages=list(records('ingame-phone','messages'))
    for c in contexts:
        if c['kind']=='dialogue':continue
        x=messages[c['row']]
        label=x['id'] if c['kind']=='message' else x['reply_choices'][c['choice']]['label']
        db.execute('insert into context values(?,?,?,?,?,?,?,?,?)',(c['unit'],c['kind'],label,x['id'],x['thread'],x.get('sender') if c['kind']=='message' else None,x['order'],c['row'],c.get('choice')))
    db.executescript('CREATE INDEX visual_key ON lines(visual);CREATE INDEX unit_key ON context(unit);CREATE INDEX wave_key ON speakers(wave);')
    assert db.execute('select count(*),count(distinct unit) from context').fetchone()==(138600,115891)
    assert db.execute('pragma integrity_check').fetchone()==('ok',)
    db.close()
    with path.open('rb') as src,gzip.GzipFile(str(path)+'.gz',mode='wb',mtime=0,compresslevel=6) as dest:shutil.copyfileobj(src,dest)
    print(path.stat().st_size,Path(str(path)+'.gz').stat().st_size,hashlib.sha256(path.read_bytes()).hexdigest())
if __name__=='__main__':build(Path(sys.argv[1]),sys.argv[2])
