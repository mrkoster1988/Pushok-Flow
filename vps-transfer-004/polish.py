import os,sys,shutil,tempfile,socket,subprocess as sp,time,json
from pathlib import Path
def edit(root,agent=None):
 f=root/'intelligence.py'
 s=f.read_text()
 def change(old,new):
  nonlocal s
  if s.count(old)!=1:raise ValueError(old)
  s=s.replace(old,new)
 change('timeout=25)','timeout=55 if creative else 25)')
 change('145 if creative','115 if creative')
 change('18<=len(line)','28<=len(line)')
 change('        terms=copy_terms(line)',r'''        if re.search(r'\b(предложи|напиши|начни|придумай|помоги|упомяни|опирайся|задай|сформулируй|призыв|инструкция|читателям|подписи|варианты|клиенту)\b',line,re.I):continue
        if theme=='Вопрос читателям' and not re.search(r'\b(или|либо)\b',line,re.I):continue
        if hint and norm(line)==norm(hint):continue
        terms=copy_terms(line)
        if not terms&copy_terms(name+" "+description):continue''')
 change("    task={'Вопрос читателям':'Задай вопрос с выбором из двух конкретных вариантов.','Идея применения':'Предложи, как использовать вещь. Помоги представить одну маленькую сцену.','Знакомство с изделием':'Начни с детали, которую стоит разглядеть на фото. Предложи взглянуть поближе.'}[theme]", """    task={'Вопрос читателям':'Вопрос с двумя вариантами через слово «или».','Идея применения':'Маленькая бытовая сцена с этим предметом.','Знакомство с изделием':'Одна деталь, ради которой хочется открыть фотографию.'}[theme]""")
 change('Напиши по-русски три разные короткие подписи к фото изделия. Как другу. ', 'Ты мастер. Пишешь покупателю на «вы». Две разные живые подписи к фотографии. ')
 change(' Упомяни саму вещь. Опирайся на деталь мастера.', ' В каждой строке нужно название вещи и деталь от мастера. Не повторяй задание.')
 return {f:s}
def install():
 os.umask(0o077)
 if os.getuid() or socket.gethostname().split('.')[0]!='vm183730' or ' 48.102.12.59/' not in sp.check_output(['ip','-4','-o','addr'],text=True):sys.exit('Wrong VPS')
 root=Path('/opt/pushok-stage');base=Path('/opt/pushok-infra');agent=base/'integrations.py'
 files=edit(root,agent)
 backup=Path(tempfile.mkdtemp(dir=base,prefix='before-polish-'))
 print('Backup',backup)
 for f in files:shutil.copy2(f,backup/f.name)
 sp.run([str(base/'tasks.sh'),'backup_infra'],check=True)
 def restart():sp.run(['systemctl','restart','pushok-stage'],check=True);time.sleep(3)
 try:
  for f,v in files.items():f.write_text(v)
  restart()
  data=json.loads(sp.check_output(['curl','-fsS','http://127.0.0.1:18787/api/state']))
  if "creativePlan" not in data:raise ValueError()
 except BaseException:
  for f in files:shutil.copy2(backup/f.name,f)
  restart();raise
 print('POLISH READY')
if __name__=='__main__':install()
