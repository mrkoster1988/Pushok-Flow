"""Activate optional signed Element Web UI modules on the Pushok host."""
import ast, fcntl, hashlib, os, socket, stat, subprocess, tempfile
from pathlib import Path
MARK='# PUSHOK_ELEMENT_WEB_25_V1'
ADD='''
# PUSHOK_ELEMENT_WEB_25_V1
_legacy_patch25 = patch
_legacy_request25 = request
_extra25 = None

def request(data):
 global _extra25
 _extra25 = None
 if 'profile25' in data:
  bundle = data['profile25']
  need(type(bundle) is dict and set(bundle)=={'profile.ts','unread.ts','logout.ts'},'Expected complete 2.5 modules')
  need(all(type(v) is str and v.strip() and len(v.encode())<=60000 and chr(0) not in v for v in bundle.values()),'Invalid 2.5 module')
  _extra25 = dict(bundle)
  data = {k:v for k,v in data.items() if k!='profile25'}
 try:
  return _legacy_request25(data)
 finally:
  _extra25 = None

def patch(d,release):
 from pathlib import Path
 result = _legacy_patch25(d,release)
 if _extra25 is None:
  return result
 root = Path(d).resolve()
 targets = [root/s for s in ('apps/web/src/components/structures/MatrixChat.tsx','src/components/structures/MatrixChat.tsx','components/structures/MatrixChat.tsx')]
 matches = [p for p in targets if p.is_file() and p.resolve()==p]
 need(len(matches)==1,'Unknown Element Web source layout')
 entry = matches[0]
 folder = entry.parent/'pushok25'
 folder.mkdir(exist_ok=False)
 for name,src in _extra25.items():
  with (folder/name).open('x',encoding='utf-8') as out:
   out.write(src)
 with entry.open('a',encoding='utf-8') as out:
  for name in ('profile','unread','logout'):
   out.write(chr(10)+'import "./pushok25/'+name+'";'+chr(10))
 return result
'''
def upgrade(s):
 tree=ast.parse(s)
 if MARK in s:
  if s.count(ADD)!=1: raise ValueError('Different extension already installed')
  return s
 defs={x.name:x for x in tree.body if isinstance(x,ast.FunctionDef)}
 for name,n in [('patch',2),('request',1),('original',1)]:
  if name not in defs or len(defs[name].args.args)!=n: raise ValueError('Unexpected '+name)
 tail=tree.body[-1]
 if not isinstance(tail,ast.If) or ast.unparse(tail.test)!="__name__ == '__main__'" or 'request(json.load(sys.stdin))' not in ast.unparse(tail): raise ValueError('Unexpected entry point')
 if not all(x in ast.unparse(defs['request']) for x in ['search.ts','roles.tsx','original(data)']): raise ValueError('Unknown search API')
 i=sum(map(len,s.splitlines(True)[:tail.lineno-1]))
 out=s[:i]+ADD+s[i:]
 compile(out,'elementru.py','exec')
 return out
def install():
 if os.getuid()!=0 or socket.gethostname().split('.')[0]!='vm183730' or ' 48.102.12.59/' not in subprocess.check_output(['ip','-4','-o','addr'],text=True): raise SystemExit('Wrong VPS or user')
 base=Path('/opt/pushok-infra')
 target=Path('/opt/pushok-owner/updater/elementru.py')
 direct=base/'direct11.py'
 for p in [base,target.parent,target,direct]:
  if p.resolve()!=p or p.stat().st_uid or p.stat().st_mode&0o022: raise SystemExit('Unexpected path permissions')
 with (base/'ew25.lock').open('a') as lock:
  fcntl.flock(lock,fcntl.LOCK_EX)
  route=direct.read_text()
  if not (0<=route.find("'pkeyutl','-verify'")<route.find("data.get('channel')=='element-ru-v1'") and str(target) in route): raise SystemExit('Check signed routing')
  s=target.read_text()
  updated=upgrade(s)
  if s!=updated:
   old=target.stat()
   backup=Path(tempfile.mkdtemp(dir=base,prefix='before-ew25-'))/target.name
   backup.write_bytes(s.encode())
   os.chmod(backup,stat.S_IMODE(old.st_mode))
   print('Local rollback',backup)
   with tempfile.NamedTemporaryFile(dir=target.parent,delete=False) as t:
    t.write(updated.encode());t.flush();os.fsync(t.fileno())
    os.fchown(t.fileno(),old.st_uid,old.st_gid);os.fchmod(t.fileno(),stat.S_IMODE(old.st_mode))
   tmp=Path(t.name)
   try:
    if target.read_text()!=s: raise RuntimeError('Concurrent update')
    os.replace(tmp,target)
    if target.read_text()!=updated: raise RuntimeError('Verification failed')
   finally: tmp.unlink(missing_ok=True)
  print('Element Web API 2.5 installed',hashlib.sha256(updated.encode()).hexdigest()[:16])
  for f in ast.parse(s).body:
   if isinstance(f,ast.FunctionDef) and f.name in ('original','patch'):
    print(f.name, sorted({ast.unparse(c.func)[:45] for c in ast.walk(f) if isinstance(c,ast.Call)})[:24])
    for node in ast.walk(f):
     if isinstance(node,ast.Call) and ast.unparse(node.func) in ('need','main','basepatch'):
      print(ast.unparse(node)[:170])
if __name__=='__main__': install()
