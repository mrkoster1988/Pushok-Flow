import os,sys,hashlib,shutil,tempfile,subprocess as sp,socket,json,time
from pathlib import Path
logic=r'''
def connect_channel(db,uid,session,host,data):
    import json,secrets,time,re,urllib.parse as p,urllib.request as u
    from pathlib import Path
    wid=number(data,'workshop_id')
    require(uid and db.execute("SELECT 1 FROM workshops WHERE id=? AND owner_id=?",(wid,uid)).fetchone(),403,'Только владелец мастерской')
    provider=field(data,'provider',20)
    require(provider in ('telegram','instagram'))
    k=(wid,uid,provider,session)
    now=int(time.time())
    creds=Path(os.environ.get('CREDENTIALS_DIRECTORY','/nonexistent'))/'channels'
    cfg=json.loads(creds.read_text()) if creds.is_file() else {}
    redirect='https://'+host+'/ig.html'
    require(host in ('market.pushok.shop','studio.pushok.shop','admin.pushok.shop'),403,'Откройте кабинет через HTTPS')
    if provider=='instagram':
        require(cfg.get('INSTAGRAM_APP_ID') and cfg.get('INSTAGRAM_APP_SECRET'),503,'Владелец Пушка ещё не подключил приложение Meta')
    else:require(cfg.get('TELEGRAM_TOKEN'),503,'Бот пока недоступен')
    if data.get('step')=='start':
        nonce=secrets.token_urlsafe(24)
        db.execute('DELETE FROM ad_pending WHERE expires<=? OR (wid=? AND provider=?)',(now,wid,provider))
        db.execute('INSERT INTO ad_pending VALUES(?,?,?,?,?,?)',(*k,nonce,now+600))
        if provider=='telegram':return {'challenge':'Pushok-'+nonce}
        return {'url':'https://www.instagram.com/oauth/authorize?'+p.urlencode(dict(client_id=cfg['INSTAGRAM_APP_ID'],redirect_uri=redirect,response_type='code',scope='instagram_business_basic',state=nonce,enable_fb_login='0',force_authentication='1'))}
    row=db.execute('SELECT nonce FROM ad_pending WHERE wid=? AND uid=? AND provider=? AND session=? AND expires>?',(*k,now)).fetchone()
    require(row,400,'Начните подключение заново')
    nonce=row[0]
    class Stop(u.HTTPRedirectHandler):
        def redirect_request(self,*a):return None
    def call(url,**kw):
        try:
            with u.build_opener(u.ProxyHandler({}),Stop()).open(url,p.urlencode(kw).encode() if kw else None,timeout=5) as r:
                return json.loads(r.read(256000))
        except Exception:require(False,400,'Сервис не подтвердил подключение. Проверьте права и повторите.')
    if provider=='telegram':
        account=field(data,'account',36)
        require(re.fullmatch(r'@[a-zA-Z0-9_]{5,32}|-100[0-9]{6,17}',account),400,'Укажите @имя или ID канала')
        bot='https://api.telegram.org/bot'+cfg['TELEGRAM_TOKEN']+'/'
        chat=call(bot+'getChat',chat_id=account).get('result',{})
        require(chat.get('type')=='channel' and 'Pushok-'+nonce in chat.get('description','').split(),400,'Добавьте код отдельной строкой в описание канала')
        rid=str(chat['id']);label=chat.get('title',account)
        rights=call(bot+'getChatMember',chat_id=rid,user_id=cfg['TELEGRAM_TOKEN'].split(':')[0]).get('result',{})
        require(rights.get('can_post_messages') and rights.get('user',{}).get('username','').lower()=='pushok_shop_bot',403,'Назначьте @pushok_shop_bot администратором с правом публикации')
    else:
        require(data.get('state')==nonce,403,'Повторите вход в Instagram')
        auth=call('https://api.instagram.com/oauth/access_token',client_id=cfg['INSTAGRAM_APP_ID'],client_secret=cfg['INSTAGRAM_APP_SECRET'],grant_type='authorization_code',redirect_uri=redirect,code=field(data,'code',4096))
        require(auth.get('access_token') and auth.get('user_id'),400,'Instagram не подтвердил профиль')
        rid=str(auth['user_id']);label='Instagram · '+rid
    rid=provider+':'+rid
    require(not db.execute('SELECT 1 FROM ad_links WHERE remote=? AND workshop_id<>?',(rid,wid)).fetchone(),409,'Канал уже привязан')
    db.execute('INSERT INTO ad_links VALUES(?,?,?,?,?) ON CONFLICT(workshop_id,provider) DO UPDATE SET remote=excluded.remote,label=excluded.label,owner_id=excluded.owner_id',(wid,uid,provider,rid,label[:100]))
    db.execute('DELETE FROM ad_pending WHERE wid=? AND provider=?',(wid,provider))
    return {'connected':True}
'''
ui=r'''
function adChannels(w){
 return ['telegram','instagram'].map(p=>{
 const x=d.adLinks?.find(v=>v.workshop_id===w.id&&v.provider===p)
 const name=p==='telegram'?'Telegram':'Instagram'
 const hidden='<input type="hidden" name="provider" value="'+p+'"><input type="hidden" name="workshop_id" value="'+w.id+'">'
 return panel('<strong>'+name+'</strong>'+(x?form('ad-unlink',hidden+'<p>'+esc(x.label)+'</p>','Отвязать от мастерской'):form('channel',hidden+'<input type="hidden" name="step" value="start"><div class="steps"></div><p role="status"></p>','Подключить '+name)))
 }).join('')
}
async function connectChannel(f,data){
 const b=f.querySelector('button'),msg=f.querySelector('[role=status]')
 b.disabled=true;msg.textContent='Проверяем…'
 try{
 const r=await fetch('/api/channel',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({...data,workshop_id:Number(data.workshop_id)})})
 const v=await r.json();if(!r.ok)throw Error(v.error)
 if(v.url){sessionStorage.setItem('igWorkshop',data.workshop_id);location.assign(v.url);return}
 if(v.challenge){
 f.elements.step.value='verify'
 f.querySelector('.steps').innerHTML='<p>Дайте @pushok_shop_bot право публиковать сообщения. На 10 минут добавьте в описание своего канала отдельную строку:</p><code style="overflow-wrap:anywhere;user-select:all">'+esc(v.challenge)+'</code><label>Канал<input required name="account" placeholder="@имя или ID канала"></label>'
 b.textContent='Проверить канал';msg.textContent='После проверки удалите код из описания.';return}
 await request();toast('Канал подключён. Код можно удалить.')
 }catch(err){msg.textContent=err.message}finally{b.disabled=false}
}
'''
callback="""<!doctype html><meta charset=utf-8><meta name=referrer content=no-referrer><meta name=viewport content="width=device-width, initial-scale=1"><p>Проверяем Instagram…</p><script>
const q=new URLSearchParams(location.search),w=Number(sessionStorage.getItem('igWorkshop'))
history.replaceState(null,'','/ig.html')
fetch('/api/channel',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({workshop_id:w,provider:'instagram',step:'verify',state:q.get('state'),code:q.get('code')})}).then(r=>r.json()).then(v=>{if(!v.connected)throw Error(v.error);location.replace('/#ads/'+w)}).catch(e=>document.querySelector('p').textContent=e.message||'Повторите подключение')
</script>"""
def patch(root):
 a,s,j=[root/x for x in ('api.py','social.py','public/social.js')]
 for f,h in zip((a,s,j),('af8879a1a7dcde6cb3b83b309e7438ee355d63bab4e4b72f7687c4deda99c0ec','ff799f825565aba11d3f32f0ce8ab952d1d9209b15cef1e290d9f3cdcfafc92b','9a2bf2eeca239b5bf82a047df51e1f1194bcddec38a768781b9dfb2dfd416171')):
  if hashlib.sha256(f.read_bytes()).hexdigest()!=h:raise RuntimeError('Version mismatch '+str(f))
 t=s.read_text();t=t[:t.index('        import urllib.request as ur')]+t[t.index("    if path == '/api/ad-drafts'"):]
 t=t.replace("if path in ('/api/ad-link','/api/ad-unlink'):","if path=='/api/ad-unlink':").replace('def init(db):',"""def init(db):
    db.execute('CREATE TABLE IF NOT EXISTS ad_pending(wid INTEGER,uid INTEGER,provider TEXT,session TEXT,nonce TEXT,expires INTEGER,PRIMARY KEY(wid,provider))')""")+logic
 v=a.read_text().replace('                if path == "/api/assistant":\n                    result = intelligence.prepare','''                if path == "/api/channel":
                    result=social.connect_channel(db,uid,old,self.headers.get("Host"),data)
                elif path == "/api/assistant":
                    result = intelligence.prepare''')
 z=ui+j.read_text().split('// Community features',1)[1].split('\n',1)[1]
 z=z.replace("if(action==='ad-link'||action==='ad-unlink'){","if(action==='channel'){connectChannel(f,data);return true}else if(action==='ad-unlink'){")
 compile(t,'social','exec');compile(v,'api','exec')
 return {a:v,s:t,j:z,root/'public/ig.html':callback}
