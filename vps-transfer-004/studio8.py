import os,sys,shutil,tempfile,socket,subprocess as sp,time,json
from pathlib import Path
def edit(root,agent=None):
 files={}
 for name in ['api.py','intelligence.py','public/app.js','public/orders.js','public/social.js','public/catalog.js','public/intelligence.js','public/maker.css']:
  f=root/name
  s=f.read_text()
  def change(a,b):
   nonlocal s
   if s.count(a)!=1:raise ValueError(name+' version mismatch '+a[:32])
   s=s.replace(a,b)
  if name=='api.py':
   change('        require(not last or last["status"] == "approved"', '''        require(last or "Прошу согласовать эскиз до изготовления." not in order["note"].splitlines(),409,"Покупатель запросил эскиз")
        require(not last or last["status"] == "approved"''')
  elif name=='intelligence.py':
   change("    rejected=r'", "    rejected=r'демонстрационн|смотрите вниз|тестов[а-я]* карточк|из-под пальцев|взлететь|вот две подписи|как языковая модель|")
   change("    raw=local_model(prompt,creative=True)", """    if theme=='Идея применения':prompt+=' Покажите конкретный способ использования. Не описывайте карточку или интерфейс.'
    raw=local_model(prompt,creative=True)""")
   change('timeout=55 if creative','timeout=22 if creative')
   change("    return dict(source='ИИ',line=lines[0] if lines else '',options=lines,notice='' if lines else ('Нет свежего варианта. Уточните деталь или смените тему.' if raw else 'Модель не ответила. Повторите позже.'))",r"""    if lines:return dict(source='ИИ',line=lines[0],options=lines,notice='')
    title=' '.join(name.split())[:95]
    if re.search(r'[<>@#]|https?://|www\.|скидк|бесплат|гарант|\d+%',title,re.I):title='Изделие на фото'
    lead=title+' — '
    drafts={
      'Вопрос читателям':[lead+'вы бы выбрали для себя или в подарок?', 'Что первым привлекло ваш взгляд — цвет или форма? '+title+'.'],
      'Знакомство с изделием':[title+'. Откройте фото покрупнее. Какая деталь первой бросилась вам в глаза?', 'Знакомьтесь, '+title+'. В карточке можно рассмотреть работу и уточнить детали у мастера.'],
      'Идея применения':[title+'. Представьте, кому из близких вы бы это подарили. Что написали бы на открытке?', 'Какой повод вы бы выбрали для такого подарка? '+title+'.']
    }[theme]
    if re.search(r'(?i)\bброшь\b',title):
        drafts.insert(0,{'Вопрос читателям':'Куда бы вы прикололи эту брошь — на лацкан или на шарф?', 'Знакомство с изделием':title+'. Попробуйте мысленно примерить брошь к любимому пальто. Какой цвет фона выберете?', 'Идея применения':'Соберите шарф у плеча и добавьте брошь. '+title+' на однотонном фоне — как вам такая пара?'}[theme])
    from difflib import SequenceMatcher
    fresh=[x for x in drafts if all(SequenceMatcher(None,x.casefold(),y.casefold()).ratio()<.82 for y in old)]
    return dict(source='Редакторский черновик',line=(fresh or drafts)[0],options=[],drafts=fresh or drafts[:1],notice=('Проверьте перед сохранением.' if fresh else 'Уже использовался. Измените перед сохранением.'))""")
  elif name=='public/social.js':
   change("const seen=[area.value,...Array.from(box.children,b=>b.textContent)].filter(Boolean)","""const seen=[area.value,...Array.from(box.children,b=>b.textContent)].filter(Boolean).slice(0,4)
 const angle=item.querySelector('[data-angle]').value,detail=item.querySelector('[data-detail]').value""")
   change("  if(!result.options?.length){label.textContent=result.notice||'Нет новых вариантов';return}","""  if(angle!==item.querySelector('[data-angle]').value||detail!==item.querySelector('[data-detail]').value){label.textContent='Данные изменились. Обновите варианты.';return}
  if(!result.options?.length)result.options=result.drafts||[]
  if(!result.options.length)throw Error('Нет вариантов')""")
   change("label.textContent=result.source+' · Нажмите", "label.textContent=result.source+' · '+(result.notice||'')+' Нажмите")
   change("}catch(err){label.textContent=err.message}finally{delete item.dataset.working}", """}catch(err){
  label.textContent='Ошибка запроса. Проверьте соединение. Черновик для правки.'
  if(!area.value&&!area.dataset.edited)area.value='Посмотрите на фото поближе. Что вам запомнилось первым — цвет или форма?'
 }finally{delete item.dataset.working}""")
  elif name=='public/app.js':
   change("const sketch=o.sketches?.at(-1)?.status","""const sketch=o.sketches?.at(-1)?.status
 if(o.status==='accepted'&&!sketch&&needsSketch8(o))return [!b,b?'Ждём эскиз':'Отправьте эскиз покупателю']""")
   change("(!o.sketches.length||o.sketches.at(-1).status==='approved')","((!needsSketch8(o)&&!o.sketches.length)||o.sketches.at(-1)?.status==='approved')")
   change("const today=new Date(),late=", """const key8=location.hash.split('/')[2]||''
 const today=/^\\d{4}-\\d{2}-\\d{2}$/.test(key8)&&Number.isFinite(Date.parse(key8))?new Date(key8+'T12:00:00'):new Date(),late=""")
   change("return tit('Сроки на 7 дней')","""const jump=n=>{const t=new Date(today);t.setDate(t.getDate()+n);return 'calendar/'+w.id+'/'+localDay(t)}
 return tit('7 дней с '+ruDate(localDay(today)))+row(btn(jump(-7),'‹ Неделя',true)+btn('calendar/'+w.id,'Сегодня',true)+btn(jump(7),'Неделя ›',true))""")
   change("return panel(sub('Оценка", """return (o.status==='new'?'<div class="calc8" data-cost="'+Number(r.cost)+'" aria-live="polite"></div>':'')+panel(sub('Оценка""")
   s=r"""
function needsSketch8(o){return (o.note||'').split(/\r?\n/).includes('Прошу согласовать эскиз до изготовления.')}
document.addEventListener('input',e=>{
 if(!e.target.matches('form[data-f="offered"] [name="price"]'))return
 const el=document.querySelector('.calc8'),n=e.target.valueAsNumber
 if(el)el.textContent=n>0?'По предложению · '+rub(n-Number(el.dataset.cost))+' · маржа '+((n-el.dataset.cost)*100/n).toFixed(1)+'%':''
})
document.addEventListener('click',e=>{
 const button=e.target.closest('[data-quote8]')
 if(!button)return
 const area=document.querySelector('form[data-f="messages"] textarea')
 if(!area)return
 const msg=button.closest('.bubble').querySelector('p')?.textContent||'Фото'
 const text='«'+msg.slice(0,110)+'»\n'+area.value
 if(text.length>area.maxLength)return toast('Сократите сообщение')
 area.value=text;area.focus();area.setSelectionRange(text.length,text.length)
})
""" +s
  elif name=='public/orders.js':
   change("sub(m.created_at+' UTC')","""sub(new Date(m.created_at.replace(' ','T')+'Z').toLocaleString('ru-RU'))+'<button type="button" class="light quote8" data-quote8>Ответить</button>'""")
  elif name=='public/catalog.js':
   change("  const {cover,remove}=e.target.dataset","  if(e.target.closest('[data-recognize]'))return\n  const {cover,remove}=e.target.dataset")
   change('data-remove="'+"""'+i+'"""+'"', 'data-recognize data-index8="'+"""'+i+'"""+'">Анализ фото</button><button type="button" class="remove" data-remove="'+"""'+i+'"""+'"')
   change('class="remove" aria-label="Удалить фото \'+(i+1)+\'" data-recognize','class="light" data-recognize')
   change('class="remove" data-remove=', 'class="remove" aria-label="Удалить фото \'+(i+1)+\'" data-remove=')
  elif name=='public/intelligence.js':
   change('const f=b.form,photo=f.photosList[0]', 'const f=b.form,index=Number(b.dataset.index8||0),photo=f.photosList[index]')
   change(" b.disabled=true\n root.textContent='Готовлю", " const run8=Symbol();f.run8=run8\n b.disabled=true\n root.textContent='Готовлю")
   change('if(!f.isConnected||photo!==f.photosList[0])','if(f.run8!==run8)return\n  if(!f.isConnected||photo!==f.photosList[index])')
   change("sub(res.source)","sub('Фото '+(index+1)+' · '+res.source)")
   change("}catch(err){root.textContent=err.message}", "}catch(err){if(f.run8===run8)root.textContent=err.message}")
  else:
   s+="""
.calc8:not(:empty){position:sticky;top:64px;background:#e2f5ee;color:#165548;border-radius:12px;padding:12px;z-index:2}
.quote8{min-height:40px;padding:6px 12px}
@media(max-width:520px){#photos .item{flex-wrap:wrap;gap:6px}#photos button,[data-options] button{min-height:44px;white-space:normal;height:auto;overflow-wrap:anywhere}#thread p{white-space:pre-line}.week7>div{min-height:58px}}
"""
  if name.endswith('.py'):compile(s,name,'exec')
  files[f]=s
 return files
