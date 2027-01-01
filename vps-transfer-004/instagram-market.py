import os,sys,shutil,tempfile,socket,subprocess as sp,time,json
from pathlib import Path
worker=r'''
import time as clock, json as js, secrets as rand
def ig_call(route,token,post=None):
    import urllib.request as u, urllib.parse as p
    class Stop(u.HTTPRedirectHandler):
        def redirect_request(self,*a):return None
    req=u.Request('https://graph.instagram.com/v24.0/'+route,None if post is None else p.urlencode(post).encode(),{'Authorization':'Bearer '+token})
    with u.build_opener(u.ProxyHandler({}),Stop()).open(req,timeout=20) as res:
        return js.load(res)

def ig_tables(db):
    db.execute("CREATE TABLE IF NOT EXISTS ig_auth(wid INTEGER PRIMARY KEY,uid INTEGER,remote TEXT,token TEXT,expires INTEGER)")
    db.execute("CREATE TABLE IF NOT EXISTS ig_jobs(id INTEGER PRIMARY KEY,wid INTEGER,uid INTEGER,remote TEXT,pid INTEGER,due INTEGER,status TEXT,post TEXT,nonce TEXT UNIQUE,picture BLOB,UNIQUE(wid,pid,due))")
    db.execute("""CREATE TRIGGER IF NOT EXISTS ig_disconnect AFTER DELETE ON ad_links WHEN OLD.provider='instagram' BEGIN
    DELETE FROM ig_auth WHERE wid=OLD.workshop_id;
    UPDATE ig_jobs SET status='cancelled' WHERE wid=OLD.workshop_id AND status='pending'; END""")

def ig_plan(db,uid,data):
    wid=number(data,'workshop_id')
    if data.get('cancel'):
        require(db.execute("UPDATE ig_jobs SET status='cancelled' WHERE id=? AND uid=? AND wid=? AND status='pending' AND EXISTS(SELECT 1 FROM workshops WHERE id=? AND owner_id=?)",(number(data,'cancel'),uid,wid,wid,uid)).rowcount,409,'Проверьте очередь')
        return True
    pid=number(data,'pid')
    due=data.get('due')
    require(type(due)==int and clock.time()+15<due<clock.time()+365*86400,400,'Укажите время от минуты до года вперёд')
    row=db.execute("""SELECT a.remote,a.expires FROM ig_auth a JOIN workshops w ON w.id=a.wid AND w.owner_id=a.uid
    JOIN ad_links l ON l.workshop_id=a.wid AND l.owner_id=a.uid AND l.remote=a.remote AND l.provider='instagram'
    WHERE a.wid=? AND a.uid=?""",(wid,uid)).fetchone()
    require(row and row[1]>due+600,403,'Подключите Instagram заново или выберите более раннюю дату')
    product_card(db,pid,wid,uid,1)
    require(db.execute("INSERT OR IGNORE INTO ig_jobs(wid,uid,remote,pid,due,status) VALUES(?,?,?,?,?,'pending')",(wid,uid,row[0],pid,due)).rowcount,409,'Публикация уже запланирована')
    return True

def ig_tick(db):
    import io
    from PIL import Image,ImageOps
    now=int(clock.time())
    with db:
        db.execute('BEGIN IMMEDIATE')
        job=db.execute("SELECT id,wid,uid,remote,pid,due FROM ig_jobs WHERE status='pending' AND due<=? ORDER BY due LIMIT 1",(now,)).fetchone()
        if not job:return False
        jid,wid,uid,remote,pid,due=job
        db.execute("UPDATE ig_jobs SET status='sending' WHERE id=?",(jid,))
    status='blocked';post=None
    try:
        def auth():
            return db.execute("""SELECT a.token FROM ig_auth a JOIN ad_links l ON l.workshop_id=a.wid AND l.owner_id=a.uid AND l.remote=a.remote
             JOIN workshops w ON w.id=a.wid AND w.owner_id=a.uid WHERE a.wid=? AND a.uid=? AND a.remote=? AND a.expires>? AND l.provider='instagram'""",(wid,uid,remote,clock.time()+60)).fetchone()
        if now-due>900:status='expired';return True
        token=auth()[0]
        rid=remote.split(':')[1]
        caption,pic=product_card(db,pid,wid,uid,jid)
        caption=caption.replace('utm_source=telegram','utm_source=instagram')
        b=io.BytesIO()
        with Image.open(io.BytesIO(pic)) as im:
            ImageOps.pad(im.convert('RGB'),(1080,1080),color='white').save(b,'JPEG',quality=90)
        nonce=rand.token_hex(24)
        with db:db.execute("UPDATE ig_jobs SET nonce=?,picture=? WHERE id=?",(nonce,b.getvalue(),jid))
        cid=str(ig_call(rid+'/media',token,dict(image_url='https://market.pushok.shop/ig-photo/'+nonce+'.jpg',caption=caption))['id'])
        if not cid.isdecimal():return True
        for delay in (3,10,20,30,60,60):
            clock.sleep(delay)
            code=ig_call(cid+'?fields=status_code',token)['status_code']
            if code=='FINISHED':break
            if code!='IN_PROGRESS':return True
        else:return True
        if not auth() or product_card(db,pid,wid,uid,jid)[1]!=pic or product_card(db,pid,wid,uid,jid)[0].replace('utm_source=telegram','utm_source=instagram')!=caption:return True
        status='unknown'
        post=str(ig_call(rid+'/media_publish',token,dict(creation_id=cid))['id'])
        status='sent'
    except Exception:pass
    finally:
        with db:db.execute("UPDATE ig_jobs SET status=?,post=?,nonce=NULL,picture=NULL WHERE id=?",(status,post,jid))
    return True

def ig_loop(path):
    import sqlite3
    db=sqlite3.connect(path,timeout=10)
    with db:db.execute("UPDATE ig_jobs SET status='unknown',picture=NULL,nonce=NULL WHERE status='sending'")
    while True:
        try:clock.sleep(2 if ig_tick(db) else 12)
        except Exception:clock.sleep(15)
'''
ui=r"""
function igPanel(w){
 const link=d.adLinks.find(l=>l.workshop_id===w.id&&l.provider==='instagram')
 if(!link)return sub('Instagram · подключите профессиональный аккаунт через Instagram. Ввод ключей не нужен.')
 const fields='<input type="hidden" name="workshop_id" value="'+w.id+'">'
 const labels={pending:'Запланировано',sent:'Опубликовано',sending:'Отправляется',unknown:'Проверьте профиль вручную',cancelled:'Отменено',expired:'Время истекло',blocked:'Проверьте доступ и товар'}
 return panel(sub('Instagram · '+esc(link.label))+form('ig-plan',fields+'<label>Товар<select required name="pid">'+d.products.filter(p=>p.workshop_id===w.id&&!p.archived&&p.stock!==0).map(p=>'<option value="'+p.id+'">'+esc(p.name)+' · '+p.price+' ₽</option>').join('')+'</select></label><label>Время на устройстве<input required type="datetime-local" name="due"></label><p>Первое фото на белом квадрате, название, цена и ссылка. Если ссылка в подписи неактивна, добавьте её в профиль или историю.</p>','Запланировать в Instagram')+
 d.igJobs.filter(q=>q.wid===w.id).map(q=>sub(esc(d.products.find(p=>p.id===q.pid)?.name||'Изделие')+' · '+labels[q.status]+' · '+new Date(q.due*1000).toLocaleString())+'<input readonly onclick="this.select()" value="https://market.pushok.shop/?utm_source=instagram&amp;utm_medium=social&amp;utm_campaign=product_'+q.pid+'_'+q.id+'#product/'+q.pid+'">'+(q.status==='pending'?form('ig-plan',fields+'<input type="hidden" name="cancel" value="'+q.id+'">','Отменить'):'' )).join(''))
}
"""
def edit(root,agent):
 s=root/'social.py';j=root/'public/social.js';h=root/'public/index.html';a=root/'api.py'
 def rep(t,x,y):
  if t.count(x)!=1:raise ValueError('Version mismatch '+x[:55])
  return t.replace(x,y)
 anchor="    db.execute('CREATE INDEX IF NOT EXISTS ad_by_shop"
 v=rep(s.read_text(),anchor,"    ig_tables(db)\n"+anchor)+worker
 v=rep(v,"scope='instagram_business_basic'","scope='instagram_business_basic,instagram_business_content_publish'")
 v=rep(v,"        rid=str(auth['user_id']);label='Instagram · '+rid","""        long=call('https://graph.instagram.com/access_token?'+p.urlencode(dict(grant_type='ig_exchange_token',client_secret=cfg['INSTAGRAM_APP_SECRET'],access_token=auth['access_token'])))
        require(long.get('access_token') and long.get('expires_in'),400,'Не удалось продлить доступ Instagram')
        try:profile=ig_call('me?fields=user_id,username',long['access_token'])
        except Exception:require(False,400,'Instagram не подтвердил профиль')
        rid=str(profile.get('user_id',''));label='@'+str(profile.get('username',''))
        require(rid.isdecimal() and rid==str(auth['user_id']),400,'Профиль не совпадает')
        require(not db.execute("SELECT 1 FROM ad_links WHERE workshop_id=? AND provider='instagram'",(wid,)).fetchone(),409,'Сначала отключите прежний профиль')
        db.execute("INSERT INTO ig_auth VALUES(?,?,?,?,?)",(wid,uid,'instagram:'+rid,long['access_token'],now+int(long['expires_in'])))""")
 v=rep(v,'def mutate(db, uid, path, data):',"def mutate(db, uid, path, data):\n    if path=='/api/ig-plan':return ig_plan(db,uid,data)")
 v=rep(v,"            db.execute('DELETE FROM ad_links",'''            if provider=='instagram':require(not db.execute("SELECT 1 FROM ig_jobs WHERE wid=? AND status='sending'",(wid,)).fetchone(),409,'Дождитесь отправки')
            db.execute('DELETE FROM ad_links''')
 v=rep(v,"        'tgQueue':","""        'igJobs':[dict(r) for r in db.execute("SELECT id,wid,pid,due,status,post FROM ig_jobs WHERE uid=? ORDER BY id DESC LIMIT 100",(uid,))],
        'tgQueue':""")
 v=rep(v,'    threading.Thread(target=loop,daemon=True).start()',"""    threading.Thread(target=ig_loop,args=(path,),daemon=True).start()
    threading.Thread(target=loop,daemon=True).start()""")
 t=rep(a.read_text(),'    def do_GET(self):','''    def do_GET(self):
        if self.path.startswith('/ig-photo/'):
            match=re.fullmatch(r'/ig-photo/([a-f0-9]{48})[.]jpg',self.path)
            if not match:return self.send_error(404)
            with closing(connect(self.server.db)) as db:
                row=db.execute("SELECT picture FROM ig_jobs WHERE nonce=? AND status='sending' AND due>?",(match[1],time.time()-1500)).fetchone()
            if not row:return self.send_error(404)
            self.send_response(200)
            self.send_header('Content-Type','image/jpeg')
            self.send_header('Cache-Control','no-store')
            self.send_header('Content-Length',str(len(row[0])))
            self.end_headers()
            self.wfile.write(row[0])
            return''')
 z=rep(j.read_text(),'+adChannels(w)+','+adChannels(w)+igPanel(w)+')+ui
 z=rep(z,"if(action==='tg-plan'||", """if(action==='ig-plan'){for(const k of ['workshop_id','pid','cancel'])if(data[k])data[k]=Number(data[k]);if(data.due)data.due=Math.floor(Date.parse(data.due)/1000);request(action,data);return true}else if(action==='tg-plan'||""")
 html=rep(h.read_text(),"query.get('utm_source')==='telegram'","['telegram','instagram'].includes(query.get('utm_source'))")
 html=rep(html,"'trackEvent','Telegram','ProductOpen'","'trackEvent',query.get('utm_source')==='instagram'?'Instagram':'Telegram','ProductOpen'")
 g=agent.read_text()
 line=next(x for x in g.splitlines() if "out['telegram_product_opens']=" in x)
 g=rep(g,line,line+'\n'+line.replace('telegram_product_opens','instagram_product_opens').replace("'Telegram'","'Instagram'"))
 for code in (v,t,g):compile(code,'patch','exec')
 return {s:v,a:t,j:z,h:html,agent:g}
