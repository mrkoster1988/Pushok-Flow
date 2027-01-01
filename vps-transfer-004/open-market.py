import os,re,socket,subprocess as sp,tempfile,shutil,json
from pathlib import Path
def edit(s):
 a,sep,b=s.partition('\nmarket.pushok.shop {\n')
 if not sep or s.count(sep)!=1:raise ValueError('market block missing or duplicate')
 block,end,tail=b.partition('\n}')
 if not end or '# market analytics v1' not in block or '127.0.0.1:18787' not in block:raise ValueError('Unexpected market config')
 new,n=re.subn(r'(?m)^[ \t]+(?:basicauth|basic_auth)[ \t]*\{\s*owner[ \t]+[^\s{}]+\s*\}[ \t]*\n','',block)
 if n!=1:raise ValueError('Unexpected auth block')
 return a+sep+new+end+tail
def run(*a):return sp.check_output(a,timeout=25)
def check(host,path,expected):
 h=host+'.pushok.shop'
 raw=run('curl','-sS','--noproxy','*','--max-time','12','--resolve',h+':443:127.0.0.1','-w','\n%{http_code}','https://'+h+path)
 body,code=raw.rsplit(b'\n',1)
 print(h,path,code.decode())
 if int(code)!=expected:raise RuntimeError('Unexpected HTTP status')
 return body
def protected():
 for h in ('studio','admin','analytics','postiz'):check(h,'/',401)
def main():
 os.umask(0o077)
 if os.getuid() or socket.gethostname().split('.')[0]!='vm183730' or b' 48.102.12.59/' not in run('ip','-4','-o','addr'):raise SystemExit('Wrong VPS')
 f=Path('/etc/caddy/Caddyfile')
 if f.is_symlink():raise SystemExit('Unexpected symlink')
 old=f.read_text();new=edit(old)
 protected();check('market','/',401)
 backup=Path(tempfile.mkdtemp(dir='/opt/pushok-infra',prefix='closed-market-'))/'Caddyfile'
 shutil.copy2(f,backup);print('Backup',backup)
 def replace(data):
  fd,tmp=tempfile.mkstemp(dir=f.parent)
  with os.fdopen(fd,'w') as stream:stream.write(data)
  shutil.copymode(f,tmp);os.replace(tmp,f)
  run('systemctl','reload','caddy')
 test=backup.parent/'candidate';test.write_text(new)
 run('caddy','validate','--adapter','caddyfile','--config',str(test))
 if f.read_text()!=old:raise SystemExit('Config changed')
 try:
  replace(new)
  page=check('market','/',200)
  if b'pushok-matomo' not in page or b"trackEvent" not in page:raise ValueError('Missing tracker')
  state=json.loads(check('market','/api/state',200))
  if any(state.get(k) for k in ('user','orders','notifications','team','adLinks','tgQueue','adDrafts','materials','profits')):raise ValueError('Private data in guest state')
  if len(check('market','/matomo.js',200))<1000:raise ValueError('Tracker missing')
  protected()
 except BaseException:
  replace(old);print('ROLLED BACK');raise
 print('MARKET OPEN',len(state['products']),'products')
 run('/usr/bin/python3','/opt/pushok-infra/integrations.py','matomo_report')
 print(json.loads(Path('/run/pushok-integrations.json').read_text())['matomo_report'])
if __name__=='__main__':main()
