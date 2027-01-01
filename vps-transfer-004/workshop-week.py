import os,sys,shutil,tempfile,socket,subprocess as sp,time,json
from pathlib import Path
worker=r'''
def workshop_reports(db,uid):
    if not uid:return []
    import json,time
    try:
        with open('/run/pushok-integrations.json') as f:r=json.load(f)['matomo_report']
        events=r['data']['telegram_product_opens']
        if not r['ok'] or not isinstance(events,list):raise ValueError()
        ts=int(r['time'])
    except (OSError,ValueError,TypeError,KeyError):events=[];ts=None
    out=[]
    for wid, in db.execute('SELECT id FROM workshops WHERE owner_id=?',(uid,)):
        count,total=db.execute("SELECT COUNT(*),coalesce(sum(o.price),0) FROM orders o JOIN products p ON p.id=o.product_id WHERE p.workshop_id=? AND o.status='done'",(wid,)).fetchone()
        rows=db.execute("""SELECT d.id,t.product,q.due,q.status FROM ad_drafts d JOIN tg_queue q ON q.draft=d.id LEFT JOIN tg_products t ON t.draft=d.id WHERE d.workshop_id=? AND q.owner=? ORDER BY q.due DESC""",(wid,uid))
        posts=[dict(id=i,pid=p,due=due,status=status,opens=events.count(f'product_{p}_{i}') if ts and p and status=='sent' else None) for i,p,due,status in rows]
        out.append(dict(wid=wid,count=count,total=total,posts=posts,updated=ts))
    return out
'''
ui=r"""
function managerSummary(w){
 const report=d.workshopReports?.find(r=>r.wid===w.id)
 if(!report)return ''
 const active=d.orders.filter(o=>o.workshop_id===w.id&&!['done','cancelled'].includes(o.status)).sort((a,b)=>a.date.localeCompare(b.date))
 const low=d.materials.filter(m=>m.workshop_id===w.id&&m.qty<m.minimum)
 const issues=report.posts.filter(p=>['blocked','unknown','expired'].includes(p.status))
 const jobs=active.length?'Ближайший заказ № '+active[0].id+' · '+ruDate(active[0].date):'Активных заказов нет'
 return panel('<strong>Сегодня в мастерской</strong>'+sub(jobs)+
 (low.length?sub('Ниже минимального запаса · '+low.length)+btn('stock/'+w.id,'Проверить склад',true):'')+
 (issues.length?sub('Публикации для проверки · '+issues.length):'')+
 sub('Получено заказов · '+report.count+' на сумму '+rub(report.total))+sub('За всё время, без подтверждения оплаты')+btn('ads/'+w.id,'План и переходы',true))
}
function planWeek(w,now=new Date()){
 const r=d.workshopReports?.find(x=>x.wid===w.id)
 if(!r)return ''
 const byProduct=id=>r.posts.filter(x=>x.pid===id)
 const products=d.products.filter(p=>p.workshop_id===w.id&&!p.archived&&p.stock!==0&&!byProduct(p.id).some(x=>['pending','sending','unknown'].includes(x.status)))
 const last=id=>Math.max(0,...byProduct(id).filter(x=>x.status==='sent').map(x=>x.due))
 products.sort((a,b)=>last(a.id)-last(b.id)||a.id-b.id)
 const waiting=r.posts.filter(p=>p.status==='pending').sort((a,b)=>a.due-b.due)
 const entries=waiting.map(p=>sub(new Date(p.due*1000).toLocaleString()+' · '+esc(d.products.find(x=>x.id===p.pid)?.name||'Пост № '+p.id))).join('')
 const stats=r.posts.filter(x=>x.status==='sent'&&x.pid).map(p=>sub('Пост № '+p.id+' · '+esc(d.products.find(x=>x.id===p.pid)?.name||'Товар')+' · переходов '+(p.opens??'—'))).join('')
 let ideas='',i=0
 for(let day=1;day<=7&&i<3&&i<products.length;day++){
  let t=new Date(now);t.setDate(t.getDate()+day);t.setHours(19,0,0,0)
  if(waiting.some(x=>new Date(x.due*1000).toDateString()===t.toDateString()))continue
  const p=products[i++],when=t.toLocaleDateString('ru-RU')+' · 19:00'
  const note=p.stock===-1?'Изготовление под заказ.':'В наличии · '+p.stock+' шт.'
  const body=p.name+'\n'+(p.description||'').slice(0,320)+'\n'+note+' Цена '+p.price+' ₽\nhttps://market.pushok.shop/#product/'+p.id
  ideas+=sub(when+' · '+esc(p.name))+form('ad-drafts','<input type="hidden" name="channel" value="telegram"><textarea required name="body" maxlength="2200">'+esc(body)+'</textarea>','Сохранить текст')+
  form('ad-drafts','<input type="hidden" name="channel" value="telegram"><input type="hidden" name="tg_product" value="'+p.id+'">','Создать фотопост с меткой')
  day++
 }
 return panel('<strong>Telegram · ближайшие 7 дней</strong>'+sub('Время вашего устройства. Предложения не отправляются автоматически. Выберите время под сохранённым черновиком.')+(ideas||sub('Нет новых доступных изделий для плана.'))+
 '<strong>В очереди · '+waiting.length+'</strong>'+entries+'<strong>Переходы по фотопостам</strong>'+sub(r.updated?'Matomo · последние 100 визитов за день отчёта. Обновлено '+new Date(r.updated*1000).toLocaleString():'Отчёт ещё не получен')+stats)
}
"""
def edit(root,agent):
 s=root/'social.py';j=root/'public/social.js';i=root/'public/intelligence.js'
 def rep(t,x,y):
  if t.count(x)!=1:raise ValueError(x)
  return t.replace(x,y)
 v=rep(s.read_text(),"        'tgQueue':","        'workshopReports':workshop_reports(db,uid),\n        'tgQueue':")+worker
 z=rep(j.read_text(),'+adBox(w)+panel(', '+planWeek(w)+adBox(w)+panel(')+ui
 z=z.replace('Публикация внутри «Пушка». Внешние соцсети не подключены.','Эта запись появится только в ленте Пушка.')
 y=rep(i.read_text(),"return tit('Спросить управляющего')","return managerSummary(w)+tit('Спросить управляющего')")
 compile(v,'social','exec')
 return {s:v,j:z,i:y}