def install():
 os.umask(0o077)
 if os.getuid() or socket.gethostname().split('.')[0]!='vm183730' or ' 48.102.12.59/' not in sp.check_output(['ip','-4','-o','addr'],text=True):sys.exit('Wrong VPS')
 root=Path('/opt/pushok-stage');base=Path('/opt/pushok-infra');agent=base/'integrations.py'
 files=edit(root,agent)
 backup=Path(tempfile.mkdtemp(dir=base,prefix='before-ig-'))
 print('Backup',backup)
 for f in files:shutil.copy2(f,backup/f.name)
 sp.run([str(base/'tasks.sh'),'backup_infra'],check=True)
 def restart():sp.run(['systemctl','restart','pushok-stage'],check=True);time.sleep(3)
 try:
  for f,v in files.items():f.write_text(v)
  restart()
  data=json.loads(sp.check_output(['curl','-fsS','http://127.0.0.1:18787/api/state']))
  if "igJobs" not in data:raise ValueError()
 except BaseException:
  for f in files:shutil.copy2(backup/f.name,f)
  restart();raise
 shutil.copyfile(__file__,base/'instagram-setup.py')
 print('IG SCHEDULER READY')
 sp.run(['/usr/bin/python3',str(agent),'matomo_report'],check=True)
 print(json.loads(Path('/run/pushok-integrations.json').read_text())['matomo_report'])
