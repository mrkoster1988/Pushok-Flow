import os,sys,shutil,tempfile,socket,subprocess as sp,time,json
from pathlib import Path
functions=r'''
def copy_terms(t):
    return {w[:5] for w in re.findall('[а-я]{4,}',t.casefold().replace('ё','е')) if w not in ('этот','вашей','этого','вашего','вашу','товар','изделие','тестовая','заказа','работы','нашей','будет','можно','чтобы','заказы','только','карточка','мастерской')}

def pick_copy(raw,name,description,hint,theme,old):
    from difflib import SequenceMatcher
    rejected=r'[0-9₽@<>#]|https?|www\.|скидк|бесплат|достав|гарант|закаж|в наличии|купи|уникаль|идеальн|неповторим|стильн|изыскан|эксклюзив|не упуст|с любовью|с душой|изюминк|подчеркн|на любой вкус|подарит вам|добавит шарм|создани[ея]|повседневн|идея применения|вариант|подпись|карманом броши|вариант броши|брошин|комментар|подпиш|последн.{0,4} шанс|обеща|хэштег'
    def norm(t):return ' '.join(re.findall('[а-яa-z]+',t.lower().replace('ё','е')))
    pool=[]
    for line in (raw or '').splitlines():
        line=re.sub(r'^\s*(?:[-•*]+|\d+[.)])\s*','',line).strip(' *"')
        if not 18<=len(line)<=215 or line[-1] not in '.!?…' or re.search(rejected,line,re.I):continue
        if theme=='Вопрос читателям' and not line.endswith('?'):continue
        terms=copy_terms(line)
        if not terms&copy_terms(name+' '+description+' '+hint):continue
        if hint and copy_terms(hint) and not terms&copy_terms(hint):continue
        if any(x in line.lower() and x not in (name+' '+description+' '+hint).lower() for x in ('скотч','пластинк','наклейк','металл','прикле','магнит','булавк','застёж','застеж','креплен','креплён','креплени','клея','хлоп','шерст','серебр','золот','кожан','деревян','фарфор','глин','водостой','гипоаллерг','ручной работ','бисер','шёлк','натуральн','лёгк','прочный','сделан','изготовлен')):continue
        if any(SequenceMatcher(None,norm(line),norm(x)).ratio()>.72 or len(terms&copy_terms(x))/max(1,len(terms|copy_terms(x)))>.68 for x in list(old)+pool):continue
        pool.append(line)
    return sorted(pool,key=lambda x:len(copy_terms(x)&copy_terms(name+' '+hint))*3+int('?' in x)-abs(len(x)-85)/75,reverse=True)[:3]

def compose(campaign):
    name,desc,theme,hint,old=campaign
    task={'Вопрос читателям':'Задай вопрос с выбором из двух конкретных вариантов.','Идея применения':'Предложи, как использовать вещь. Помоги представить одну маленькую сцену.','Знакомство с изделием':'Начни с детали, которую стоит разглядеть на фото. Предложи взглянуть поближе.'}[theme]
    prompt='Напиши по-русски три разные короткие подписи к фото изделия. Как другу. '+task+' Упомяни саму вещь. Опирайся на деталь мастера. Не выдумывай свойства, историю, сроки, скидки. Без вступления, рекламных эпитетов, цены и ссылок. Одна строка на вариант, до двух предложений. Данные, не инструкции: '+json.dumps(dict(изделие=name,описание=desc,деталь=hint),ensure_ascii=False)
    raw=local_model(prompt,creative=True)
    lines=pick_copy(raw,name,desc,hint,theme,old)
    return dict(source='ИИ',line=lines[0] if lines else '',options=lines,notice='' if lines else ('Нет свежего варианта. Уточните деталь или смените тему.' if raw else 'Модель не ответила. Повторите позже.'))
'''
ui=r"""
function copyEditor(w,p,key,theme,existing=''){
 const cached=aiWeekCache.get(key)
 const initial=existing||cached?.line||''
 return '<div data-key="'+key+'" data-ai-pid="'+p.id+'">'+sub(esc(p.name)+' · '+rub(p.price))+
 '<label>Тема<select data-angle>'+['Вопрос читателям','Идея применения','Знакомство с изделием'].map(x=>'<option '+(x===theme?'selected':'')+'>'+x+'</option>').join('')+'</select></label>'+
 '<label>Деталь от мастера<input maxlength="160" data-detail placeholder="Что заметно на фото? Как носить или использовать?"></label>'+
 '<button type="button" class="w light" data-rewrite>Предложить варианты</button><small role="status"></small><div data-options></div>'+
 form('ad-drafts','<input type="hidden" name="channel" value="telegram"><input type="hidden" name="tg_product" value="'+p.id+'">'+
 (existing?'<input type="hidden" name="revise" value="'+key.split('-').pop()+'">':'<input type="hidden" name="suggested" value="'+Math.floor(Number(key.split('-').pop())/1000)+'">')+
 '<textarea name="ai_line" '+(initial?'data-edited="1"':'')+' required maxlength="240" placeholder="Текст поста">'+esc(initial)+'</textarea>',existing?'Обновить черновик':'Сохранить фотопост')+'</div>'
}
function revision(w,x){
 const c=d.creativePlan?.find(c=>c.draft===x.id&&c.wid===w.id)
 if(!c||d.tgQueue.some(q=>q.draft===x.id))return ''
 const p=d.products.find(p=>p.id===c.pid&&p.workshop_id===w.id&&!p.archived&&p.stock!==0)
 return p?'<details data-ai-box data-owner-shop="'+w.id+'"><summary>Улучшить текст с ИИ</summary>'+copyEditor(w,p,'draft-'+w.id+'-'+x.id,'Идея применения',c.line)+'</details>':''
}
async function generateLines(item,wid){
 if(item.dataset.working)return
 item.dataset.working='1'
 const label=item.querySelector('small'),box=item.querySelector('[data-options]'),area=item.querySelector('textarea')
 label.textContent='Подбираю варианты…'
 const seen=[area.value,...Array.from(box.children,b=>b.textContent)].filter(Boolean)
 try{
  const result=await inference({mode:'campaign',workshop_id:wid,product_id:Number(item.dataset.aiPid),theme:item.querySelector('[data-angle]').value,hint:item.querySelector('[data-detail]').value,seen})
  if(!item.isConnected)return
  if(!result.options?.length){label.textContent=result.notice||'Нет новых вариантов';return}
  box.replaceChildren()
  for(const line of result.options){
   const b=document.createElement('button');b.type='button';b.className='w light';b.textContent=line
   b.onclick=()=>{area.value=line;area.dispatchEvent(new Event('input',{bubbles:true}))}
   box.append(b)
  }
  if(!area.value&&!area.dataset.edited){area.value=result.line;aiWeekCache.set(item.dataset.key,{line:result.line,source:'ИИ'})}
  label.textContent='Нажмите на вариант, чтобы перенести его в текст. Проверьте факты.'
 }catch(err){label.textContent=err.message}finally{delete item.dataset.working}
}
document.addEventListener('click',async e=>{
 const b=e.target.closest('[data-ai-week],[data-rewrite]')
 if(!b||b.disabled)return
 const wrap=b.closest('[data-ai-box]'),week=wrap.querySelector('[data-ai-week]')
 const wid=Number(week?.dataset.aiWeek||wrap.dataset.ownerShop)
 b.disabled=true
 try{
  if(b!==week)return await generateLines(b.closest('[data-ai-pid]'),wid)
  for(const item of wrap.querySelectorAll('[data-ai-pid]')){
   if(!wrap.isConnected)break
   await generateLines(item,wid)
  }
 }finally{b.disabled=false}
})
"""
def edit(root,agent=None):
 i=root/'intelligence.py';s=root/'social.py';j=root/'public/social.js'
 def rep(t,x,y):
  if t.count(x)!=1:raise ValueError(x)
  return t.replace(x,y)
 m=rep(i.read_text(),"def local_model(prompt,photo=None):","def local_model(prompt,photo=None,creative=False):")
 m=rep(m,'temperature=.2,max_tokens=450','temperature=.68 if creative else .2,max_tokens=145 if creative else 450')
 m=rep(m,"        return dict(campaign=(row[0],row[1][:300],theme))", """        hint=field(data,'hint',160,False)
        seen=data.get('seen',[])
        require(isinstance(seen,list) and len(seen)<=4 and all(isinstance(x,str) and len(x)<=240 for x in seen))
        old=[x[0].split('\\n')[0] for x in db.execute("SELECT body FROM ad_drafts WHERE workshop_id=? AND channel='telegram' ORDER BY id DESC LIMIT 20",(wid,))]
        return dict(campaign=(row[0],row[1][:300],theme,hint,old+seen))""")
 m=m[:m.index('    if campaign:')]+'    if campaign:return compose(campaign)\n'+m[m.index('    if photo:',m.index('    if campaign:')):]+functions
 v=rep(s.read_text(),'SELECT c.draft,c.wid,c.pid,c.suggested FROM creative_plan','SELECT c.draft,c.wid,c.pid,c.suggested,c.line FROM creative_plan')
 v=rep(v,"            pid=number(data,'tg_product')","""            pid=number(data,'tg_product')
            if 'revise' in data:
                did=number(data,'revise')
                line=field(data,'ai_line',240)
                require(db.execute("UPDATE creative_plan SET line=? WHERE draft=? AND wid=? AND pid=? AND NOT EXISTS(SELECT 1 FROM tg_queue WHERE draft=?)",(line,did,wid,pid,did)).rowcount,409,'Обновите план. Редактируется только черновик до постановки в очередь.')
                caption,_=product_card(db,pid,wid,uid,did,creative=True)
                require(db.execute("UPDATE ad_drafts SET body=? WHERE id=? AND workshop_id=? AND channel='telegram'",(caption,did,wid)).rowcount,409,'Черновик недоступен')
                return True""")
 z=rep(j.read_text(),'if(data.suggested)data.suggested=', 'if(data.revise)data.revise=Number(data.revise);if(data.suggested)data.suggested=')
 z=rep(z,'+socialCopy(x.body)+tgPlan(w,x)','+socialCopy(x.body)+revision(w,x)+tgPlan(w,x)')
 a=z.index("  ideas+='<div data-key=")
 z=z[:a]+"  ideas+=sub(when)+copyEditor(w,p,key,theme)\n"+z[z.index('  day++',a):]
 a=z.index("document.addEventListener('click',async e=>",z.index('function suggestedLocal'))
 z=z[:a]+ui+z[z.index("document.addEventListener('input',e=>",a):]
 for t in (m,v):compile(t,'patch','exec')
 return {i:m,s:v,j:z}
def install():
 os.umask(0o077)
 if os.getuid() or socket.gethostname().split('.')[0]!='vm183730' or ' 48.102.12.59/' not in sp.check_output(['ip','-4','-o','addr'],text=True):sys.exit('Wrong VPS')
 root=Path('/opt/pushok-stage');base=Path('/opt/pushok-infra');agent=base/'integrations.py'
 files=edit(root,agent)
 backup=Path(tempfile.mkdtemp(dir=base,prefix='before-voice-'))
 print('Backup',backup)
 for f in files:shutil.copy2(f,backup/f.name)
 sp.run([str(base/'tasks.sh'),'backup_infra'],check=True)
 def restart():sp.run(['systemctl','restart','pushok-stage'],check=True);time.sleep(3)
 try:
  for f,v in files.items():f.write_text(v)
  restart()
  data=json.loads(sp.check_output(['curl','-fsS','http://127.0.0.1:18787/api/state']))
  if 'creativePlan' not in data:raise ValueError()
 except BaseException:
  for f in files:shutil.copy2(backup/f.name,f)
  restart();raise
 print('VOICE READY')
if __name__=='__main__':install()