def install():
 os.umask(0o077)
 if os.getuid() or socket.gethostname().split('.')[0]!='vm183730' or ' 48.102.12.59/' not in sp.check_output(['ip','-4','-o','addr'],text=True):sys.exit('Wrong VPS')
 root=Path('/opt/pushok-stage');base=Path('/opt/pushok-infra');agent=base/'integrations.py'
 files=edit(root,agent)
 backup=Path(tempfile.mkdtemp(dir=base,prefix='before-studio8-'))
 print('Backup',backup)
 for f in files:shutil.copy2(f,backup/f.name)
 sp.run([str(base/'tasks.sh'),'backup_infra'],check=True)
 def restart():sp.run(['systemctl','restart','pushok-stage'],check=True);time.sleep(3)
 try:
  for f,v in files.items():f.write_text(v)
  restart()
  data=json.loads(sp.check_output(['curl','-fsS','http://127.0.0.1:18787/api/state']))
  if "creativePlan" not in data:raise ValueError()
  if b"function needsSketch8" not in sp.check_output(["curl","-fsS","http://127.0.0.1:18787/app.js"]):raise ValueError("Missing dashboard")
 except BaseException:
  for f in files:shutil.copy2(backup/f.name,f)
  restart();raise
 print('STUDIO8 READY')
if __name__=='__main__':install()
