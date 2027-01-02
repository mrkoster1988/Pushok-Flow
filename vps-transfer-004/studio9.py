import os,sys,shutil,tempfile,socket,subprocess as sp,time,json
from pathlib import Path
def edit(root,agent=None):
 files={}
 for name in ['intelligence.py','public/app.js','public/orders.js','public/social.js','public/intelligence.js','public/maker.css']:
  f=root/name
  s=f.read_text()
  def change(a,b):
   nonlocal s
   if s.count(a)!=1:raise ValueError(name+' version mismatch '+a[:32])
   s=s.replace(a,b)
  if name=='intelligence.py':
   change("    rejected=r'", r"""    rejected=r'тестов|не для заказа|образец|сфотографир|фотографиру|нажмите вниз|картинке изображ|вот ваш|как модель|как ии|доступн.{0,6}заказ|успейте|брошь[а-я]|""")
   change('    name,desc,theme,hint,old=campaign',r"""    name,desc,theme,hint,old=campaign
    demo=bool(re.search('не для заказа',name,re.I))
    if demo:
        name=re.sub(r'(?i)^тестовая\s+|\s*·?\s*не для заказа.*$','',name).strip() or 'Изделие'
        desc=''
    """)
   change("    raw=local_model(prompt,creative=True)", """    prompt+=' Пишите просто и грамотно. Не пересказывайте поля каталога. Не приписывайте покупателю эмоции. Не сообщайте о наличии.'
    raw=local_model(prompt,creative=True)""")
   change("    if campaign:return compose(campaign)", """    if campaign:
        result=compose(campaign)
        if re.search('не для заказа',campaign[0],re.I):
            result['source']='Тест · '+result['source']
            result['notice']='Тестовое изделие. Заказ недоступен.'
            for key in ('drafts','options'):
                if key in result:result[key]=['[Тест · не для заказа] '+x for x in result[key]]
            result['line']='[Тест · не для заказа] '+result['line']
        return result""")
   change("    from difflib import SequenceMatcher\n    fresh=", """    if 'брошь' in name.casefold():
        drafts.insert(0,{'Знакомство с изделием':'Попробуйте мысленно сменить фон. На тёмном жакете или на светлом пальто эта брошь смотрелась бы интереснее?', 'Идея применения':'Обычно брошь носят на лацкане. Попробуйте чуть выше нагрудного кармана — у привычного жакета появится новая деталь.', 'Вопрос читателям':'Где бы вы носили эту брошь — на воротнике пальто или на любимой сумке?'}[theme])
    from difflib import SequenceMatcher
    fresh=""")
   compile(s,name,'exec')
  elif name=='public/app.js':
   change('late=active.filter(o=>o.date<localDay(today))','late=active.filter(o=>o.date<localDay())')
   change("const today=new Date().toLocaleDateString('sv-SE')","const today=localDay()")
   change("return tit('7 дней с '","""const weekly=active.filter(o=>o.date>=localDay(today)&&o.date<=jump(6).split('/').pop())
 return sub('К выдаче за неделю · '+weekly.length+' · ждут эскиз или решение · '+weekly.filter(o=>needsSketch8(o)&&o.sketches?.at(-1)?.status!=='approved').length)+tit('7 дней с '""")
   change(" data.product_id=id\n const extra=", """ data.product_id=id
 if(data.date<localDay())return toast('Выберите сегодняшнюю или будущую дату')
 const extra=""")
   change(" if(a==='offered'){data.status", """ if(a==='offered'&&data.date<localDay())return toast('Укажите актуальную дату выдачи')
 if(a==='offered'){data.status""")
   change("return (o.status==='new'?", """const parts=r.lines.map(l=>{const m=d.materials.find(x=>x.id===l.material_id);return m&&Number.isFinite(m.qty)&&l.qty>m.qty?m.name+' · не хватает '+(l.qty-m.qty)+' '+m.unit:''}).filter(Boolean)
 return (parts.length&&o.status!=='accepted'?panel(sub('На одно изделие без учёта других заказов')+parts.map(x=>txt(x)).join('')):'')+(o.status==='new'?""")
   change("if(a==='review')data.version=Number(data.version)","""if(a==='review'){
 if(data.status==='revision'&&!data.feedback.trim())return toast('Укажите, что изменить в эскизе')
 data.version=Number(data.version)
 }""")
   s=r"""
document.addEventListener('change',e=>{
 if(e.target.id==='filesOnly9')filterChat7()
})
document.addEventListener('click',e=>{
 if(e.target.closest('[data-bottom9]'))document.querySelector('#thread .bubble:not([hidden]):last-of-type')?.scrollIntoView({block:'center'})
})
"""+s
   change("x.hidden=!x.textContent.toLowerCase().includes(q)","x.hidden=(document.getElementById('filesOnly9')?.checked&&!x.querySelector('img'))||!x.textContent.toLowerCase().includes(q)")
   change("textContent=q?'Найдено сообщений", "textContent=(q||document.getElementById('filesOnly9')?.checked)?'Найдено сообщений")
   change("document.querySelector('#thread .bubble:not([hidden]):last-of-type')","Array.from(document.querySelectorAll('#thread .bubble:not([hidden])')).at(-1)")
  elif name=='public/orders.js':
   change('<div aria-live="polite" id="hits7">','<div class="tools9"><label><input id="filesOnly9" type="checkbox"> Только с фото</label><button type="button" data-bottom9>К последнему</button></div><div aria-live="polite" id="hits7">')
   change("if(!buyer&&version?.status", """if(!buyer&&needsSketch8(o)&&!version)html+=sub('Обязателен эскиз. Прикрепите фото и дождитесь решения покупателя.')
  if(!buyer&&version?.status""")
  elif name=='public/intelligence.js':
   change("root.querySelector('button').onclick=()=>{","""const only=document.createElement('button')
  only.type='button';only.className='w light';only.textContent='Перенести только цвет'
  if(f.elements['craft_Цвет'])root.append(only)
  only.onclick=()=>{
   if(photo!==f.photosList[index])return toast('Повторите анализ')
   const color=f.elements['craft_Цвет']
   if(!color.value||confirm('Заменить цвет в карточке?')){color.value=res.color;color.dispatchEvent(new Event('input',{bubbles:true}));toast('Цвет перенесён')}
  }
  root.querySelector('button').onclick=()=>{""")
  elif name=='public/social.js':
   change("  for(const line of result.options){","""  for(const line of result.options){
   if(!line.trim())continue""")
   s+="""
document.addEventListener('input',e=>{
 const item=e.target.closest('[data-ai-pid]')
 if(!item||!e.target.matches('[data-angle],[data-detail]'))return
 item.querySelector('[data-options]').replaceChildren()
 item.querySelector('small').textContent='Тема или деталь изменена. Обновите варианты.'
})
"""
  else:
   s+="""
.tools9{display:flex;align-items:center;justify-content:space-between;gap:6px;flex-wrap:wrap}
.tools9 label{display:flex;align-items:center;gap:7px;margin:0;font-size:14px}
.tools9 input[type=checkbox]{width:20px;height:20px;accent-color:#216b60}
.tools9 button{min-height:44px;background:transparent;color:#216b60;border:0}
@media(max-width:520px){#thread .bubble{max-width:92%;scroll-margin:75px}.compare7 img{max-width:100%;object-fit:contain}.orderdesk input[type=search]{width:100%;box-sizing:border-box}}
"""
  files[f]=s
 return files
