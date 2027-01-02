import os,sys,stat,tempfile,hashlib,subprocess,socket,fcntl,json,time,urllib.request
from pathlib import Path
BOOT='dcc15e0a81d93b91ea45d121d7d056f8c25d10b775bfcc430834696763ec1f46'
MOBILE=b";(()=>{\n if(location.origin!=='https://chat.pushok.shop'||window!==parent)return\n const style=document.createElement('style')\n style.textContent=`@media(max-width:760px){\n html,body,#matrixchat{max-width:100vw;height:100dvh}\n .mx_AuthPage,.mx_AuthPage_modal,.mx_AuthBody{min-width:0!important;max-width:100vw!important;box-sizing:border-box}\n .mx_AuthBody{padding-inline:16px!important}\n .mx_Login_fullWidthButton,.mx_RoomTile{min-height:46px}\n .mx_RoomHeader,.mx_MessageComposer{padding-inline:8px!important}\n .mx_MessageComposer{padding-bottom:max(6px,env(safe-area-inset-bottom))!important}\n .mx_MessageComposer [contenteditable],textarea,input[type=text]{font-size:16px!important}\n .mx_RoomView,.mx_RoomView_body,.mx_MatrixChat,.mx_MainSplit,.mx_MessageComposer_wrapper{min-width:0!important}\n .mx_Dialog{max-width:calc(100vw - 24px)!important;max-height:90dvh;overflow:auto;box-sizing:border-box}\n .mx_EventTile_body{overflow-wrap:anywhere}\n }`\n document.head.append(style)\n if(location.search||!['','#','#/','#/login'].includes(location.hash))return\n const key='pushok.login951'\n try{if(Date.now()-Number(sessionStorage.getItem(key))<180000)return}catch{return}\n const path=location.href\n const observer=new MutationObserver(()=>{\n  if(location.search||!['','#','#/','#/login'].includes(location.hash)||window.mxMatrixClientPeg?.get()?.getUserId()){observer.disconnect();return}\n  const el=document.querySelector('button.mx_Login_fullWidthButton')\n  if(!el||el.disabled||!el.offsetWidth||!['\xd0\x9f\xd1\x80\xd0\xbe\xd0\xb4\xd0\xbe\xd0\xbb\xd0\xb6\xd0\xb8\xd1\x82\xd1\x8c','Continue'].includes(el.textContent.trim())||!document.body.innerText.includes('matrix.pushok.shop'))return\n  observer.disconnect()\n  try{sessionStorage.setItem(key,String(Date.now()))}catch{return}\n  el.click()\n })\n observer.observe(document.documentElement,{childList:true,subtree:true,attributes:true,attributeFilter:['disabled']})\n setTimeout(()=>observer.disconnect(),90000)\n})()\n"
RULE=b'if((e||t)&&"true"!==sessionStorage.getItem("skip_mobile_redirect"))return void(window.location.href="mobile_guide/")'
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
def safe(p):
 return p.resolve()==p and p.stat().st_uid==0 and not p.stat().st_mode&0o022
def main():
 need(os.getuid()==0 and socket.gethostname().split('.')[0]=='vm183730' and ' 48.102.12.59/' in subprocess.check_output(['ip','-4','-o','addr'],text=True),'Wrong VPS')
 need(safe(DIR) and safe(DIRECT),'Permissions')
 with (DIR/'chat251.lock').open('a') as lock:
  fcntl.flock(lock,fcntl.LOCK_EX)

  need(len(sys.argv)==1 and safe(HANDLER),'Unexpected installation')
  code=HANDLER.read_bytes()
  need(digest(code)=='bf1c8b01a60d290e49995ebe3db44f5735257b7879e72e1e62c99bfc32802853','Expected CHAT251')
  import runpy
  ns=runpy.run_path(str(HANDLER))
  p=ns['select']()
  old=p.read_bytes()
  need(digest(old)=='c521d6e41c6e3f48d2a2d929e3d029c66714557df0aaeccb0095a982e718a990' and public()==old,'Client changed')
  need(not any(Path(str(p)+ext).exists() for ext in ('.gz','.br','.zst')),'Compressed files')
  new=old.replace(RULE,b'')+MOBILE
  need(digest(new)=='a4087684ce88150cd7874bf6befc6dedbb11143acb0187c5574df315ad9db3f2','Build mismatch')
  extra='\nMOBILE='+repr(MOBILE)+'\nRULE='+repr(RULE)+'\ndef normalize951(b):\n return (b.removesuffix(MOBILE).replace(MARK, RULE+MARK,1) if b.endswith(MOBILE) else b)\n'
  marker=old.split(RULE)[1][:60]
  need(new.count(marker)==1,'Unknown entry')
  extra+='MARK='+repr(marker)+'\n'
  updated=code.decode().replace('def base(data):',extra+'def base(data):').replace('b=data.removesuffix(ADD)','b=normalize951(data).removesuffix(ADD)').replace('27024+len(ADD))','27024+len(ADD)-len(RULE)+len(MOBILE))').replace('digest(p.read_bytes().removesuffix(ADD))','digest(normalize951(p.read_bytes()).removesuffix(ADD))').replace('new=b+ADD if','new=b.replace(RULE,b"")+ADD+MOBILE if')
  compile(updated,'chat251.py','exec')
  folder=Path(tempfile.mkdtemp(dir=DIR,prefix='before-mobile951-'))
  print('Rollback',folder)
  (folder/'chat251.py').write_bytes(code)
  (folder/'boot.js').write_bytes(old)
  mode=stat.S_IMODE(p.stat().st_mode)
  need(p.read_bytes()==old and HANDLER.read_bytes()==code,'Concurrent change')
  try:
   write(p,new,mode)
   write(HANDLER,updated.encode(),0o600)
   runpy.run_path(str(HANDLER))['apply']('check')
  except BaseException:
   if p.read_bytes()==new:write(p,old,mode)
   if HANDLER.read_bytes()==updated.encode():write(HANDLER,code,0o600)
   raise
  print('MOBILE951 WEB VERIFIED')
if __name__=='__main__':main()
