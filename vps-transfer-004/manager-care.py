import os,sys,subprocess as sp,shutil,tempfile,json,time,socket,urllib.request as u,sqlite3
from pathlib import Path as P
B=P('/opt/pushok-infra')
DB=P('/var/lib/pushok-stage/pilot.sqlite3')
NAME='pushok-manager-local'
MODEL='qwen2.5:1.5b'
def run(*a,timeout=1200):
 sp.run(a,check=True,timeout=timeout)
def read(*a):
 return sp.check_output(a,text=True,timeout=30).strip()
def check():
 if os.getuid()!=0 or socket.gethostname().split('.')[0]!='vm183730' or ' 48.102.12.59/' not in read('ip','-4','-o','addr') or not DB.is_file():sys.exit('Wrong VPS')
def security():
 f=B/'maintenance.sh'
 text=f.read_text()
 old='--unit=pushok-security-update --property=Type=oneshot --remain-after-exit --no-block'
 new='--unit=pushok-security-update --property=Type=oneshot --collect --no-block'
 unit='pushok-security-update.service'
 state=read('systemctl','show',unit,'-p','SubState','--value')
 if state not in ('dead','exited','failed'):raise RuntimeError('Update busy')
 if state=='exited':run('systemctl','stop',unit)
 if state=='failed':run('systemctl','reset-failed',unit)
 if text.count(old)==1:
  shutil.copy2(f,backup/f.name)
  f.write_text(text.replace(old,new))
  try:run('bash','-n',f)
  except Exception:shutil.copy2(backup/f.name,f);raise
 elif new not in text:raise RuntimeError('Unexpected maintenance script')
 run(f,'maintenance_security_run',timeout=2700)
 run('/usr/bin/python3','-c',"""import apt
c=apt.Cache()
left=[p.name for p in c if p.is_upgradable and any(o.archive.endswith('-security') and o.origin=='Ubuntu' for o in p.candidate.origins)]
print('Ubuntu security candidates',len(left),left)
if left:raise SystemExit(2)
""")
 print('Reboot needed',P('/run/reboot-required').exists())
def llm():
 conf=P('/etc/systemd/system/pushok-stage.service.d/local-manager.conf')
 if conf.exists():raise RuntimeError('Already configured')
 if shutil.disk_usage('/var').free<8*1024**3 or int(P('/proc/meminfo').read_text().split('MemAvailable:')[1].split()[0])<4*1024**2:raise RuntimeError('Insufficient memory or disk')
 port=11439
 with socket.socket() as test:test.bind(('127.0.0.1',port))
 run('docker','pull','ollama/ollama:latest')
 image=read('docker','image','inspect','--format','{{.Id}}','ollama/ollama:latest')
 run('docker','run','-d','--name',NAME,'--restart=unless-stopped','--memory=3g','--cpus=2','--security-opt=no-new-privileges','-e','OLLAMA_NUM_PARALLEL=1','-e','OLLAMA_CONTEXT_LENGTH=2048','-e','OLLAMA_NO_CLOUD=1','-p',f'127.0.0.1:{port}:11434','-v','pushok-manager-models:/root/.ollama',image)
 try:
  for _ in range(30):
   if sp.call(['docker','exec',NAME,'ollama','list'],stdout=sp.DEVNULL,stderr=sp.DEVNULL)==0:break
   time.sleep(1)
  run('docker','exec',NAME,'ollama','pull',MODEL)
  data=dict(model=MODEL,messages=[dict(role='user',content='Ответь одним словом: готов')],max_tokens=20,stream=False)
  req=u.Request(f'http://127.0.0.1:{port}/v1/chat/completions',json.dumps(data).encode(),{'Content-Type':'application/json'})
  for timeout in (120,24):
   with u.urlopen(req,timeout=timeout) as response:
    if not json.load(response)['choices'][0]['message']['content'].strip():raise ValueError()
  conf.write_text(f'[Service]\nEnvironment=PUSHOK_CHAT_MODEL={MODEL} PUSHOK_MODEL_PORT={port}\n')
  run('systemctl','daemon-reload');run('systemctl','restart','pushok-stage')
  run('curl','-fsS','--retry','8','--retry-connrefused','--retry-delay','1','-o','/dev/null','http://127.0.0.1:18787/api/state')
 except BaseException:
  if conf.exists():
   conf.unlink();run('systemctl','daemon-reload');run('systemctl','restart','pushok-stage')
  run('docker','rm','-f',NAME)
  raise
def storage():
 sys.path.insert(0,str(B))
 import integrations as m
 keys='AWS_REGION AWS_BUCKET AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY RESTIC_PASSWORD'.split()
 c=m.config()
 f=B/'integrations.py'
 text=f.read_text()
 old=" rest('backup','--host','vm183730',str(archive))"
 if text.count(old)==1:
  shutil.copy2(f,backup/f.name)
  patched=text.replace(old,""" import sqlite3
 with tempfile.TemporaryDirectory(dir='/var/backups/pushok-infra') as tmp:
  dbpath=P(tmp)/'pilot.sqlite3'
  src=sqlite3.connect('file:/var/lib/pushok-stage/pilot.sqlite3?mode=ro',uri=True)
  dest=sqlite3.connect(dbpath)
  try:
   src.backup(dest)
   if dest.execute('PRAGMA integrity_check').fetchone()[0]!='ok':raise ValueError()
  finally:dest.close();src.close()
  rest('backup','--host','vm183730',str(archive),str(dbpath))""")
  compile(patched,'integrations','exec')
  f.write_text(patched)
 elif 'src.backup(dest)' not in text:raise RuntimeError('Unexpected backup version')
 if not all(c.get(k) for k in keys):
  print('OFFSITE WAITING: no configured S3 repository')
  return False
 run('/usr/bin/python3',f,'offsite_backup')
 run('/usr/bin/python3',f,'offsite_verify')
 return True
if __name__=='__main__':
 os.umask(0o077);check()
 backup=P(tempfile.mkdtemp(dir=B,prefix='before-care-'))
 print('Backup',backup)
 run(B/'tasks.sh','backup_infra')
 if 'pushok-backup.service' in read('systemctl','list-unit-files','pushok-backup.service'):run('systemctl','start','pushok-backup.service')
 failed=False
 for fn in (security,llm,storage):
  try:
   if fn() is not False:print(fn.__name__,'OK',flush=True)
  except Exception as e:failed=True;print(fn.__name__,'FAILED',type(e).__name__,flush=True)
 if failed:sys.exit(1)