def install():
 os.umask(0o077)
 if os.getuid() or socket.gethostname().split('.')[0]!='vm183730' or ' 48.102.12.59/' not in sp.check_output(['ip','-4','-o','addr'],text=True):sys.exit('Wrong VPS')
 sys.path.insert(0,'/opt/pushok-infra')
 import integrations as m
 root=Path('/opt/pushok-stage');unit='pushok-stage.service'
 sec=Path('/etc/pushok-infra/channel-credentials.json')
 drop=Path('/etc/systemd/system/pushok-stage.service.d/channels.conf')
 cfg={k:v for k,v in m.config().items() if k in ('TELEGRAM_TOKEN','INSTAGRAM_APP_ID','INSTAGRAM_APP_SECRET')}
 if not cfg.get('TELEGRAM_TOKEN'):sys.exit('Missing bot')
 files=patch(root)
 api=root/'api.py'
 files[api]=files[api].replace('    def do_GET(self):','''    def log_request(self,*args,**kw):
        if not self.path.startswith('/ig.html'):super().log_request(*args,**kw)
    def do_GET(self):''')
 if drop.exists() or sec.exists() or (root/'public/ig.html').exists():sys.exit('Already installed or conflict')
 drop.parent.mkdir(exist_ok=True,mode=0o755)
 files[sec]=json.dumps(cfg);files[drop]='[Service]\nLoadCredential=channels:'+str(sec)+'\n'
 backup=Path(tempfile.mkdtemp(dir='/opt/pushok-infra',prefix='before-direct-'))
 print('Backup',backup)
 for f in files:
  if f.exists():shutil.copy2(f,backup/f.name)
 m.run('/opt/pushok-infra/tasks.sh','backup_infra',timeout=200)
 def restart():
  m.run('systemctl','daemon-reload');m.run('systemctl','restart',unit);time.sleep(3)
 try:
  for f,v in files.items():m.put(f,v,0o600 if f==sec else 0o644)
  restart()
  def get(path):return m.run('curl','-fsS','--max-time','8','http://127.0.0.1:18787/'+path)
  if 'adLinks' not in json.loads(get('api/state')) or 'connectChannel' not in get('social.js') or 'igWorkshop' not in get('ig.html'):raise ValueError()
 except BaseException:
  for f in files:
   if (backup/f.name).exists():shutil.copy2(backup/f.name,f)
   else:f.unlink(missing_ok=True)
  restart();raise
 print('DIRECT CHANNELS READY', 'Meta configured' if len(cfg)==3 else 'Meta app required')
 m.task('matomo_report')
if __name__=='__main__':install()
