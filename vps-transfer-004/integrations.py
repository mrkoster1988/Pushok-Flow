#!/usr/bin/python3
import os,sys,subprocess as sp,json,tempfile,time,socket,urllib.request as u,urllib.parse as p,urllib.error as e,getpass,re,shutil,base64,fcntl
from pathlib import Path as P
os.umask(0o077)
B=P('/opt/pushok-infra'); D=B/'postiz'; C=P('/etc/pushok-infra/integrations.json'); A=P('/opt/pushok-agent'); F=B/'integrations.py'; R=P('/run/pushok-integrations.json')
actions=('apps_check','matomo_setup','matomo_report','postiz_channels','postiz_apply','offsite_backup','offsite_verify')
def run(*args,timeout=100,env=None):
 return sp.check_output(args,stderr=sp.DEVNULL,timeout=timeout,env=env).decode()
def put(f,data,mode=0o600):
 fd,n=tempfile.mkstemp(dir=f.parent)
 with os.fdopen(fd,'w') as w:w.write(data)
 os.chmod(n,mode);os.replace(n,f)
def config():
 return json.loads(C.read_text()) if C.exists() else {}
def setup():
 c=config()
 for key in ('MATOMO_TOKEN','POSTIZ_KEY','TELEGRAM_TOKEN','INSTAGRAM_APP_ID','INSTAGRAM_APP_SECRET','AWS_REGION','AWS_BUCKET','AWS_ACCESS_KEY_ID','AWS_SECRET_ACCESS_KEY','RESTIC_PASSWORD'):
  value=getpass.getpass(key+' [Enter = skip/keep]: ').strip()
  if value:
   if not re.fullmatch(r'[!-~]{1,512}',value):raise ValueError(key)
   if key=='TELEGRAM_TOKEN' and input('Confirm @pushok_shop_bot is unused elsewhere by typing NEW: ')!='NEW':continue
   c[key]=value
 put(C,json.dumps(c))
class Local(u.HTTPRedirectHandler):
 def redirect_request(self,*a):return None
def api(port,path,fields=None,key=None):
 headers={'Host':'analytics.pushok.shop' if port==18081 else 'postiz.pushok.shop','X-Forwarded-Proto':'https'}
 if key:headers['Authorization']=key
 req=u.Request('http://127.0.0.1:'+str(port)+path,p.urlencode(fields).encode() if fields else None,headers)
 with u.build_opener(u.ProxyHandler({}),Local()).open(req,timeout=12) as res:
  data=json.loads(res.read(2000000))
  if isinstance(data,dict) and data.get('result')=='error':raise ValueError()
  return data
def matomo(c,setup):
 def call(method,**kw):return api(18081,'/index.php',dict(module='API',format='JSON',method=method,token_auth=c['MATOMO_TOKEN'],**kw))
 url='https://market.pushok.shop'
 sites=call('SitesManager.getSitesWithAdminAccess')
 if not isinstance(sites,list):raise ValueError()
 ids=[int(s['idsite']) for s in sites if s['main_url'].rstrip('/')==url]
 if not ids and setup:ids=[int(call('SitesManager.addSite',siteName='Pushok Market',**{'urls[0]':url})['value'])]
 if not ids:return {'site':'missing'}
 return {'site':ids[0],'visits_today':int(call('VisitsSummary.getVisits',idSite=ids[0],period='day',date='today')['value'])}
def channels(c):
 data=api(4007,'/api/public/v1/integrations',key=c['POSTIZ_KEY'])
 if not isinstance(data,list):raise ValueError()
 return {k:sum(1 for x in data if x.get('identifier')==k and not x.get('disabled')) for k in ('telegram','instagram','instagram-standalone')}
def apply(c):
 vals={}
 if c.get('TELEGRAM_TOKEN'):
  token=c['TELEGRAM_TOKEN']
  if not re.fullmatch(r'[0-9]+:[A-Za-z0-9_-]+',token):raise ValueError()
  op=u.build_opener(u.ProxyHandler({}),Local())
  def bot(method):
   with op.open('https://api.telegram.org/bot'+token+'/'+method,timeout=12) as r:return json.load(r)['result']
  if bot('getMe')['username'].lower()!='pushok_shop_bot' or bot('getWebhookInfo')['url']:raise ValueError()
  vals.update(TELEGRAM_TOKEN=token,TELEGRAM_BOT_NAME='pushok_shop_bot')
 if c.get('INSTAGRAM_APP_ID') and c.get('INSTAGRAM_APP_SECRET'):
  vals.update({k:c[k] for k in ('INSTAGRAM_APP_ID','INSTAGRAM_APP_SECRET')})
 if not vals or any('$' in v for v in vals.values()):raise ValueError()
 f=D/'compose.override.yaml'
 old=f.read_text() if f.exists() else None
 marker='# Pushok integrations v1\n'
 if old and not old.startswith(marker):raise ValueError()
 cmd=('docker','compose','--project-directory',str(D),'-p','pushok-postiz')
 def up():run(*cmd,'up','-d','--no-deps','--wait','--wait-timeout','180','postiz',timeout=220)
 put(f,marker+json.dumps({'services':{'postiz':{'environment':vals}}}))
 try:
  run(*cmd,'config','-q');up()
 except Exception:
  if old is None:f.unlink()
  else:put(f,old)
  up();raise
 return {'telegram_configured':'TELEGRAM_TOKEN' in vals,'instagram_configured':'INSTAGRAM_APP_ID' in vals}
