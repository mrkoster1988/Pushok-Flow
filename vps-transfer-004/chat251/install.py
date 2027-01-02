import os,sys,stat,tempfile,hashlib,subprocess,socket,fcntl,json,time,urllib.request
from pathlib import Path
BOOT='dcc15e0a81d93b91ea45d121d7d056f8c25d10b775bfcc430834696763ec1f46'
ADD=b"\n;(()=>{\nif(location.origin!=='https://chat.pushok.shop'||window!==parent||window.pushok251)return\nwindow.pushok251=true\nconst origin='https://market.pushok.shop',client=()=>window.mxMatrixClientPeg?.get()\nlet frame,identity,uid,seen=-1,busy=false,picture,closing=false,last=0\nfunction send(type,data={}){\n frame?.contentWindow?.postMessage({type,...data},origin)\n}\nfunction reset(){\n frame?.remove();frame=null;identity=null;uid=null;seen=-1;picture=undefined\n}\nfunction active(c){\n return c&&client()===c&&identity===c.getUserId()&&!c.isGuest()\n}\nfunction tick(){\n if(closing)return\n const c=client(),id=c?.getUserId()\n if(!active(c))reset()\n if(!id||c.isGuest()||!/^@[^:]+:matrix[.]pushok[.]shop$/.test(id)||!document.body)return\n if(!frame){\n  identity=id\n  frame=document.createElement('iframe')\n  frame.hidden=true;frame.title='\xd0\xa1\xd0\xb2\xd1\x8f\xd0\xb7\xd1\x8c \xd1\x81 \xd0\x9f\xd1\x83\xd1\x88\xd0\xbe\xd0\xba ID';frame.referrerPolicy='no-referrer'\n  frame.src=origin+'/#profile922'\n  frame.onload=()=>{last=0;tick()}\n  document.body.append(frame);return\n }\n const count=c.getRooms().filter(r=>r.getMyMembership()==='join').reduce((n,r)=>n+r.getUnreadNotificationCount(),0)\n if(Number.isSafeInteger(count)&&count>=0&&(Date.now()-last>4500)){\n  send('chat251',{id,count});last=Date.now()\n }\n}\nwindow.addEventListener('message',async e=>{\n const c=client(),v=e.data\n if(!frame||e.source!==frame.contentWindow||e.origin!==origin||!active(c)||!v||identity!==v.id||closing)return\n if(v.type==='exit251'&&uid&&uid===v.uid&&!busy){\n  if(!window.mxDispatcher?.dispatch)return\n  closing=true\n  window.mxDispatcher.dispatch({action:'logout'})\n  for(let i=0;i<60;i++){\n   await new Promise(r=>setTimeout(r,250))\n   if(!client()){send('exitDone251',{uid,id:identity});break}\n  }\n  closing=false;reset();return\n }\n if(v.type!=='card251'||busy||!Number.isSafeInteger(v.uid)||v.uid<=0||uid&&uid!==v.uid||!Number.isSafeInteger(v.rev)||v.rev<0||typeof v.name!=='string'||!v.name.trim()||v.name.length>60||typeof v.picture!=='string'||v.picture.length>180000)return\n uid=v.uid\n if(v.rev<=seen){send('sync251',{uid,id:identity,ok:true});return}\n busy=true\n const attached=frame\n function check(){if(!active(c)||attached!==frame)throw Error('Profile changed')}\n try{\n  const old=await c.getProfileInfo(identity);check()\n  if(v.picture&&v.picture!==picture){\n   const b=Uint8Array.from(atob(v.picture),x=>x.charCodeAt(0))\n   if(b[0]!==255||b[1]!==216||b[2]!==255)throw Error('JPEG')\n   const res=await c.uploadContent(new Blob([b],{type:'image/jpeg'}),{includeFilename:false})\n   check()\n   if(!res.content_uri?.startsWith('mxc://'))throw Error('Upload')\n   await c.setAvatarUrl(res.content_uri);check();picture=v.picture\n  }else if(!v.picture&&picture){\n   await c.setAvatarUrl('');check();picture=''\n  }\n  if(old.displayname!==v.name){await c.setDisplayName(v.name);check()}\n  seen=v.rev\n  send('sync251',{uid,id:identity,ok:true})\n }catch{if(attached===frame)send('sync251',{uid,id:identity,ok:false})}\n finally{busy=false}\n})\nsetInterval(tick,5000)\n})()\n"
URL='https://chat.pushok.shop/bundles/a0d7a2b740eb5624cd32/pushok-boot2.js'
DIR=Path('/opt/pushok-infra')
ROOT=Path('/srv/pushok-web-search1')
HANDLER=DIR/'chat251.py'
DIRECT=DIR/'direct11.py'
HOOK=""" if data.get('channel')=='pushok-chat251':
  sp.run(['/usr/bin/python3','-I','-B','/opt/pushok-infra/chat251.py','action'],input=payload,check=True,timeout=80)
  return
"""
def need(ok,msg):
 if not ok:raise RuntimeError(msg)
