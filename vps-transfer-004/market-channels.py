"""Pushok 004 additive workshop migration. No credentials or external posting."""
import hashlib, os, shutil, socket, subprocess as sp, tempfile, time
from pathlib import Path
sql="""
    db.execute(""" + "'''" + """CREATE TABLE IF NOT EXISTS ad_cabinets(
        workshop_id INTEGER PRIMARY KEY REFERENCES workshops(id) ON DELETE CASCADE,
        created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
        workspace TEXT UNIQUE)""" + "''')" + """
    db.execute('''CREATE TABLE IF NOT EXISTS ad_drafts(
        id INTEGER PRIMARY KEY, workshop_id INTEGER NOT NULL REFERENCES ad_cabinets ON DELETE CASCADE,
        channel TEXT NOT NULL CHECK(channel IN ('telegram','instagram')),
        body TEXT NOT NULL, created_at TEXT DEFAULT CURRENT_TIMESTAMP)''')
    db.execute('CREATE INDEX IF NOT EXISTS ad_by_shop ON ad_drafts(workshop_id,id)')
    db.execute('''CREATE TRIGGER IF NOT EXISTS ad_new AFTER INSERT ON workshops BEGIN
        INSERT INTO ad_cabinets(workshop_id) VALUES(NEW.id); END''')
    db.execute('''INSERT OR IGNORE INTO ad_cabinets(workshop_id) SELECT id FROM workshops''')
"""
handler="""
    if path == '/api/ad-drafts':
        wid = number(data, 'workshop_id')
        require(uid, 401, 'Войдите в аккаунт')
        require(db.execute('SELECT 1 FROM workshops WHERE owner_id=? AND id=?',(uid,wid)).fetchone(),
                403, 'Только для владельца')
        channel = field(data, 'channel', 16)
        require(channel in ('telegram','instagram'))
        body = field(data, 'body', 2200)
        db.execute('INSERT INTO ad_drafts(workshop_id,channel,body) VALUES(?,?,?)',(wid,channel,body))
        return True
"""
state="""
        'adCabinets': [r[0] for r in db.execute('SELECT c.workshop_id FROM ad_cabinets c JOIN workshops w ON w.id=c.workshop_id WHERE w.owner_id=?',(uid,))],
        'adDrafts': [dict(r) for r in db.execute('SELECT a.* FROM ad_drafts a JOIN workshops w ON a.workshop_id=w.id WHERE w.owner_id=? ORDER BY a.id DESC',(uid,))],
"""
ui="""
function adBox(w){
 if(!d.adCabinets?.includes(w.id))return ''
 const rows=d.adDrafts.filter(x=>x.workshop_id===w.id)
 return tit('Рекламный кабинет')+sub('Черновики видны только вам. Отправка в соцсети отключена.')+
 form('ad-drafts','<label>Канал<select name="channel"><option value="telegram">Telegram</option><option value="instagram">Instagram</option></select></label><textarea name="body" required maxlength="2200" placeholder="Текст публикации"></textarea>','Сохранить черновик')+
 rows.map(x=>panel(sub((x.channel==='telegram'?'Telegram':'Instagram')+' · '+esc(x.created_at)+' UTC')+socialCopy(x.body),'#f4f1ff')).join('')
}
"""
def patch(root):
    py,js=root/'social.py',root/'public/social.js'
    for f,h in [(py,'cdc3b0f1e2231571cc30d58db789c83aa67931f317ede53d9fa288941522a710'),(js,'ffa483f554766e822dbeb69afbe17c4810b8bd1bed93b88b8b34a9451a0b0884')]:
        if hashlib.sha256(f.read_bytes()).hexdigest()!=h:raise SystemExit('Version mismatch: '+f.name)
    s=py.read_text().replace('def init(db):','def init(db):'+sql).replace('def mutate(db, uid, path, data):','def mutate(db, uid, path, data):'+handler).replace('    return {\n','    return {\n'+state,1)
    compile(s,str(py),'exec')
    j=js.read_text().replace('function socialAds(w){',ui+'function socialAds(w){').replace('return tit(esc(w.name))+panel','return tit(esc(w.name))+adBox(w)+panel').replace("if(action==='favorites'){","if(action==='ad-drafts'){data.workshop_id=Number(route()[1])}else if(action==='favorites'){")
    if j.count('adBox(w)')!=2 or j.count("action==='ad-drafts'")!=1:raise SystemExit('Unexpected UI')
    return {py:s,js:j}
