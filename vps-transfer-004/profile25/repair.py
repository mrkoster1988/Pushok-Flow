import os,ast,hashlib,stat,subprocess,tempfile,fcntl,socket,re
from pathlib import Path
def repair(target,backup):
 a=target.read_bytes()
 b=backup.read_bytes()
 if a==b:return 'already clean'
 if a!=b.replace(b'if __name__',b'\n# PUSHOK_ELEMENT_WEB_25_V1\n_legacy_patch25 = patch\n_legacy_request25 = request\n_extra25 = None\n\ndef request(data):\n global _extra25\n _extra25 = None\n if \'profile25\' in data:\n  bundle = data[\'profile25\']\n  need(type(bundle) is dict and set(bundle)=={\'profile.ts\',\'unread.ts\',\'logout.ts\'},\'Expected complete 2.5 modules\')\n  need(all(type(v) is str and v.strip() and len(v.encode())<=60000 and chr(0) not in v for v in bundle.values()),\'Invalid 2.5 module\')\n  _extra25 = dict(bundle)\n  data = {k:v for k,v in data.items() if k!=\'profile25\'}\n try:\n  return _legacy_request25(data)\n finally:\n  _extra25 = None\n\ndef patch(d,release):\n from pathlib import Path\n result = _legacy_patch25(d,release)\n if _extra25 is None:\n  return result\n root = Path(d).resolve()\n targets = [root/s for s in (\'apps/web/src/components/structures/MatrixChat.tsx\',\'src/components/structures/MatrixChat.tsx\',\'components/structures/MatrixChat.tsx\')]\n matches = [p for p in targets if p.is_file() and p.resolve()==p]\n need(len(matches)==1,\'Unknown Element Web source layout\')\n entry = matches[0]\n folder = entry.parent/\'pushok25\'\n folder.mkdir(exist_ok=False)\n for name,src in _extra25.items():\n  with (folder/name).open(\'x\',encoding=\'utf-8\') as out:\n   out.write(src)\n with entry.open(\'a\',encoding=\'utf-8\') as out:\n  for name in (\'profile\',\'unread\',\'logout\'):\n   out.write(chr(10)+\'import "./pushok25/\'+name+\'";\'+chr(10))\n return result\n'+b'if __name__',1):raise SystemExit('Changed updater, left intact')
 mark=b'# PUSHOK_ELEMENT_WEB_25_V1'
 if a.count(mark)!=1 or mark in b:raise SystemExit('Unknown revision')
 i=a.index(mark)-1
 if b[:i]!=a[:i] or not a.endswith(b[i:]) or not b[i:].startswith(b'if __name__'):raise SystemExit('Rollback mismatch')
 compile(b,str(target),'exec')
 st=target.stat()
 with tempfile.NamedTemporaryFile(dir=target.parent,delete=False) as t:
  t.write(b);t.flush();os.fsync(t.fileno())
  os.fchown(t.fileno(),st.st_uid,st.st_gid);os.fchmod(t.fileno(),stat.S_IMODE(st.st_mode))
 p=Path(t.name)
 try:
  if target.read_bytes()!=a:raise SystemExit('Concurrent update')
  os.replace(p,target)
 finally:p.unlink(missing_ok=True)
 if target.read_bytes()!=b:raise SystemExit('Readback failed')
 return 'original restored'
def describe(path):
 tree=ast.parse(path.read_bytes())
 for f in tree.body:
  if not isinstance(f,ast.FunctionDef):continue
  fields=set()
  for v in ast.walk(f):
   if isinstance(v,ast.Subscript) and isinstance(v.value,ast.Name) and isinstance(v.slice,ast.Constant) and re.fullmatch('[a-z_]{1,28}',str(v.slice.value)):
    fields.add(v.value.id+'.'+str(v.slice.value))
   if isinstance(v,ast.Call) and isinstance(v.func,ast.Attribute) and v.func.attr=='get' and isinstance(v.func.value,ast.Name) and v.args and isinstance(v.args[0],ast.Constant) and re.fullmatch('[a-z_]{1,28}',str(v.args[0].value)):
    fields.add(v.func.value.id+'.'+str(v.args[0].value))
  if re.search('web|request|main|release|deploy|dispatch',f.name,re.I) or any(t.startswith(('data.','payload.')) for t in fields):
   print(f.name,' '.join(sorted(fields))[:170])
if __name__=='__main__':
 if os.getuid() or socket.gethostname().split('.')[0]!='vm183730' or ' 48.102.12.59/' not in subprocess.check_output(['ip','-4','-o','addr'],text=True):raise SystemExit('Wrong VPS')
 d=Path('/opt/pushok-infra')
 t=Path('/opt/pushok-owner/updater/elementru.py')
 b=d/'before-ew25-mah7k8xa/elementru.py'
 if not b.exists():
  candidates=list(d.glob('before-ew25-*/elementru.py'))
  if len(candidates)!=1:raise SystemExit('No unique backup')
  b=candidates[0]
 for x in (d,t.parent,t,b,b.parent):
  if x.resolve()!=x or x.stat().st_uid or x.stat().st_mode&0o022:raise SystemExit('Unsafe path')
 with (d/'ew25.lock').open('a') as fd:
  fcntl.flock(fd,fcntl.LOCK_EX)
  print('Admin:',repair(t,b))
 print('Services API fields:')
 describe(d/'guardservice.py')
 print('Web build paths:')
 for x in sorted(d.rglob('*.py')):
  if re.fullmatch('[a-zA-Z0-9_-]*(?:web|ew26)[a-zA-Z0-9_-]*[.]py',x.name,re.I) and not x.is_symlink() and 'before-' not in str(x):print(x.relative_to(d))