def digest(b):return hashlib.sha256(b).hexdigest()
def base(data):
 b=data.removesuffix(ADD)
 need(digest(b)==BOOT,'Different client version')
 return b
def public():
 return urllib.request.urlopen(URL+'?profileCheck='+str(time.time_ns()),timeout=10).read(150000)
def write(p,b,mode):
 with tempfile.NamedTemporaryFile(dir=p.parent,delete=False) as t:
  t.write(b);t.flush();os.fsync(t.fileno());os.fchmod(t.fileno(),mode)
 try:os.replace(t.name,p)
 finally:Path(t.name).unlink(missing_ok=True)
def route(src):
 if HOOK in src:return src
 mark=" if data.get('channel')=='owner-api-v1':"
 need(src.count(mark)==1 and 0<=src.find("'pkeyutl','-verify'")<src.index(mark) and "data=json.loads(payload)" in src[:src.index(mark)],'Unsupported release dispatcher')
 out=src.replace(mark,HOOK+mark)
 compile(out,'direct11.py','exec')
 return out
def safe(p):
 return p.resolve()==p and p.stat().st_uid==0 and not p.stat().st_mode&0o022
def select():
 need(ROOT.is_dir() and safe(ROOT),'Web root unavailable')
 matches=[]
 for p in ROOT.rglob('*.js'):
  if p.is_file() and p.stat().st_size in (27024,27024+len(ADD)) and safe(p) and digest(p.read_bytes().removesuffix(ADD))==BOOT:matches.append(p)
 need(len(matches)==1,'Expected one verified Web Search 2 file, found '+str(len(matches)))
 return matches[0]
def apply(action):
 p=select()
 old=p.read_bytes()
 b=base(old)
 need(public()==old,'Served client differs from disk')
 if action=='check':return
 need(not any(Path(str(p)+ext).exists() for ext in ('.gz','.br','.zst')),'Precompressed client')
 new=b+ADD if action=='enable' else b
 if old==new:return
 mode=stat.S_IMODE(p.stat().st_mode)
 need(p.read_bytes()==old,'Concurrent change')
 write(p,new,mode)
 try:
  need(public()==new,'No change on live site')
 except BaseException:
  if p.read_bytes()==new:write(p,old,mode)
  raise
def main():
 need(os.getuid()==0 and socket.gethostname().split('.')[0]=='vm183730' and ' 48.102.12.59/' in subprocess.check_output(['ip','-4','-o','addr'],text=True),'Wrong VPS')
 need(safe(DIR) and safe(DIRECT),'Permissions')
 with (DIR/'chat251.lock').open('a') as lock:
  fcntl.flock(lock,fcntl.LOCK_EX)
  if sys.argv[1:]==['action']:
   x=json.load(sys.stdin)
   need(set(x)=={'host','issued','channel','action','files'} and x['host']=='vm183730' and x['channel']=='pushok-chat251' and x['files']=={} and abs(time.time()-x['issued'])<180 and x['action'] in ('check','enable','disable'),'Invalid action')
   return apply(x['action'])
  need(len(sys.argv)==1,'Arguments')
  before=DIRECT.read_bytes();after=route(before.decode()).encode()
  mode=stat.S_IMODE(DIRECT.stat().st_mode)
  code=Path(__file__).read_bytes()
  need(not os.path.lexists(HANDLER) or (safe(HANDLER) and HANDLER.read_bytes()==code),'Handler conflict')
  apply('check')
  folder=Path(tempfile.mkdtemp(dir=DIR,prefix='before-chat251-'))
  print('Rollback',folder)
  (folder/'direct11.py').write_bytes(before)
  (folder/'boot.js').write_bytes(select().read_bytes())
  write(HANDLER,code,0o600)
  need(DIRECT.read_bytes()==before,'Concurrent update')
  write(DIRECT,after,mode)
  try:apply('enable')
  except BaseException:
   if DIRECT.read_bytes()==after:write(DIRECT,before,mode)
   raise
  print('CHAT251 WEB VERIFIED')
if __name__=='__main__':main()
