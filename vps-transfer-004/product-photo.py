import os,sys,shutil,tempfile,socket,subprocess as sp,time,json
from pathlib import Path
helpers=r'''
def product_card(db,pid,wid,uid,did):
    import io,json,re
    from PIL import Image
    from pathlib import Path
    row=db.execute("SELECT p.name,p.price,p.photos,p.image FROM products p JOIN workshops w ON w.id=p.workshop_id WHERE p.id=? AND p.workshop_id=? AND w.owner_id=? AND p.archived=0 AND p.stock<>0",(pid,wid,uid)).fetchone()
    require(row,400,'Изделие недоступно')
    name,price,photos,image=row
    photos=json.loads(photos)
    if photos:
        r=db.execute("SELECT jpeg FROM media WHERE url=? AND owner_id=? AND private=0",(photos[0],uid)).fetchone()
        require(r,400,'Фото недоступно')
        photo=r[0]
    else:
        require(re.fullmatch(r'art(?:[0-9]|1[0-9]|20)\.webp',image))
        with Image.open(Path(__file__).parent/'public'/image) as im:
            b=io.BytesIO()
            im.convert('RGB').save(b,'JPEG',quality=90)
            photo=b.getvalue()
    url=f'https://market.pushok.shop/?utm_source=telegram&utm_medium=social&utm_campaign=product_{pid}_{did}#product/{pid}'
    caption=f'{name}\nЦена {price} ₽\n\n{url}'
    require(len(caption.encode('utf-16-le'))<=2048,400,'Слишком длинное название')
    return caption,photo

def multipart(chat,text,photo):
    import secrets
    boundary=secrets.token_hex(24)
    def part(key,data):
        return ('--'+boundary+'\r\nContent-Disposition: form-data; name="'+key+'"\r\n\r\n'+data+'\r\n').encode()
    return boundary,(part('chat_id',chat)+part('caption',text)+('--'+boundary+'\r\nContent-Disposition: form-data; name="photo"; filename="product.jpg"\r\nContent-Type: image/jpeg\r\n\r\n').encode()+photo+('\r\n--'+boundary+'--\r\n').encode())
'''
def edit(root,agent):
 s=root/'social.py';j=root/'public/social.js';h=root/'public/index.html'
 def rep(t,x,y):
  if t.count(x)!=1:raise ValueError('Version mismatch '+x[:45])
  return t.replace(x,y)
 v=rep(s.read_text(),'def init(db):',"""def init(db):
    db.execute("CREATE TABLE IF NOT EXISTS tg_products(draft INTEGER PRIMARY KEY REFERENCES ad_drafts(id) ON DELETE CASCADE,product INTEGER NOT NULL)")""")
 v=rep(v,"        body = field(data, 'body', 2200)", """        if 'tg_product' in data:
            require(channel=='telegram')
            pid=number(data,'tg_product')
            did=db.execute("INSERT INTO ad_drafts(workshop_id,channel,body) VALUES(?,'telegram','Подготовка')",(wid,)).lastrowid
            caption,_=product_card(db,pid,wid,uid,did)
            db.execute("UPDATE ad_drafts SET body=? WHERE id=?",(caption,did))
            db.execute("INSERT INTO tg_products VALUES(?,?)",(did,pid))
            return True
        body = field(data, 'body', 2200)""")
 v=rep(v,'def tg_send(remote,text):',helpers+'\ndef tg_send(remote,text,photo=None):')
 v=rep(v,"    return ('sent',int(call('sendMessage'", """    if photo:
        boundary,payload=multipart(remote.split(':')[1],text,photo)
        req=u.Request('https://api.telegram.org/bot'+token+'/sendPhoto',payload,{'Content-Type':'multipart/form-data; boundary='+boundary})
        with u.build_opener(u.ProxyHandler({}),Stop()).open(req,timeout=25) as r:
            return 'sent',int(json.load(r)['result']['message_id'])
    return ('sent',int(call('sendMessage'""")
 v=rep(v,'        try:state,mid=tg_send(remote,text)',"""        try:
            item=db.execute("SELECT t.product,d.workshop_id FROM tg_products t JOIN ad_drafts d ON d.id=t.draft WHERE t.draft=?",(did,)).fetchone()
            photo=None
            if item:text,photo=product_card(db,*item,uid,did)
        except Exception:state,mid='blocked',None
        try:
            if state=='sending':state,mid=tg_send(remote,text,photo)""")
 v=rep(v,'SELECT draft,due,status FROM tg_queue','SELECT draft,due,status,message FROM tg_queue')
 z=rep(j.read_text()," form('ad-drafts',", """ form('ad-drafts','<input type="hidden" name="channel" value="telegram"><label>Товар для Telegram<select required name="tg_product">'+d.products.filter(p=>p.workshop_id===w.id&&!p.archived&&p.stock!==0).map(p=>'<option value="'+p.id+'">'+esc(p.name)+' · '+p.price+' ₽</option>').join('')+'</select></label><small>Фото и цена обновятся перед отправкой. Время выберите под черновиком.</small>','Создать пост с фото и ссылкой')+
 form('ad-drafts',""")
 z=rep(z,"if(action==='ad-drafts'){","if(action==='ad-drafts'){if(data.tg_product)data.tg_product=Number(data.tg_product);")
 z=z.replace('Проверьте права бота','Проверьте товар и права бота')
 html=rep(h.read_text(),"['setCustomUrl',location.origin+'/']",r"""['setCustomUrl',location.origin+'/']""")
 html=rep(html,'const tracker=document.createElement',r"""const query=new URLSearchParams(location.search), campaign=query.get('utm_campaign')||'';
const match=/^product_([1-9]\d{0,15})_([1-9]\d{0,15})$/.exec(campaign);
if(match&&query.get('utm_source')==='telegram'&&location.hash==='#product/'+match[1]){
 window._paq.push(['trackEvent','Telegram','ProductOpen',campaign]);
}
const tracker=document.createElement""")
 g=rep(agent.read_text(),"  out['diagnostics']=sum(", """  out['telegram_product_opens']=[a.get('eventName') for a in events if a.get('eventCategory')=='Telegram' and a.get('eventAction')=='ProductOpen' and __import__('re').fullmatch(r'product_[0-9]+_[0-9]+',str(a.get('eventName')))]
  out['diagnostics']=sum(""")
 for code in (v,g):compile(code,'patch','exec')
 return {s:v,j:z,h:html,agent:g}
def install():
 os.umask(0o077)
 if os.getuid() or socket.gethostname().split('.')[0]!='vm183730' or ' 48.102.12.59/' not in sp.check_output(['ip','-4','-o','addr'],text=True):sys.exit('Wrong VPS')
 root=Path('/opt/pushok-stage');base=Path('/opt/pushok-infra');agent=base/'integrations.py'
 files=edit(root,agent)
 backup=Path(tempfile.mkdtemp(dir=base,prefix='before-photo-'))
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
 print('PHOTO SCHEDULER READY')
 sp.run(['/usr/bin/python3',str(agent),'matomo_report'],check=True)
 print(json.loads(Path('/run/pushok-integrations.json').read_text())['matomo_report'])
if __name__=='__main__':install()
