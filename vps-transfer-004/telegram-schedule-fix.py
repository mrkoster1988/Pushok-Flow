import json,os,sys,hashlib,time,shutil,tempfile,socket,subprocess as sp
from pathlib import Path
sql="""
    db.execute('''CREATE TABLE IF NOT EXISTS tg_queue(draft INTEGER PRIMARY KEY REFERENCES ad_drafts(id) ON DELETE CASCADE,owner INTEGER,remote TEXT,due INTEGER,status TEXT,message INTEGER)''')
    db.execute('''CREATE TRIGGER IF NOT EXISTS tg_cancel AFTER DELETE ON ad_links WHEN OLD.provider='telegram' BEGIN UPDATE tg_queue SET status='cancelled' WHERE remote=OLD.remote AND status='pending'; END''')
"""
handler="""
    if path in ('/api/tg-plan','/api/tg-cancel'):
        import time
        did=number(data,'draft')
        row=db.execute('''SELECT l.remote FROM ad_drafts d JOIN workshops w ON w.id=d.workshop_id JOIN ad_links l ON l.workshop_id=w.id AND l.owner_id=w.owner_id WHERE d.id=? AND d.channel='telegram' AND l.provider='telegram' AND w.owner_id=?''',(did,uid)).fetchone()
        require(row and row[0].startswith('telegram:') and row[0]==data.get('target'),403,'Проверьте выбранный канал')
        if path=='/api/tg-cancel':
            require(db.execute("UPDATE tg_queue SET status='cancelled' WHERE draft=? AND owner=? AND status='pending'",(did,uid)).rowcount,409,'Обновите статус')
        else:
            due=data.get('due');require(type(due) is int)
            require(time.time()+15<due<time.time()+366*86400,400,'Выберите время от одной минуты до года вперёд')
            require(db.execute("INSERT INTO tg_queue VALUES(?,?,?,?,'pending',NULL) ON CONFLICT(draft) DO UPDATE SET due=excluded.due,remote=excluded.remote,status='pending' WHERE status IN ('cancelled','blocked','expired') AND owner=excluded.owner",(did,uid,row[0],due)).rowcount,409,'Черновик уже запланирован или отправлен')
        return True
"""
worker="""
def tg_send(remote,text):
    import json,urllib.request as u,urllib.parse as p
    from pathlib import Path
    token=json.loads((Path(os.environ['CREDENTIALS_DIRECTORY'])/'channels').read_text())['TELEGRAM_TOKEN']
    class Stop(u.HTTPRedirectHandler):
        def redirect_request(self,*a):return None
    def call(method,**kw):
        with u.build_opener(u.ProxyHandler({}),Stop()).open('https://api.telegram.org/bot'+token+'/'+method,p.urlencode(dict(chat_id=remote.split(':')[1],**kw)).encode(),timeout=8) as r:return json.load(r)['result']
    try:member=call('getChatMember',user_id=token.split(':')[0])
    except Exception:return ('blocked',None)
    if not member.get('can_post_messages') or member['user']['username'].lower()!='pushok_shop_bot':return ('blocked',None)
    return ('sent',int(call('sendMessage',text=text,disable_web_page_preview='true')['message_id']))

def tick(db):
    import time
    now=int(time.time())
    with db:
        db.execute('BEGIN IMMEDIATE')
        row=db.execute('''SELECT q.draft,q.remote,d.body,q.due,l.remote,w.owner_id,q.owner FROM tg_queue q JOIN ad_drafts d ON q.draft=d.id JOIN workshops w ON w.id=d.workshop_id LEFT JOIN ad_links l ON l.workshop_id=w.id AND l.provider='telegram' AND l.owner_id=w.owner_id WHERE q.status='pending' AND q.due<=? ORDER BY q.due LIMIT 1''',(now,)).fetchone()
        if not row:return False
        did,remote,text,due,current,owner,uid=row
        state='cancelled' if current!=remote or uid!=owner else ('expired' if now-due>900 else 'sending')
        db.execute('UPDATE tg_queue SET status=? WHERE draft=?',(state,did))
    if state=='sending':
        try:state,mid=tg_send(remote,text)
        except Exception:state,mid='unknown',None
        with db:db.execute('UPDATE tg_queue SET status=?,message=? WHERE draft=?',(state,mid,did))
    return True

def start_sender(path):
    import threading,time,sqlite3
    def loop():
        db=sqlite3.connect(path,timeout=10)
        with db:db.execute("UPDATE tg_queue SET status='unknown' WHERE status='sending'")
        while True:
            try:time.sleep(2 if tick(db) else 12)
            except Exception:time.sleep(15)
    threading.Thread(target=loop,daemon=True).start()
"""
ui="""
function tgPlan(w,x){
 if(x.channel!=='telegram')return ''
 const link=d.adLinks.find(l=>l.workshop_id===w.id&&l.provider==='telegram'&&l.remote.startsWith('telegram:'))
 const q=d.tgQueue.find(t=>t.draft===x.id)
 const labels={pending:'Запланировано',sent:'Отправлено',cancelled:'Отменено',expired:'Время истекло',blocked:'Проверьте права бота',unknown:'Проверьте канал вручную',sending:'Отправляется'}
 const info=q?sub(labels[q.status]+' · '+new Date(q.due*1000).toLocaleString()):''
 if(!link)return info+sub('Подключите Telegram для отправки')
 const fields='<input type="hidden" name="draft" value="'+x.id+'"><input type="hidden" name="target" value="'+esc(link.remote)+'">'
 if(q?.status==='pending')return info+form('tg-cancel',fields,'Отменить отправку')
 if(q&&['sent','unknown','sending'].includes(q.status))return info
 return info+form('tg-plan',fields+'<label>Время на этом устройстве<input required type="datetime-local" name="due"></label>','Запланировать в '+esc(link.label))
}
"""
report="""
def channel_stats(c,site):
 import sqlite3
 from pathlib import Path
 out={}
 with sqlite3.connect('file:/var/lib/pushok-stage/pilot.sqlite3?mode=ro',uri=True) as db:
  rows=db.execute("SELECT l.remote FROM ad_links l JOIN workshops w ON w.id=l.workshop_id AND l.owner_id=w.owner_id WHERE l.provider='telegram' AND l.remote LIKE 'telegram:%'").fetchall()
  out['telegram_links']=len(rows)
  out['queue']=dict(db.execute('SELECT status,count(*) FROM tg_queue GROUP BY status'))
 count=0
 for (remote,) in rows[:20]:
  try:
   t=c['TELEGRAM_TOKEN']
   with u.build_opener(u.ProxyHandler({}),Local()).open('https://api.telegram.org/bot'+t+'/getChatMember',p.urlencode(dict(chat_id=remote.split(':')[1],user_id=t.split(':')[0])).encode(),timeout=4) as r:member=json.load(r)['result']
   if member.get('can_post_messages') and member['user']['username'].lower()=='pushok_shop_bot':count+=1
  except Exception:pass
 out.update(checked=min(len(rows),20),posting_allowed=count)
 try:
  visits=api(18081,'/index.php',dict(module='API',method='Live.getLastVisitsDetails',format='JSON',period='day',date='today',idSite=site,filter_limit=100,token_auth=c['MATOMO_TOKEN']))
  events=[a for v in visits for a in v.get('actionDetails',[])]
  out['market_open_last_100_visits']=sum(a.get('eventCategory')=='Market' and a.get('eventAction')=='Open' for a in events)
  out['diagnostics']=sum(a.get('eventCategory')=='Diagnostics' for a in events)
 except Exception:out['events_unavailable']=True
 return out
"""
def edit(root,agent):
 s=root/'social.py';j=root/'public/social.js';a=root/'api.py'
 def rep(t,x,y):
  if t.count(x)!=1:raise ValueError('Version mismatch '+x)
  return t.replace(x,y)
 anchor="    db.execute(\"\"\"CREATE TABLE IF NOT EXISTS posts".replace('\\','')
 v=rep(s.read_text(),anchor,sql+'\n'+anchor)
 v=rep(v,'def mutate(db, uid, path, data):','def mutate(db, uid, path, data):'+handler)
 v=rep(v,'SELECT l.workshop_id,l.provider,l.label','SELECT l.workshop_id,l.provider,l.label,l.remote')
 v=rep(v,"        'adLinks':","        'tgQueue':[dict(x) for x in db.execute('SELECT draft,due,status FROM tg_queue WHERE owner=?',(uid,))],\n        'adLinks':")+worker
 v=rep(v,"            db.execute('DELETE FROM ad_links",'''            require(not db.execute("SELECT 1 FROM tg_queue q JOIN ad_drafts d ON q.draft=d.id WHERE d.workshop_id=? AND q.status='sending'",(wid,)).fetchone(),409,'Дождитесь окончания отправки')
            db.execute('DELETE FROM ad_links''')
 z=rep(j.read_text(),'Отправка в соцсети отключена.','Для отправки в Telegram выберите время под черновиком.')
 z=rep(z,'+socialCopy(x.body),', '+socialCopy(x.body)+tgPlan(w,x),')
 z=rep(z,"if(action==='channel'){","if(action==='tg-plan'||action==='tg-cancel'){data.draft=Number(data.draft);if(data.due)data.due=Math.floor(Date.parse(data.due)/1000);request(action,data);return true}else if(action==='channel'){")
 t=rep(a.read_text(),'            server.serve_forever()', '            social.start_sender(server.db)\n            server.serve_forever()')
 g=rep(agent.read_text(),'def task(a):',report+'\ndef task(a):')
 g=rep(g,"  elif a=='postiz_channels':","  elif a=='postiz_channels':")
 g=rep(g,"  elif a.startswith('matomo_'):out=matomo(c,a=='matomo_setup')","  elif a.startswith('matomo_'):\n   out=matomo(c,a=='matomo_setup')\n   if out['site']==2:out.update(channel_stats(c,2))")
 for code in (v,t,g):compile(code,'patch','exec')
 return {s:v,a:t,j:ui+z,agent:g}
