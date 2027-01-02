;(()=>{
if(location.origin!=='https://chat.pushok.shop'||window!==parent||window.pushok251)return
window.pushok251=true
const origin='https://market.pushok.shop',client=()=>window.mxMatrixClientPeg?.get()
let frame,identity,uid,seen=-1,busy=false,picture,closing=false,last=0
function send(type,data={}){
 frame?.contentWindow?.postMessage({type,...data},origin)
}
function reset(){
 frame?.remove();frame=null;identity=null;uid=null;seen=-1;picture=undefined
}
function active(c){
 return c&&client()===c&&identity===c.getUserId()&&!c.isGuest()
}
function tick(){
 if(closing)return
 const c=client(),id=c?.getUserId()
 if(!active(c))reset()
 if(!id||c.isGuest()||!/^@[^:]+:matrix[.]pushok[.]shop$/.test(id)||!document.body)return
 if(!frame){
  identity=id
  frame=document.createElement('iframe')
  frame.hidden=true;frame.title='Связь с Пушок ID';frame.referrerPolicy='no-referrer'
  frame.src=origin+'/#profile922'
  frame.onload=()=>{last=0;tick()}
  document.body.append(frame);return
 }
 const count=c.getRooms().filter(r=>r.getMyMembership()==='join').reduce((n,r)=>n+r.getUnreadNotificationCount(),0)
 if(Number.isSafeInteger(count)&&count>=0&&(Date.now()-last>4500)){
  send('chat251',{id,count});last=Date.now()
 }
}
window.addEventListener('message',async e=>{
 const c=client(),v=e.data
 if(!frame||e.source!==frame.contentWindow||e.origin!==origin||!active(c)||!v||identity!==v.id||closing)return
 if(v.type==='exit251'&&uid&&uid===v.uid&&!busy){
  if(!window.mxDispatcher?.dispatch)return
  closing=true
  window.mxDispatcher.dispatch({action:'logout'})
  for(let i=0;i<60;i++){
   await new Promise(r=>setTimeout(r,250))
   if(!client()){send('exitDone251',{uid,id:identity});break}
  }
  closing=false;reset();return
 }
 if(v.type!=='card251'||busy||!Number.isSafeInteger(v.uid)||v.uid<=0||uid&&uid!==v.uid||!Number.isSafeInteger(v.rev)||v.rev<0||typeof v.name!=='string'||!v.name.trim()||v.name.length>60||typeof v.picture!=='string'||v.picture.length>180000)return
 uid=v.uid
 if(v.rev<=seen){send('sync251',{uid,id:identity,ok:true});return}
 busy=true
 const attached=frame
 function check(){if(!active(c)||attached!==frame)throw Error('Profile changed')}
 try{
  const old=await c.getProfileInfo(identity);check()
  if(v.picture&&v.picture!==picture){
   const b=Uint8Array.from(atob(v.picture),x=>x.charCodeAt(0))
   if(b[0]!==255||b[1]!==216||b[2]!==255)throw Error('JPEG')
   const res=await c.uploadContent(new Blob([b],{type:'image/jpeg'}),{includeFilename:false})
   check()
   if(!res.content_uri?.startsWith('mxc://'))throw Error('Upload')
   await c.setAvatarUrl(res.content_uri);check();picture=v.picture
  }else if(!v.picture&&picture){
   await c.setAvatarUrl('');check();picture=''
  }
  if(old.displayname!==v.name){await c.setDisplayName(v.name);check()}
  seen=v.rev
  send('sync251',{uid,id:identity,ok:true})
 }catch{if(attached===frame)send('sync251',{uid,id:identity,ok:false})}
 finally{busy=false}
})
setInterval(tick,5000)
})()
