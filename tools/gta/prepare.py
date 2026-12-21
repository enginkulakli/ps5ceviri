import re,json,zipfile,collections
from pathlib import Path
def read(name,part):
 z=zipfile.ZipFile(Path.home()/'Downloads'/('gta6-data-'+name+'.zip'))
 return map(json.loads,z.open(part+'.jsonl'))
def clean(x):
 return ' '.join(re.sub(r'~(?:sl|tone|t|m|rp|lr|COLOR_PURPLE)(?::[^~]*)?~','',x.replace('~n~',' '),flags=re.I).split())
sp=collections.defaultdict(list)
for i,x in enumerate(read('dialogue-script','speakers')):sp[x['wave']].append(i)
units={};counts=collections.Counter();f=open('context.jsonl','w')
def add(kind,i,raw,**data):
 t=clean(raw or '')
 if not any(c.isalpha() for c in t):counts[kind]+=1;return
 idx=units.setdefault(t,len(units))
 print(json.dumps(dict(kind=kind,row=i,unit=idx,**data)),file=f)
def report():
 n=sum(map(len,units));print(len(units),n,n*.00002,n*977.50/964438,counts)
for i,x in enumerate(read('dialogue-script','lines')):
 if x['language']=='american':add('dialogue',i,x['text'],speakers=sp[x['wave']])
report()
m=list(read('ingame-phone','messages'))
for i,x in enumerate(m):add('message',i,x['text'].get('en-US'))
report()
for i,x in enumerate(m):
 for j,y in enumerate(x['reply_choices'] or []):add('option',i,y['text'].get('en-US'),choice=j)
report()
with open('english.jsonl','w') as out:
 for x in units: print(json.dumps(x,ensure_ascii=False),file=out)
