"""Run against the source assets or pass a built APK as the first argument."""
import gzip,hashlib,sqlite3,sys,tempfile,zipfile
from pathlib import Path
root=Path('frontend/modules/ps5-translator/android/src/main/assets')
parts=['gta/%02d.bin'%i for i in range(28)]
if len(sys.argv)>1:
    with zipfile.ZipFile(sys.argv[1]) as z:
        data=b''.join(z.read('assets/'+name) for name in parts)
        hashes=z.read('assets/gta28.sha').decode().splitlines()
        extra=gzip.decompress(z.read('assets/gta28.bin'))
        mask=z.read('assets/gta28.bits')
        assert hashlib.sha256(extra).hexdigest()==hashes[0]
        assert len(mask)==524288 and hashlib.sha256(mask).hexdigest()==hashes[1]
        print('compressed asset bytes',sum(z.getinfo('assets/'+name).compress_size for name in parts))
else:
    data=b''.join((root/name).read_bytes() for name in parts)
raw=gzip.decompress(data)
assert hashlib.sha256(raw).hexdigest()=='c22f277c431a18eb349c5c31583d4f2a1ab8ca9d21cc230f474ef83ed4f0bef2'
with tempfile.TemporaryDirectory() as directory:
    p=Path(directory)/'gta.sqlite'
    p.write_bytes(raw)
    db=sqlite3.connect(p.as_uri()+'?mode=ro',uri=True)
    assert db.execute('pragma integrity_check').fetchone()==('ok',)
    assert db.execute('select count(*),sum(length(en)),sum(trim(tr)="") from lines').fetchone()==(115891,5131729,0)
    assert db.execute('select count(*),count(distinct unit) from context').fetchone()==(138600,115891)
    assert not db.execute('pragma foreign_key_check').fetchall()
    for col in ('en','visual'):
        assert 'INDEX' in db.execute(f'explain query plan select tr from lines where {col}=?',('x',)).fetchone()[-1]
    db.close()
    if len(sys.argv)>1:
        p=Path(directory)/'index.db'
        p.write_bytes(extra)
        with sqlite3.connect(p.as_uri()+'?mode=ro',uri=True) as index:
            assert index.execute('pragma integrity_check').fetchone()==('ok',)
            assert index.execute("select count(*),count(distinct en),sum(trim(tr)='') from pack").fetchone()==(458915,458915,0)
            assert 'PRIMARY KEY' in index.execute('explain query plan select en,tr from pack where k=?',('key',)).fetchone()[-1]
            print('Verified 458915 indexed bilingual sources')
print('GTA archive verified')