def install():
 os.umask(0o077)
 if os.getuid() or socket.gethostname().split('.')[0]!='vm183730' or ' 48.102.12.59/' not in sp.check_output(['ip','-4','-o','addr'],text=True):sys.exit('Wrong VPS')
 root=Path('/opt/pushok-stage');base=Path('/opt/pushok-infra');agent=base/'integrations.py'
 files=edit(root,agent)
 backup=Path(tempfile.mkdtemp(dir=base,prefix='before-sender-'))
 print('Backup',backup)
 for f in files:shutil.copy2(f,backup/f.name)
 sp.run([str(base/'tasks.sh'),'backup_infra'],check=True)
 def restart():sp.run(['systemctl','restart','pushok-stage'],check=True);time.sleep(3)
 try:
  for f,v in files.items():f.write_text(v)
  restart()
  data=json.loads(sp.check_output(['curl','-fsS','http://127.0.0.1:18787/api/state']))
  if 'tgQueue' not in data:raise ValueError()
 except BaseException:
  for f in files:shutil.copy2(backup/f.name,f)
  restart();raise
 print('TELEGRAM SCHEDULER READY')
 sp.run(['/usr/bin/python3',str(agent),'matomo_report'],check=True)
 print(json.loads(Path('/run/pushok-integrations.json').read_text())['matomo_report'])
if __name__=='__main__':install()
