import os,sys,stat,tempfile,hashlib,subprocess,socket,fcntl,json,time,urllib.request
from pathlib import Path
BOOT='dcc15e0a81d93b91ea45d121d7d056f8c25d10b775bfcc430834696763ec1f46'
CHANNEL="def extension():\n f=DIR/'mobile954.json'\n if not os.path.lexists(f):return (0,b'')\n need(safe(f) and f.is_file(),'Unsafe UI state')\n a=json.loads(f.read_bytes())\n return (a['build'],a['ui'].encode())\ndef update_ui(pkt):\n global MOBILE\n need(set(pkt)=={'host','issued','channel','action','files'} and pkt['host']=='vm183730' and pkt['channel']=='pushok-chat251' and abs(time.time()-pkt['issued'])<180,'Invalid destination')\n need(isinstance(pkt['files'],dict) and set(pkt['files'])=={'mobile.js'},'Expected mobile.js')\n row=pkt['files']['mobile.js']\n need(type(row)==dict and set(row)=={'before','build','ui'},'Invalid release')\n seq,old_ui=extension()\n need(type(row['build'])==int and seq<row['build']<1000000000,'Old release')\n ui=row['ui']\n need(type(ui)==str and 1<len(ui.encode())<=48000 and ui.startswith(';(()=>{') and ui.rstrip().endswith('})()') and chr(0) not in ui,'Invalid UI module')\n p=select()\n old=p.read_bytes()\n need(old.endswith(MOBILE) and digest(old)==row['before'] and public()==old,'Client changed')\n need(not any(os.path.lexists(str(p)+ext) for ext in ('.gz','.br','.zst')),'Compressed files')\n f=DIR/'mobile954.json'\n prev=f.read_bytes() if f.exists() else None\n folder=Path(tempfile.mkdtemp(dir=DIR,prefix='before-webui-'))\n (folder/'boot.js').write_bytes(old)\n if prev is not None:(folder/'mobile954.json').write_bytes(prev)\n new=old.removesuffix(old_ui)+ui.encode()\n mode=stat.S_IMODE(p.stat().st_mode)\n need(p.read_bytes()==old,'Concurrent change')\n try:\n  write(f,json.dumps(row).encode(),0o600)\n  write(p,new,mode)\n  need(public()==new,'Publication failed')\n except BaseException:\n  if p.read_bytes()==new:write(p,old,mode)\n  if prev is None:f.unlink(missing_ok=True)\n  else:write(f,prev,0o600)\n  raise\n"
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
def public():
 return urllib.request.urlopen(URL+'?profileCheck='+str(time.time_ns()),timeout=10).read(150000)
def write(p,b,mode):
 with tempfile.NamedTemporaryFile(dir=p.parent,delete=False) as t:
  t.write(b);t.flush();os.fsync(t.fileno());os.fchmod(t.fileno(),mode)
 try:os.replace(t.name,p)
 finally:Path(t.name).unlink(missing_ok=True)
def safe(p):
 return p.resolve()==p and p.stat().st_uid==0 and not p.stat().st_mode&0o022
def main():
 need(os.getuid()==0 and socket.gethostname().split('.')[0]=='vm183730' and ' 48.102.12.59/' in subprocess.check_output(['ip','-4','-o','addr'],text=True),'Wrong VPS')
 need(safe(DIR) and safe(DIRECT),'Permissions')
 with (DIR/'chat251.lock').open('a') as lock:
  fcntl.flock(lock,fcntl.LOCK_EX)

  need(len(sys.argv)==1 and safe(HANDLER),'Unexpected installation')
  code=HANDLER.read_bytes()
  need(digest(code)=='4238ea36febf41f373693848cea449774537c81137244fafa84d6cf25c84f7f2','Expected MOBILE953')
  import runpy
  ns=runpy.run_path(str(HANDLER))
  p=ns['select']()
  old=p.read_bytes()
  need(digest(old)=='25333c7f951faad391fa7c2a2a94a608e56732c8a91c8790cdc5802298e3d2a7' and public()==old,'Client changed')
  need(not any(Path(str(p)+ext).exists() for ext in ('.gz','.br','.zst')),'Compressed files')
  source=code.decode()
  dispatch=DIRECT.read_text()
  need(dispatch.count(HOOK)==1 and 0<=dispatch.find("'pkeyutl','-verify'")<dispatch.index(HOOK),"Verified dispatcher required")
  updated=source.replace('def main():',CHANNEL+'\ndef main():\n global MOBILE').replace("   x=json.load(sys.stdin)","   MOBILE+=extension()[1]\n   x=json.load(sys.stdin)\n   if x.get('action')=='publish-ui':return update_ui(x)")
  need('return update_ui(x)' in updated and 'def update_ui(pkt):' in updated,'Channel mismatch')
  need(not os.path.lexists(DIR/'mobile954.json'),'State exists')
  compile(updated,'chat251.py','exec')
  folder=Path(tempfile.mkdtemp(dir=DIR,prefix='before-mobile954-'))
  print('Rollback',folder)
  (folder/'chat251.py').write_bytes(code)
  (folder/'boot.js').write_bytes(old)
  mode=stat.S_IMODE(p.stat().st_mode)
  need(p.read_bytes()==old and HANDLER.read_bytes()==code,'Concurrent change')
  try:
   write(HANDLER,updated.encode(),0o600)
   runpy.run_path(str(HANDLER))['apply']('check')
  except BaseException:
   if HANDLER.read_bytes()==updated.encode():write(HANDLER,code,0o600)
   raise
  print('MOBILE954 SIGNED UI READY')
if __name__=='__main__':main()