def configure():
 import getpass,re
 if os.getuid() or socket.gethostname().split('.')[0]!='vm183730' or ' 48.102.12.59/' not in sp.check_output(['ip','-4','-o','addr'],text=True):sys.exit('Wrong VPS')
 if not sys.stdin.isatty():sys.exit('Interactive terminal required')
 sys.path.insert(0,'/opt/pushok-infra')
 import integrations as m
 target=Path('/etc/pushok-infra/channel-credentials.json')
 old=target.read_text()
 cfg=json.loads(old)
 app=getpass.getpass('Instagram App ID: ').strip()
 key=getpass.getpass('Instagram App Secret: ').strip()
 if not re.fullmatch('[0-9]{5,32}',app) or not re.fullmatch('[A-Za-z0-9_-]{16,256}',key):sys.exit('Check Instagram app credentials')
 cfg.update(INSTAGRAM_APP_ID=app,INSTAGRAM_APP_SECRET=key)
 try:
  m.put(target,json.dumps(cfg))
  sp.run(['systemctl','restart','pushok-stage'],check=True)
  time.sleep(3)
  sp.run(['curl','-fsS','-o','/dev/null','http://127.0.0.1:18787/api/state'],check=True)
 except BaseException:
  m.put(target,old)
  sp.run(['systemctl','restart','pushok-stage'])
  raise
 print('Credentials saved. Verify Instagram login.')
if __name__=='__main__':
 if sys.argv[1:]==['configure']:configure()
 else:install()