def backup(c,verify):
 region=c['AWS_REGION'];bucket=c['AWS_BUCKET']
 if not re.fullmatch('[a-z]{2}-[a-z]+-[0-9]+',region) or not re.fullmatch('[a-z0-9][a-z0-9-]{2,62}',bucket) or len(c['RESTIC_PASSWORD'])<20:raise ValueError()
 env={k:c[k] for k in ('AWS_ACCESS_KEY_ID','AWS_SECRET_ACCESS_KEY','AWS_REGION','RESTIC_PASSWORD')}
 env.update(PATH='/usr/bin:/bin',HOME='/root',RESTIC_REPOSITORY='s3:https://s3.'+region+'.amazonaws.com/'+bucket+'/pushok-vm183730')
 def rest(*args):return run('/usr/bin/restic','--no-cache',*args,env=env,timeout=320)
 if verify:rest('check','--read-data-subset=5%');return 'checked_5_percent'
 run(str(B/'tasks.sh'),'backup_infra',timeout=150)
 archive=max(P('/var/backups/pushok-infra').glob('databases-*.tar.gz'))
 run('gzip','-t',str(archive))
 try:rest('snapshots','--json')
 except sp.CalledProcessError:rest('init')
 rest('backup','--host','vm183730',str(archive))
 if not json.loads(rest('snapshots','--json','--path',str(archive))):raise ValueError()
 unit=P('/etc/systemd/system/pushok-offsite.service')
 timer=unit.with_suffix('.timer')
 if not timer.exists() and not unit.exists():
  put(unit,"[Unit]\nDescription=Pushok encrypted database backup\n[Service]\nType=oneshot\nExecStart=/usr/bin/python3 /opt/pushok-infra/integrations.py offsite_backup\n",0o644)
  put(timer,"[Unit]\nDescription=Daily Pushok S3 backup\n[Timer]\nOnCalendar=*-*-* 04:35:00 UTC\nPersistent=true\n[Install]\nWantedBy=timers.target\n",0o644)
  run('systemctl','daemon-reload')
 if 'Description=Daily Pushok S3 backup' not in timer.read_text():raise ValueError()
 if 'INVOCATION_ID' not in os.environ or not sp.call(['systemctl','is-enabled','--quiet',timer.name])==0:run('systemctl','enable','--now',timer.name)
 return 'database_archive_uploaded' 
def task(a):
 lock=open(B/'integrations.lock','a');fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
 c=config();state=json.loads(R.read_text()) if R.exists() else {}
 try:
  if a=='apps_check':
   out={'keys_present':sorted(c.keys()),'restic':bool(shutil.which('restic'))}
   for port,k in [(18081,'matomo'),(4007,'postiz')]:
    out[k]=run('curl','-s','--max-time','10','-o','/dev/null','-w','%{http_code}',f'http://127.0.0.1:{port}/')
  elif a.startswith('matomo_'):out=matomo(c,a=='matomo_setup')
  elif a=='postiz_channels':out=channels(c)
  elif a=='postiz_apply':out=apply(c)
  else:out=backup(c,a=='offsite_verify')
  result={'ok':True,'data':out}
 except Exception as err:
  result={'ok':False,'error':type(err).__name__}
  if isinstance(err,e.HTTPError):result['http']=err.code
 result['time']=int(time.time());state[a]=result;put(R,json.dumps(state),0o644)
 if not result['ok']:sys.exit(1)
def patch(s,t):
 anchor='    v["pending"]=(RUNTIME/"request").exists()'
 gate='if action in jobs and socket.gethostname().split(".")[0]=="vm183730":'
 if s.count(anchor)!=1 or s.count('ACTIONS={')!=1 or t.count(gate)!=1:raise ValueError()
 s=s.replace('ACTIONS={','ACTIONS={'+','.join(map(repr,actions))+',').replace(anchor,'    try:v["integrations"]=json.loads(Path("/run/pushok-integrations.json").read_text())\n    except Exception:v["integrations"]={}\n'+anchor)
 t=t.replace(gate,'for name in '+repr(actions)+':\n    jobs[name]=[["/usr/bin/python3","/opt/pushok-infra/integrations.py",name]]\n'+gate)
 compile(s,'api','exec');compile(t,'worker','exec');return s,t
def install():
 if F.exists() or not (B/'maintenance.sh').exists() or sp.call(['systemctl','is-active','--quiet','pushok-agent-job.service'])==0:raise ValueError()
 files=[A/'api.py',A/'worker.py'];old=[f.read_text() for f in files];new=patch(*old)
 if not shutil.which('restic'):run('apt-get','install','-y','--no-install-recommends','restic',timeout=300)
 for f,v in zip(files,old):put(B/(f.name+'.before-integrations'),v)
 put(F,P(__file__).read_text(),0o700)
 try:
  task('apps_check')
  for f,v in zip(files,new):put(f,v,0o644)
  run('systemctl','restart','pushok-agent.service');time.sleep(2);run('systemctl','is-active','pushok-agent.service')
 except BaseException:
  for f,v in zip(files,old):put(f,v,0o644)
  F.unlink();run('systemctl','restart','pushok-agent.service');raise
 print('PUSHOK INTEGRATIONS READY vm183730',flush=True)
 if sys.stdin.isatty() and input('Configure secrets now? [y/N] ').lower()=='y':setup();task('apps_check')
if __name__=='__main__':
 if os.getuid()!=0 or socket.gethostname().split('.')[0]!='vm183730' or ' 48.102.12.59/' not in run('ip','-4','-o','addr','show'):sys.exit('Wrong VPS')
 a=sys.argv[1]
 if a=='install':install()
 elif a=='setup':setup();task('apps_check')
 elif a in actions:task(a)
 else:sys.exit(2)
