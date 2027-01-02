import os,sys,stat,tempfile,hashlib,subprocess,socket,fcntl,json,time,urllib.request
from pathlib import Path
BOOT='dcc15e0a81d93b91ea45d121d7d056f8c25d10b775bfcc430834696763ec1f46'
EXTRA=b';(()=>{\nif(location.origin!==\'https://chat.pushok.shop\'||parent!==window||window.mobile953)return\nwindow.mobile953=true\nconst mq=matchMedia(\'(max-width:760px)\'),doc=document,root=doc.documentElement\nconst style=doc.createElement(\'style\')\nstyle.textContent=`\n#nav953{display:none}\n@media(max-width:760px){\nhtml[data-view953] .mx_MatrixChat_wrapper{height:calc(100dvh - 48px - env(safe-area-inset-top))!important;margin-top:calc(48px + env(safe-area-inset-top))}\nhtml[data-view953] #nav953{position:fixed;inset:0 0 auto;z-index:5;display:flex;align-items:center;gap:8px;background:var(--cpd-color-bg-canvas-default,#fff);color:var(--cpd-color-text-primary,#183733);padding-top:env(safe-area-inset-top);font:600 17px system-ui;height:48px;box-sizing:content-box;border-bottom:1px solid #8883}\n#nav953 button{background:transparent;color:inherit;width:48px;height:48px;border:none;font-size:23px}\nhtml[data-view953] .mx_MatrixChat>div:has(>#left-panel)>:is(.mx_Separator,.mx_SpacePanel),\nhtml[data-view953=chats] #left-panel~[data-panel],\nhtml[data-view953=room] #left-panel{display:none!important}\nhtml[data-view953=chats][data-menu953] .mx_MatrixChat>div:has(>#left-panel)>.mx_SpacePanel{display:flex!important}\nhtml[data-view953=chats] #left-panel,html[data-view953=room] #left-panel~[data-panel]{flex:1 1 0%!important;min-width:0!important;overflow:hidden!important}\nhtml[data-view953] .mx_MessageComposer{box-sizing:border-box!important;max-width:100%!important}html[data-view953] .mx_MessageComposer_wrapper{min-width:0!important;flex:1!important}\nhtml[data-view953] .mx_RoomHeader{overflow-x:auto;scrollbar-width:none}\nhtml[data-view953] #left-panel [aria-label^="\xd0\x9e\xd1\x82\xd0\xba\xd1\x80\xd1\x8b\xd1\x82\xd1\x8c \xd0\xba\xd0\xbe\xd0\xbc\xd0\xbd\xd0\xb0\xd1\x82\xd1\x83"]{min-height:48px}\n}`\ndoc.head.append(style)\nconst bar=doc.createElement(\'div\'),btn=doc.createElement(\'button\'),title=doc.createElement(\'span\')\nbar.id=\'nav953\';bar.append(btn,title)\nlet frame,restored=null,manual=false,prev=\'\',screen=\'\'\nfunction restore(){if(restored){restored.inert=true;restored=null}}\nfunction paint(){\n frame=0\n const left=doc.querySelector(\'.mx_MatrixChat #left-panel\')\n if(!mq.matches||!left||!left.parentElement.querySelector(\'.mx_SpacePanel\')||!/^#\\/(home|room(?:\\/.*)?)$/.test(location.hash)){\n  restore();delete root.dataset.view953;delete root.dataset.menu953;bar.remove();screen=\'\';return\n }\n for(const p of doc.querySelectorAll(\'[data-floating-ui-portal]\')){\n  if(p.innerText?.startsWith(\'\xd0\x97\xd0\xbd\xd0\xb0\xd0\xba\xd0\xbe\xd0\xbc\xd1\x81\xd1\x82\xd0\xb2\xd0\xbe \xd1\x81 \xd1\x80\xd0\xb0\xd0\xb7\xd0\xb4\xd0\xb5\xd0\xbb\xd0\xb0\xd0\xbc\xd0\xb8\\n\')){\n   const ok=p.querySelector(\'button\')\n   if(ok?.innerText===\'\xd0\x9e\xd0\x9a\'&&!ok.dataset.done953){ok.dataset.done953=\'1\';ok.click()}\n  }\n }\n if(!bar.isConnected)doc.body.append(bar)\n if(prev!==location.hash){manual=false;prev=location.hash;delete root.dataset.menu953}\n const room=!manual&&location.hash.startsWith(\'#/room/\')\n if(room)restore()\n else if(left.inert){restored=left;left.inert=false}\n const view=room?\'room\':\'chats\'\n if(screen===view)return\n screen=view;root.dataset.view953=view\n btn.textContent=room?\'\xe2\x86\x90\':\'\xe2\x98\xb0\';btn.ariaLabel=room?\'\xd0\x9a \xd1\x81\xd0\xbf\xd0\xb8\xd1\x81\xd0\xba\xd1\x83 \xd1\x87\xd0\xb0\xd1\x82\xd0\xbe\xd0\xb2\':\'\xd0\x9c\xd0\xb5\xd0\xbd\xd1\x8e\'\n title.textContent=room?\'\xd0\xa7\xd0\xb0\xd1\x82\xd1\x8b\':\'\xd0\xa1\xd0\xbe\xd0\xbe\xd0\xb1\xd1\x89\xd0\xb5\xd0\xbd\xd0\xb8\xd1\x8f\'\n}\nfunction schedule(){if(!frame)frame=requestAnimationFrame(paint)}\nbtn.onclick=()=>{if(screen===\'room\'){manual=true;schedule()}else root.toggleAttribute(\'data-menu953\')}\ndoc.addEventListener(\'click\',e=>{\n if(screen!==\'chats\'||!e.target.closest(\'#left-panel [role=option]\')||e.target.closest(\'[aria-label="\xd0\xa4\xd0\xb8\xd0\xbb\xd1\x8c\xd1\x82\xd1\x80\xd1\x8b \xd0\xba\xd0\xbe\xd0\xbc\xd0\xbd\xd0\xb0\xd1\x82"]\'))return\n const item=e.target.closest(\'[role=option]\')\n if(item.ariaLabel?.startsWith(\'\xd0\x9e\xd1\x82\xd0\xba\xd1\x80\xd1\x8b\xd1\x82\xd1\x8c \xd0\xba\xd0\xbe\xd0\xbc\xd0\xbd\xd0\xb0\xd1\x82\xd1\x83 \')||item.getAttribute(\'aria-selected\')===\'true\'){\n  delete root.dataset.menu953\n  if(item.getAttribute(\'aria-selected\')===\'true\'){manual=false;schedule()}\n }\n},true)\nnew MutationObserver(schedule).observe(root,{childList:true,subtree:true,attributes:true,attributeFilter:[\'inert\']})\naddEventListener(\'hashchange\',schedule);mq.addEventListener(\'change\',schedule);schedule()\n})()\n'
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
  need(digest(code)=='e650eb3738095c604abf3f4fc65f9b10957a2f0a2ff062ffe7eae4285ea37617','Expected MOBILE952')
  import runpy
  ns=runpy.run_path(str(HANDLER))
  p=ns['select']()
  old=p.read_bytes()
  need(digest(old)=='1ca9fda6aa24f9c1b2141d7f9cfab34670896d8bbc5854897a897475faaddc0e' and public()==old,'Client changed')
  need(not any(Path(str(p)+ext).exists() for ext in ('.gz','.br','.zst')),'Compressed files')
  new=old+EXTRA
  target='MOBILE='+repr(ns['MOBILE'])
  need(code.decode().count(target)==1,'Handler changed')
  updated=code.decode().replace(target,'MOBILE='+repr(ns['MOBILE']+EXTRA))
  compile(updated,'chat251.py','exec')
  folder=Path(tempfile.mkdtemp(dir=DIR,prefix='before-mobile953-'))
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
  print('MOBILE953 WEB VERIFIED')
if __name__=='__main__':main()
