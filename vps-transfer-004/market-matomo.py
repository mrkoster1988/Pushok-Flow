import os,sys,socket,subprocess as sp,getpass,json,tempfile,re,shutil
from pathlib import Path
os.umask(0o077)
def edit(s):
 start='\nmarket.pushok.shop {\n'
 if s.count(start)!=1:sys.exit('Unexpected market block')
 a,b=s.split(start);body,end=b.split('\n}',1)
 if 'basicauth {' not in body:sys.exit('Missing market authentication')
 if '# market analytics v1' in body:return s
 old='    reverse_proxy 127.0.0.1:18787'
 if body.count(old)!=1:sys.exit('Unexpected market proxy')
 return a+start+body.replace(old,'''    # market analytics v1
    @marketTracker path /matomo.js /matomo.php
    handle @marketTracker {
        reverse_proxy 127.0.0.1:18081 {
            header_up Host analytics.pushok.shop
            header_up -Authorization
            header_up -Cookie
            header_up -Referer
            header_down -Set-Cookie
        }
    }
    handle {
        reverse_proxy 127.0.0.1:18787
    }''')+'\n}'+end
def track(html,site):
 if '<!-- pushok-matomo -->' in html:return html
 if '_paq' in html or 'matomo.js' in html:sys.exit('Existing tracker')
 return html+'''
<!-- pushok-matomo -->
<script>
if(location.hostname==="market.pushok.shop" && navigator.doNotTrack!=="1" && !navigator.globalPrivacyControl){
window._paq=[['disableCookies'],['setTrackerUrl','/matomo.php'],['setSiteId','SITEID'],['setCustomUrl',location.origin+'/'],['setReferrerUrl',''],['setDocumentTitle','Pushok Market'],['trackPageView']];
const tracker=document.createElement('script');tracker.src='/matomo.js';tracker.async=true;tracker.referrerPolicy='no-referrer';document.head.appendChild(tracker);
}
</script>
'''.replace('SITEID',str(int(site)))
def main():
 if os.getuid()!=0 or socket.gethostname().split('.')[0]!='vm183730' or ' 48.102.12.59/' not in sp.check_output(['ip','-4','-o','addr'],text=True):sys.exit('Wrong VPS')
 sys.path.insert(0,'/opt/pushok-infra')
 import integrations as m
 cf=Path('/etc/caddy/Caddyfile');page=Path('/opt/pushok-stage/public/index.html')
 old=cf.read_text();html=page.read_text();new=edit(old)
 c=m.config()
 if not c.get('MATOMO_TOKEN'):
  token=getpass.getpass('MATOMO_TOKEN: ').strip()
  if not re.fullmatch('[!-~]{16,512}',token):sys.exit('Token missing or invalid')
  c['MATOMO_TOKEN']=token
  m.put(m.C,json.dumps(c))
 m.task('apps_check')
 try:info=m.matomo(c,True)
 except Exception as err:sys.exit('Matomo API: '+type(err).__name__+'; verify token permissions')
 updated=track(html,info['site'])
 backup=Path(tempfile.mkdtemp(dir='/opt/pushok-infra',prefix='before-market-'))
 for f in (cf,page):shutil.copy2(f,backup/f.name)
 print('Backup',backup)
 test=backup/'check';test.write_text(new)
 sp.run(['caddy','validate','--adapter','caddyfile','--config',str(test)],check=True)
 def reload():sp.run(['systemctl','reload','caddy'],check=True)
 try:
  m.put(cf,new,cf.stat().st_mode&0o777);reload()
  for path in ('matomo.js','matomo.php'):
   code=m.run('curl','--noproxy','*','--resolve','market.pushok.shop:443:127.0.0.1','-sS','-o','/dev/null','-w','%{http_code}','https://market.pushok.shop/'+path)
   if code!='401':raise RuntimeError('Unexpected public access')
  m.put(page,updated,page.stat().st_mode&0o777)
 except BaseException:
  for f in (cf,page):shutil.copy2(backup/f.name,f)
  reload();raise
 m.task('matomo_report')
 print('MARKET MATOMO READY',info['site'])
if __name__=='__main__':main()
