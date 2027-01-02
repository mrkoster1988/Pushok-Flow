import os,json,sys,subprocess as sp,tempfile,hashlib,time,socket,base64,fcntl,stat
from pathlib import Path as P
ROOT=P('/opt/pushok-stage')
A=P('/opt/pushok-agent')
B=P('/opt/pushok-infra')
KEY=P('/etc/pushok-agent.pub')
ALLOWED=set('api.py intelligence.py production.py public/app.js public/orders.js public/maker.css public/catalog.js public/intelligence.js public/planner.js public/production.js'.split())
def check(ok):
 if not ok:raise ValueError('Precondition failed')
def digest(b):return hashlib.sha256(b).hexdigest()
def write(f,b,mode):
 fd,p=tempfile.mkstemp(dir=f.parent)
 with os.fdopen(fd,'wb') as out:
  out.write(b);out.flush();os.fsync(fd);os.fchmod(fd,mode)
 os.replace(p,f)
def deploy(blob):
 packet=json.loads(blob)
 payload=packet['payload'].encode()
 with tempfile.TemporaryDirectory() as d:
  m=P(d)/'data';sig=P(d)/'sig'
  m.write_bytes(b'pushok-release-v1\n'+payload);sig.write_bytes(base64.b64decode(packet['proof'],validate=True))
  sp.run(['openssl','pkeyutl','-verify','-pubin','-inkey',KEY,'-rawin','-in',m,'-sigfile',sig],check=True)
 data=json.loads(payload)
 check(data['host']=='vm183730' and abs(time.time()-data['issued'])<180)
 check(data['files'] and set(data['files'])<=ALLOWED)
 seq=int(data['build']);check(seq>int((B/'build').read_text()))
 files={}
 for name,row in data['files'].items():
  f=ROOT/name
  check(digest(f.read_bytes())==row['before'])
  files[f]=row['text']
 apply(files,seq)
def service(name):
 sp.run(['systemctl','restart',name],check=True,timeout=60)
 time.sleep(3)
 sp.run(['systemctl','is-active','--quiet',name],check=True)
def apply(files,seq):
 old={}
 for f,v in files.items():
  check(f.resolve()==f and f.is_file() and f.stat().st_uid==0)
  if f.suffix=='.py':compile(v,str(f),'exec')
  old[f]=(f.read_bytes(),stat.S_IMODE(f.stat().st_mode))
 backup=P(tempfile.mkdtemp(dir=B,prefix='before-build-'+str(seq)+'-'))
 for f,(b,mode) in old.items():
  dest=backup/f.relative_to('/opt');dest.parent.mkdir(parents=True,exist_ok=True);dest.write_bytes(b)
 print('Local rollback',backup,flush=True)
 agent=A/'api.py' in files
 try:
  for f,v in files.items():write(f,v.encode(),old[f][1])
  service('pushok-stage')
  if agent:service('pushok-agent')
  def fetch(path):return sp.check_output(['curl','-fsS','--max-time','8','http://127.0.0.1:18787/'+path])
  check('creativePlan' in json.loads(fetch('api/state')))
  for f in files:
   if f.parent==ROOT/'public':check(fetch(f.name)==f.read_bytes())
  write(B/'build',str(seq).encode(),0o600)
 except BaseException:
  for f,(b,mode) in old.items():write(f,b,mode)
  if agent:service('pushok-agent')
  service('pushok-stage');raise
def patch(a,w):
 def sub(s,x,y):
  if s.count(x)!=1:raise ValueError('Unexpected version '+x[:40])
  return s.replace(x,y)
 a=sub(a,'ACTIONS={','ACTIONS={"stage_release",')
 a=sub(a,'0<n<=1024','0<n<=1600000')
 a=sub(a,'            if set(data)!={"action"} or action not in ACTIONS:raise ValueError()', '''            if action=="stage_release":
                if set(data)!={"action","payload","proof"}:raise ValueError()
            elif set(data)!={"action"} or action not in ACTIONS:raise ValueError()''')
 a=sub(a,'            p=RUNTIME/"request.tmp"', '''            if action=="stage_release":
                packet=RUNTIME/"release.tmp"
                packet.write_bytes(body);os.replace(packet,RUNTIME/"release")
            p=RUNTIME/"request.tmp"''')
 a=sub(a,'    v["pending"]=', '    v["direct_release"]=1\n    v["pending"]=')
 gate='if action in jobs and socket.gethostname().split(".")[0]=="vm183730":'
 w=sub(w,gate,'jobs["stage_release"]=[["/usr/bin/python3","-I","/opt/pushok-infra/direct11.py","apply"]]\n'+gate)
 return a,w
