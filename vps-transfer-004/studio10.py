import os,sys,shutil,tempfile,socket,subprocess as sp,time,json
from pathlib import Path
def edit(root,agent=None):
 files={}
 for name in ['api.py','intelligence.py','public/app.js','public/orders.js','public/intelligence.js','public/maker.css']:
  f=root/name
  s=f.read_text()
  def change(a,b):
   nonlocal s
   if s.count(a)!=1:raise ValueError(name+' version mismatch '+a[:32])
   s=s.replace(a,b)
  if name=='api.py':
   change('def change_order(db, uid, oid, data):','''def delivery10(value):
    from datetime import date
    try:
        require(date.fromisoformat(value).isoformat()==value,400,"Проверьте дату выдачи")
    except ValueError:
        require(False,400,"Несуществующая дата выдачи")
    return value

def change_order(db, uid, oid, data):''')
   change('date = field(data, "date") if "date" in data else order["date"]','date = delivery10(field(data, "date") if "date" in data else order["date"])')
   change('field(data, "date"), product["price"]','delivery10(field(data, "date")), product["price"]')
  elif name=='intelligence.py':
   change('    name,desc,theme,hint,old=campaign','''    name,desc,theme,hint,old=campaign
    old=[s.removeprefix('[Тест · не для заказа] ') for s in old]''')
   change('        terms=copy_terms(line)',r'''        if re.search(r'я хочу увидеть|любимой брошь|эту броши|этой брошь|вашей брошь|на фото представл|купите прямо|закажите сейчас|прода[её]тся|в наличии|\bописание\b|\bфото товара\b',line,re.I):continue
        facts=(name+' '+description+' '+hint).casefold().replace('ё','е')
        words=line.casefold().replace('ё','е')
        if any(stem in words and stem not in facts for stem in ('сердеч','страз','кристалл','жемч','цветоч','блестк','бантик','камуш','эмал','позолот','кружев','ручн','бархат','перламутр','рыж','красн','голуб','зелен')):continue
        if 'брошь' in facts and theme=='Идея применения' and not re.search('ворот|лацкан|шарф|пальто|жакет|сумк|карман|свитер|рюкзак|пиджак|шапк|платок|свитшот|плать',words):continue
        terms=copy_terms(line)''')
   change('    raw=local_model(prompt,creative=True)',"""    prompt+=' Пишите от лица мастера. Не просите показать фото. Не добавляйте декор, цвет, символы или материалы, которых нет в данных. Если не уверены в склонении, оставьте название отдельным предложением.'
    raw=local_model(prompt,creative=True)""")
   change("    if 'брошь' in name.casefold():","""    if 'брошь' in name.casefold():
        named=re.search(r'«([А-Яа-яЁё -]{2,36})»',title)
        if named:
            nick='«'+named.group(1)+'»'
            drafts.append({'Знакомство с изделием':f'Где поселится брошь {nick}? Примерьте её к воротнику любимой рубашки. На фото можно рассмотреть поближе.', 'Вопрос читателям':f'Брошь {nick} сегодня отправляется на прогулку. На воротнике пальто или на сумке?', 'Идея применения':f'Попробуйте приколоть брошь {nick} над карманом жакета. Чуть выше или ниже — и акцент уже на другом месте.'}[theme])""")
   change("    from difflib import SequenceMatcher\n    fresh=", """    if 'брошь' in name.casefold() and named:drafts.insert(0,drafts.pop())
    from difflib import SequenceMatcher
    fresh=""")
  elif name=='public/app.js':
   change("return sub('К выдаче за неделю", """return weekNeeds10(w,weekly)+sub('К выдаче за неделю""")
   change("if(e.target.id==='filesOnly9')filterChat7()", "if(['filesOnly9','author10'].includes(e.target.id))filterChat7()")
   change("x.hidden=(document.getElementById('filesOnly9')","const who=document.getElementById('author10')?.value\n x.hidden=(who==='me'&&!x.classList.contains('me'))||(who==='other'&&x.classList.contains('me'))||(document.getElementById('filesOnly9')")
   change("textContent=(q||document.getElementById('filesOnly9')","textContent=(q||document.getElementById('author10')?.value||document.getElementById('filesOnly9')")
   s=r"""
function weekNeeds10(w,orders){
 if(!orders.length||!d.productionRights?.[w.id]?.stock)return ''
 const need=new Map()
 let missing=0
 for(const o of orders){
 const r=d.recipes.find(x=>x.workshop_id===w.id&&x.product_id===o.product_id)
 if(!r){missing++;continue}
 for(const l of r.lines)need.set(l.material_id,(need.get(l.material_id)||0)+l.qty)
 }
 let total=0,unknown=missing>0
 const list=d.materials.filter(m=>m.workshop_id===w.id&&need.has(m.id)).map(m=>{
 const n=need.get(m.id),gap=Math.max(0,n-m.qty)
 if(gap&&m.cost==null)unknown=true
 if(gap&&m.cost!=null)total+=Math.round(gap*m.cost*100)
 return txt(m.name+' · нужно '+n+' '+m.unit+(gap?' · не хватает '+gap+' '+m.unit:' · хватает'))
 })
 return '<details class="need10"><summary>Материалы на неделю · '+orders.length+' зак.</summary>'+sub('Только заказы этой недели. Без резерва и списаний по другим заказам.')+list.join('')+(missing?txt('Без техкарты · '+missing):'')+(d.productionRights[w.id].finance?txt((unknown?'По известным ценам, неполный расчёт · ':'На докупку · ')+rub(total/100)):'')+btn('stock/'+w.id,'На склад',true)+'</details>'
}
""" +s
  elif name=='public/orders.js':
   change('<div class="tools9">','<div class="tools9"><select id="author10" aria-label="Автор сообщения"><option value="">Все сообщения</option><option value="me">Мои</option><option value="other">Собеседники</option></select>')
   change("if(history.length)html+=", """if(version?.status==='revision'&&!buyer)html+=panel(sub('Перед повторной отправкой проверьте замечания покупателя')+txt(version.feedback))
 if(history.length)html+=""")
  elif name=='public/intelligence.js':
   change("   f.elements.namedItem('name').value=res.name","""   const before=['name','description','craft_Цвет'].map(k=>f.elements.namedItem(k)).filter(Boolean).map(el=>[el,el.value])
   f.elements.namedItem('name').value=res.name""")
   change("   root.textContent='Черновик перенесён. Проверьте поля и укажите цену.'","""   root.textContent='Черновик перенесён. Проверьте поля и укажите цену.'
   const applied=before.map(([el])=>el.value),undo=document.createElement('button')
   undo.type='button';undo.className='w light';undo.textContent='Отменить перенос'
   undo.onclick=()=>{
    if(before.some(([el],i)=>el.value!==applied[i])&&!confirm('Вернуть поля до переноса и отменить последующие правки?'))return
    for(const [el,v] of before){el.value=v;el.dispatchEvent(new Event('input',{bubbles:true}))}
    root.textContent='Исходные поля восстановлены.'
   }
   root.append(undo)""")
  else:
   s+="""
.need10{padding:10px 12px;border-radius:16px;background:#edf6f1;margin:10px 0}
.need10 summary{padding:10px 0;font-weight:600;cursor:pointer}
.tools9 #author10{font-size:16px;width:100%;min-height:44px}
@media(max-width:520px){.tools9{gap:4px}.tools9 label{min-height:44px}.need10 p{overflow-wrap:anywhere}.recognition button{white-space:normal;height:auto;min-height:46px}}
"""
  if name.endswith('.py'):compile(s,name,'exec')
  files[f]=s
 return files