def install():
 os.umask(0o077)
 if os.getuid() or socket.gethostname().split('.')[0]!='vm183730' or ' 48.102.12.59/' not in sp.check_output(['ip','-4','-o','addr'],text=True):sys.exit('Wrong VPS')
 root=Path('/opt/pushok-stage');base=Path('/opt/pushok-infra');agent=base/'integrations.py'
 files=edit(root,agent)
 backup=Path(tempfile.mkdtemp(dir=base,prefix='before-workshop-'))
 print('Backup',backup)
 for f in files:shutil.copy2(f,backup/f.name)
 sp.run([str(base/'tasks.sh'),'backup_infra'],check=True)
 def restart():sp.run(['systemctl','restart','pushok-stage'],check=True);time.sleep(3)
 try:
  for f,v in files.items():f.write_text(v)
  restart()
  data=json.loads(sp.check_output(['curl','-fsS','http://127.0.0.1:18787/api/state']))
  if 'workshopReports' not in data:raise ValueError()
 except BaseException:
  for f in files:shutil.copy2(backup/f.name,f)
  restart();raise
 print('WORKSHOP READY')
 sp.run(['/usr/bin/python3',str(agent),'matomo_report'],check=True)
 print(json.loads(Path('/run/pushok-integrations.json').read_text())['matomo_report'])
if __name__=='__main__':install()