extra="""
    db.execute('''CREATE TABLE IF NOT EXISTS ad_links(
      workshop_id INTEGER NOT NULL REFERENCES workshops(id) ON DELETE CASCADE,
      owner_id INTEGER NOT NULL, provider TEXT NOT NULL, remote TEXT NOT NULL UNIQUE,
      label TEXT NOT NULL, PRIMARY KEY(workshop_id,provider))''')
"""
logic="""
    if path in ('/api/ad-link','/api/ad-unlink'):
        wid=number(data,'workshop_id')
        require(uid and db.execute('SELECT 1 FROM workshops WHERE owner_id=? AND id=?',(uid,wid)).fetchone(),403,'Только владелец мастерской')
        provider=field(data,'provider',20)
        require(provider in ('telegram','instagram'))
        if path=='/api/ad-unlink':
            db.execute('DELETE FROM ad_links WHERE workshop_id=? AND provider=? AND owner_id=?',(wid,provider,uid))
            return True
        import urllib.request as ur,json
        key=field(data,'key',512)
        require(key.isascii() and key.isprintable())
        class NoRedirect(ur.HTTPRedirectHandler):
            def redirect_request(self,*args):return None
        try:
            req=ur.Request('http://127.0.0.1:4007/api/public/v1/integrations',headers={'Authorization':key,'Host':'postiz.pushok.shop','X-Forwarded-Proto':'https'})
            with ur.build_opener(ur.ProxyHandler({}),NoRedirect()).open(req,timeout=4) as res:
                items=json.loads(res.read(1000000))
            choices=[x for x in items if x.get('identifier') in ([provider] if provider=='telegram' else ['instagram','instagram-standalone']) and not x.get('disabled') and not x.get('refreshNeeded') and x.get('id')]
        except Exception:
            require(False,400,'Проверьте личный API-ключ Postiz и доступность сервиса')
        wanted=str(data.get('account','')).strip().lstrip('@').casefold()
        if wanted:choices=[x for x in choices if wanted in [str(x.get(k) or '').strip().lstrip('@').casefold() for k in ('name','profile','id')]]
        require(len(choices)==1,400,'Добавьте канал в Postiz и укажите точное имя или ID одного канала')
        x=choices[0];rid=str(x['id'])
        require(not db.execute('SELECT 1 FROM ad_links WHERE remote=? AND (workshop_id<>? OR owner_id<>?)',(rid,wid,uid)).fetchone(),409,'Канал уже привязан')
        db.execute('INSERT INTO ad_links VALUES(?,?,?,?,?) ON CONFLICT(workshop_id,provider) DO UPDATE SET remote=excluded.remote,label=excluded.label,owner_id=excluded.owner_id',(wid,uid,provider,rid,str(x.get('name') or x.get('profile') or rid)[:100]))
        return True
"""
links="""
        'adLinks':[dict(x) for x in db.execute('SELECT l.workshop_id,l.provider,l.label FROM ad_links l JOIN workshops w ON w.id=l.workshop_id WHERE l.owner_id=? AND w.owner_id=?',(uid,uid))],
"""
jslinks="""
function adChannels(w){
 return '<p>Добавьте канал в своём <a href="https://postiz.pushok.shop/" target="_blank" rel="noopener noreferrer">Postiz</a>, затем подтвердите его личным ключом. Пушок не сохраняет ключ.</p>'+['telegram','instagram'].map(p=>{
 const x=d.adLinks?.find(v=>v.workshop_id===w.id&&v.provider===p)
 const name=p==='telegram'?'Telegram':'Instagram'
 const hidden='<input type="hidden" name="provider" value="'+p+'"><input type="hidden" name="workshop_id" value="'+w.id+'">'
 return panel('<strong>'+name+'</strong>'+(x?form('ad-unlink',hidden+'<p>'+esc(x.label)+'</p>','Отвязать от мастерской'):'<details><summary>Подключить '+name+'</summary>'+form('ad-link',hidden+'<label>Имя или ID канала, если их несколько<input name="account"></label><label>Личный API-ключ Postiz<input type="password" name="key" autocomplete="off" required maxlength="512"></label>','Проверить и привязать')+'</details>'))
 }).join('')
}
"""
def changes(root):
 py=root/'social.py';js=root/'public/social.js';api=root/'api.py'
 if 'CREATE TABLE IF NOT EXISTS ad_cabinets' in py.read_text():s,j=py.read_text(),js.read_text()
 else:
  base=patch(root);s,j=base[py],base[js]
 def once(t,a,b):
  if t.count(a)!=1:raise ValueError(a)
  return t.replace(a,b)
 if 'CREATE TABLE IF NOT EXISTS ad_links' not in s:
  for a,b in [('def init(db):',extra),('def mutate(db, uid, path, data):',logic),('    return {\n',links)]:s=once(s,a,a+b)
  j=jslinks+once(j,"tit('Рекламный кабинет')+","tit('Рекламный кабинет')+adChannels(w)+")
  j=once(j,"if(action==='ad-drafts'){","if(action==='ad-link'||action==='ad-unlink'){data.workshop_id=Number(data.workshop_id);if(f.elements.key)f.elements.key.value=''}else if(action==='ad-drafts'){")
 t=api.read_text()
 if 'market.pushok.shop' not in t:
  t=once(t,'origin == "http://" + self.headers.get("Host", "")','origin == ("https://" if self.headers.get("Host") in ("market.pushok.shop","studio.pushok.shop","admin.pushok.shop") else "http://") + self.headers.get("Host", "")')
  t=once(t,'in ("localhost", "127.0.0.1")','in ("localhost", "127.0.0.1","market.pushok.shop","studio.pushok.shop","admin.pushok.shop")')
 for v in (s,t):compile(v,'stage','exec')
 return {py:s,js:j,api:t}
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
def install():
 if os.getuid()!=0 or socket.gethostname().split('.')[0]!='vm183730' or ' 48.102.12.59/' not in sp.check_output(['ip','-4','-o','addr'],text=True):sys.exit('Wrong VPS')
 sys.path.insert(0,'/opt/pushok-infra')
 import integrations as m,base64,secrets,urllib.parse
 root=Path('/opt/pushok-stage')
 files=changes(root)
 cf=Path('/etc/caddy/Caddyfile');page=root/'public/index.html'
 c=m.config();site=m.matomo(c,False)['site']
 if site!=2:sys.exit('Unexpected site')
 files[cf]=edit(cf.read_text())
 files[page]=track(page.read_text(),site).replace("['trackPageView']","['trackPageView'],['trackEvent','Market','Open']").replace('</html>\n<!-- pushok-matomo -->','\n<!-- pushok-matomo -->')
 if not files[page].strip().endswith('</html>'):files[page]+='</html>'
 backup=Path(tempfile.mkdtemp(dir='/opt/pushok-infra',prefix='before-channels-'))
 for f in files:shutil.copy2(f,backup/f.name)
 print('Backup',backup,flush=True)
 test=backup/'check';test.write_text(files[cf])
 sp.run(['caddy','validate','--adapter','caddyfile','--config',str(test)],check=True)
 m.run('/opt/pushok-infra/tasks.sh','backup_infra',timeout=200)
 auth=base64.b64encode(('owner:'+Path('/etc/pushok-infra/web-password').read_text().strip()).encode()).decode()
 def fetch(path):
  return sp.check_output(['curl','-fsS','--max-time','12','--noproxy','*','--resolve','market.pushok.shop:443:127.0.0.1','-K','-','https://market.pushok.shop/'+path],input=('header = "Authorization: Basic '+auth+'"\n').encode())
 def restart():
  m.run('systemctl','restart','pushok-stage.service');time.sleep(3);m.run('systemctl','reload','caddy')
 try:
  for f,v in files.items():m.put(f,v,f.stat().st_mode&0o777)
  restart()
  if b'pushok-matomo' not in fetch('') or b'adChannels' not in fetch('social.js') or len(fetch('matomo.js'))<1000 or 'adLinks' not in json.loads(fetch('api/state')):raise RuntimeError('Smoke test')
  for path in ('matomo.js','matomo.php'):
   if m.run('curl','--noproxy','*','--resolve','market.pushok.shop:443:127.0.0.1','-sS','-o','/dev/null','-w','%{http_code}','https://market.pushok.shop/'+path)!='401':raise RuntimeError('Access check')
 except BaseException:
  for f in files:shutil.copy2(backup/f.name,f)
  restart();raise
 print('CABINETS READY')
 marker='PushokTest'+secrets.token_hex(6)
 fetch('matomo.php?'+urllib.parse.urlencode(dict(idsite=site,rec=1,apiv=1,url='https://market.pushok.shop/',e_c='Diagnostics',e_a='Install',e_n=marker,rand=secrets.token_hex(6),send_image=0)))
 for i in range(4):
  time.sleep(3)
  rows=m.api(18081,'/index.php',dict(module='API',method='Live.getLastVisitsDetails',format='JSON',idSite=site,filter_limit=25,token_auth=c['MATOMO_TOKEN']))
  if any(a.get('eventName')==marker for row in rows for a in row.get('actionDetails',[])):
   print('MATOMO EVENT VERIFIED',marker);break
 else:print('MATOMO EVENT NOT VERIFIED')
 m.task('matomo_report')
if __name__=='__main__':install()