def install():
 os.umask(0o077)
 if os.getuid() or socket.gethostname().split('.')[0]!='vm183730' or ' 48.102.12.59/' not in sp.check_output(['ip','-4','-o','addr'],text=True):sys.exit('Wrong VPS')
 root=Path('/opt/pushok-stage');base=Path('/opt/pushok-infra');agent=base/'integrations.py'
 if 'weekNeeds10' in (root/'public/app.js').read_text() and 'Не просите показать фото' in (root/'intelligence.py').read_text():
  print('STUDIO10 already present');return
 files=edit(root,agent)
 backup=Path(tempfile.mkdtemp(dir=base,prefix='before-studio10-'))
 print('Backup',backup)
 for f in files:shutil.copy2(f,backup/f.name)
 sp.run([str(base/'tasks.sh'),'backup_infra'],check=True)
 def restart():sp.run(['systemctl','restart','pushok-stage'],check=True);time.sleep(3)
 try:
  for f,v in files.items():f.write_text(v)
  restart()
  data=json.loads(sp.check_output(['curl','-fsS','http://127.0.0.1:18787/api/state']))
  if "creativePlan" not in data:raise ValueError()
  if b"weekNeeds10" not in sp.check_output(["curl","-fsS","http://127.0.0.1:18787/app.js"]):raise ValueError("Missing dashboard")
 except BaseException:
  for f in files:shutil.copy2(backup/f.name,f)
  restart();raise
 print('STUDIO10 READY')
if __name__=='__main__':install()