def install():
 os.umask(0o077)
 if os.getuid() or socket.gethostname().split('.')[0]!='vm183730' or ' 48.102.12.59/' not in sp.check_output(['ip','-4','-o','addr'],text=True):sys.exit('Wrong VPS')
 root=Path('/opt/pushok-stage');base=Path('/opt/pushok-infra');agent=base/'integrations.py'
 if 'filesOnly9' in (root/'public/app.js').read_text() and 'Тестовое изделие. Заказ недоступен.' in (root/'intelligence.py').read_text():
  print('STUDIO9 already present');return
 files=edit(root,agent)
 backup=Path(tempfile.mkdtemp(dir=base,prefix='before-studio9-'))
 print('Backup',backup)
 for f in files:shutil.copy2(f,backup/f.name)
 sp.run([str(base/'tasks.sh'),'backup_infra'],check=True)
 def restart():sp.run(['systemctl','restart','pushok-stage'],check=True);time.sleep(3)
 try:
  for f,v in files.items():f.write_text(v)
  restart()
  data=json.loads(sp.check_output(['curl','-fsS','http://127.0.0.1:18787/api/state']))
  if "creativePlan" not in data:raise ValueError()
  if b"filesOnly9" not in sp.check_output(["curl","-fsS","http://127.0.0.1:18787/app.js"]):raise ValueError("Missing dashboard")
 except BaseException:
  for f in files:shutil.copy2(backup/f.name,f)
  restart();raise
 print('STUDIO9 READY')
if __name__=='__main__':install()
