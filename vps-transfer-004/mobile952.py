import os,sys,stat,tempfile,hashlib,subprocess,socket,fcntl,json,time,urllib.request
from pathlib import Path
BOOT='dcc15e0a81d93b91ea45d121d7d056f8c25d10b775bfcc430834696763ec1f46'
EXTRA=b";(()=>{\nif(location.origin!=='https://chat.pushok.shop')return\nconst s=document.createElement('style')\ns.textContent=`@media(max-width:760px){\n.mx_AuthPage:has(.mx_EncryptionCard){overflow:auto!important;padding:8px!important;justify-content:safe center!important}\n.mx_AuthPage:has(.mx_EncryptionCard) :is(.mx_AuthPage_modal,.mx_AuthPage_modalContent,.mx_Dialog_border,.mx_CompleteSecurityBody,.mx_EncryptionCard){width:100%!important;max-width:100%!important;min-width:0!important;margin:0!important;box-sizing:border-box!important;height:auto!important;max-height:none!important}\n.mx_AuthPage_modalContent:has(.mx_EncryptionCard) .mx_Dialog_border{padding:4px!important}\n.mx_CompleteSecurityBody{padding:16px 12px!important}\n.mx_EncryptionCard *{min-width:0!important;max-width:100%!important;box-sizing:border-box;white-space:normal!important;overflow-wrap:anywhere}\n.mx_EncryptionCard h2{font-size:21px!important;line-height:1.25!important}\n.mx_EncryptionCard button{height:auto!important;min-height:46px;padding:10px!important;font-size:15px!important;line-height:1.35!important}\n.mx_EncryptionCard_buttons{gap:10px!important}\n}`\ndocument.head.append(s)\nconst labels=new Map([\n['\xd0\x9f\xd0\xbe\xd0\xb4\xd1\x82\xd0\xb2\xd0\xb5\xd1\x80\xd0\xb4\xd0\xb8\xd1\x82\xd0\xb5 \xd1\x81\xd0\xb2\xd0\xbe\xd1\x8e \xd1\x86\xd0\xb8\xd1\x84\xd1\x80\xd0\xbe\xd0\xb2\xd1\x83\xd1\x8e \xd0\xbb\xd0\xb8\xd1\x87\xd0\xbd\xd0\xbe\xd1\x81\xd1\x82\xd1\x8c','\xd0\x9f\xd0\xbe\xd0\xb4\xd1\x82\xd0\xb2\xd0\xb5\xd1\x80\xd0\xb4\xd0\xb8\xd1\x82\xd0\xb5 \xd0\xb1\xd1\x80\xd0\xb0\xd1\x83\xd0\xb7\xd0\xb5\xd1\x80'],\n['\xd0\x9f\xd0\xbe\xd0\xb4\xd1\x82\xd0\xb2\xd0\xb5\xd1\x80\xd0\xb4\xd0\xb8\xd1\x82\xd0\xb5 \xd1\x8d\xd1\x82\xd0\xbe \xd1\x83\xd1\x81\xd1\x82\xd1\x80\xd0\xbe\xd0\xb9\xd1\x81\xd1\x82\xd0\xb2\xd0\xbe, \xd1\x87\xd1\x82\xd0\xbe\xd0\xb1\xd1\x8b \xd0\xbd\xd0\xb0\xd1\x81\xd1\x82\xd1\x80\xd0\xbe\xd0\xb8\xd1\x82\xd1\x8c \xd0\xb1\xd0\xb5\xd0\xb7\xd0\xbe\xd0\xbf\xd0\xb0\xd1\x81\xd0\xbd\xd1\x8b\xd0\xb9 \xd0\xbe\xd0\xb1\xd0\xbc\xd0\xb5\xd0\xbd \xd1\x81\xd0\xbe\xd0\xbe\xd0\xb1\xd1\x89\xd0\xb5\xd0\xbd\xd0\xb8\xd1\x8f\xd0\xbc\xd0\xb8.','\xd0\x9e\xd1\x82\xd0\xba\xd1\x80\xd0\xbe\xd0\xb9\xd1\x82\xd0\xb5 Element \xd0\xbd\xd0\xb0 \xd1\x83\xd1\x81\xd1\x82\xd1\x80\xd0\xbe\xd0\xb9\xd1\x81\xd1\x82\xd0\xb2\xd0\xb5, \xd0\xb3\xd0\xb4\xd0\xb5 \xd1\x83\xd0\xb6\xd0\xb5 \xd0\xb2\xd0\xbe\xd1\x88\xd0\xbb\xd0\xb8. \xd0\xa1\xd0\xb2\xd0\xb5\xd1\x80\xd1\x8c\xd1\x82\xd0\xb5 \xd0\xba\xd0\xbe\xd0\xb4\xd1\x8b \xd0\xb8\xd0\xbb\xd0\xb8 \xd1\x8d\xd0\xbc\xd0\xbe\xd0\xb4\xd0\xb7\xd0\xb8.'],\n['\xd0\x98\xd1\x81\xd0\xbf\xd0\xbe\xd0\xbb\xd1\x8c\xd0\xb7\xd1\x83\xd0\xb9\xd1\x82\xd0\xb5 \xd0\xb4\xd1\x80\xd1\x83\xd0\xb3\xd0\xbe\xd0\xb5 \xd1\x83\xd1\x81\xd1\x82\xd1\x80\xd0\xbe\xd0\xb9\xd1\x81\xd1\x82\xd0\xb2\xd0\xbe','\xd0\xa1 \xd0\xb4\xd1\x80\xd1\x83\xd0\xb3\xd0\xbe\xd0\xb3\xd0\xbe \xd1\x83\xd1\x81\xd1\x82\xd1\x80\xd0\xbe\xd0\xb9\xd1\x81\xd1\x82\xd0\xb2\xd0\xb0'],\n['\xd0\x98\xd1\x81\xd0\xbf\xd0\xbe\xd0\xbb\xd1\x8c\xd0\xb7\xd1\x83\xd0\xb9\xd1\x82\xd0\xb5 recovery key','\xd0\x92\xd0\xb2\xd0\xb5\xd1\x81\xd1\x82\xd0\xb8 \xd0\xba\xd0\xbb\xd1\x8e\xd1\x87 \xd0\xb2\xd0\xbe\xd1\x81\xd1\x81\xd1\x82\xd0\xb0\xd0\xbd\xd0\xbe\xd0\xb2\xd0\xbb\xd0\xb5\xd0\xbd\xd0\xb8\xd1\x8f'],\n['\xd0\x9d\xd0\xb5 \xd0\xbc\xd0\xbe\xd0\xb6\xd0\xb5\xd1\x82\xd0\xb5 \xd0\xbf\xd0\xbe\xd0\xb4\xd1\x82\xd0\xb2\xd0\xb5\xd1\x80\xd0\xb4\xd0\xb8\xd1\x82\xd1\x8c?','\xd0\x94\xd1\x80\xd1\x83\xd0\xb3\xd0\xb8\xd0\xb5 \xd0\xb2\xd0\xb0\xd1\x80\xd0\xb8\xd0\xb0\xd0\xbd\xd1\x82\xd1\x8b']])\nfunction simplify(){\n const root=document.querySelector('.mx_CompleteSecurityBody .mx_EncryptionCard')\n if(!root)return\n for(const el of root.querySelectorAll('h2,span,button'))for(const t of el.childNodes)if(t.nodeType===3&&labels.has(t.data))t.data=labels.get(t.data)\n}\nnew MutationObserver(simplify).observe(document.documentElement,{subtree:true,childList:true})\nsimplify()\n})()\n"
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
  need(digest(code)=='5383c3681e06bb5a7fe0b5b58ca36d17a1638b755fa9d9f595334d1be68dacfb','Expected MOBILE951')
  import runpy
  ns=runpy.run_path(str(HANDLER))
  p=ns['select']()
  old=p.read_bytes()
  need(digest(old)=='a4087684ce88150cd7874bf6befc6dedbb11143acb0187c5574df315ad9db3f2' and public()==old,'Client changed')
  need(not any(Path(str(p)+ext).exists() for ext in ('.gz','.br','.zst')),'Compressed files')
  new=old+EXTRA
  target='MOBILE='+repr(ns['MOBILE'])
  need(code.decode().count(target)==1,'Handler changed')
  updated=code.decode().replace(target,'MOBILE='+repr(ns['MOBILE']+EXTRA))
  compile(updated,'chat251.py','exec')
  folder=Path(tempfile.mkdtemp(dir=DIR,prefix='before-mobile952-'))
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
  print('MOBILE952 WEB VERIFIED')
if __name__=='__main__':main()