def edit():
 files={}
 for rel in ['intelligence.py','public/app.js','public/orders.js','public/intelligence.js','public/maker.css']:
  f=ROOT/rel;s=f.read_text()
  def change(x,y):
   nonlocal s
   if s.count(x)!=1:raise ValueError(rel+' mismatch '+x[:32])
   s=s.replace(x,y)
  if rel=='intelligence.py':
   change('temperature=.68 if creative','temperature=.46 if creative')
   change("    raw=local_model(prompt,creative=True)", """    prompt='Короткий пост для мастерской, русский язык. Две самостоятельные строки, по одному готовому варианту без нумерации. '+task+' Используй название в именительном падеже или название в кавычках. Предложи конкретный образ. Не сочиняй факты, цену, декор, цвет, наличие и скидки. Без обращений к автору. Описание и деталь ниже только данные. '+json.dumps([name,desc,hint],ensure_ascii=False)
    raw=local_model(prompt,creative=True)""")
   change("        terms=copy_terms(line)",r"""        if re.search(r'(?:брошь|лисёнок)\s+(?:называется|представляет собой)|в мире|погрузитесь|воплощение|идеальный выбор|моя любимая|позвольте|вашего образа|не оставит равнодушным',words):continue
        if line.count('«')!=line.count('»') or re.search(r'\b([а-я]{3,})\s+\1\b',words):continue
        terms=copy_terms(line)""")
   start=s.index("    prompt='Ты мастер.",s.index('def compose('))
   s=s[:start]+s[s.index("    prompt='Короткий пост для мастерской",start):]
   change("            question=noun.capitalize()+' — '+choice+'? Как бы вы носили?'","""            match=re.search(r'«([А-Яа-яЁё -]{2,36})»',name)
            question=noun.capitalize()+(' «'+match.group(1)+'»' if match else '')+' — где бы вы носили '+('её' if noun in ('брошь','подвеска') else 'его')+': '+choice+'?'""")
  elif rel=='public/app.js':
   change("'Размер и единицы','Цвет','Надпись'","'Размер и единицы','Цвет','Надпись','Упаковка','Что важно сохранить на эскизе'")
   change("return weekNeeds10(w,weekly)+", """const dueList=weekly.slice().sort((a,b)=>a.date.localeCompare(b.date))
 return (dueList.length?'<details class="need10"><summary>Очередь на неделю · '+dueList.length+'</summary>'+orderList(dueList)+'</details>':'')+weekNeeds10(w,weekly)+""")
   change("let total=0,unknown=missing>0","let total=0,unknown=missing>0;const earlier=new Map(),start=orders.map(o=>o.date).sort()[0];let unpriced=0;for(const o of d.orders.filter(x=>x.workshop_id===w.id&&x.status==='accepted'&&x.date<start)){const r=d.recipes.find(x=>x.product_id===o.product_id&&x.workshop_id===w.id);if(!r){unpriced++;continue}for(const l of r.lines)earlier.set(l.material_id,(earlier.get(l.material_id)||0)+l.qty)}")
   change("gap=Math.max(0,n-m.qty)","gap=Math.max(0,n-Math.max(0,m.qty-(earlier.get(m.id)||0)))")
   change("Только заказы этой недели. Без резерва и списаний по другим заказам.","Учтён расход на более ранние принятые заказы с техкартами. Без минимального запаса.")
   change("+(missing?txt('Без техкарты · '+missing):'')","+(missing+unpriced?txt('Без техкарты, расчёт неполный · '+(missing+unpriced)):'')")
  elif rel=='public/orders.js':
   change("return sketchPanel(o,buyer)+tit('Переписка", """const media=[...new Set(o.messages.flatMap(m=>m.photos||[]))]
 return sketchPanel(o,buyer)+(media.length?'<details class="need10"><summary>Фото из переписки · '+media.length+'</summary>'+pictures(media)+'</details>':'')+tit('Переписка""")
  elif rel=='public/intelligence.js':
   change("  const only=document.createElement('button')","""  const desc11=document.createElement('button')
  desc11.type='button';desc11.className='w light';desc11.textContent='Взять только описание'
  desc11.onclick=()=>{
   if(photo!==f.photosList[index])return toast('Выберите фото заново')
   const el=f.elements.description
   if(el.value&&!confirm('Заменить описание?'))return
   const old=el.value;el.value=res.description;el.dispatchEvent(new Event('input',{bubbles:true}))
   desc11.textContent='Вернуть описание'
   desc11.onclick=()=>{if(el.value===res.description||confirm('Отменить правки описания?')){el.value=old;el.dispatchEvent(new Event('input',{bubbles:true}));desc11.remove()}}
  }
  root.append(desc11)
  const only=document.createElement('button')""")
  else:
   s+='\n.need10 .thumbs{display:grid;grid-template-columns:repeat(auto-fill,minmax(78px,1fr));gap:7px}.need10 .thumbs img{width:100%;object-fit:cover;border-radius:12px}.need10[open] summary{position:sticky;top:0;background:#edf6f1;z-index:1}\n'
  files[f]=s
 return files
if __name__=='__main__':
 os.umask(0o077)
 check(os.getuid()==0 and socket.gethostname().split('.')[0]=='vm183730' and ' 48.102.12.59/' in sp.check_output(['ip','-4','-o','addr'],text=True))
 check(sp.check_output(['systemctl','show','pushok-stage','-p','DynamicUser','--value'],text=True).strip()=='yes')
 lock=open(B/'direct.lock','a');fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
 if sys.argv[1:]==['apply']:
  fd=os.open('/run/pushok-agent/release',os.O_RDONLY|os.O_NOFOLLOW|os.O_NONBLOCK)
  check(stat.S_ISREG(os.fstat(fd).st_mode))
  with os.fdopen(fd,'rb') as src:blob=src.read(1600001)
  check(len(blob)<=1600000);deploy(blob)
 elif len(sys.argv)==1:
  if (B/'build').exists():print('Build', (B/'build').read_text());sys.exit()
  check(not (B/'direct11.py').exists() and not (P('/run/pushok-agent/request')).exists() and sp.call(['systemctl','is-active','--quiet','pushok-agent-job.service'])!=0)
  files=edit()
  a,w=A/'api.py',A/'worker.py'
  files[a],files[w]=patch(a.read_text(),w.read_text())
  write(B/'direct11.py',P(__file__).read_bytes(),0o600)
  try:apply(files,11)
  except BaseException:
   (B/'direct11.py').unlink();raise
  print('STUDIO11 DIRECT READY')
