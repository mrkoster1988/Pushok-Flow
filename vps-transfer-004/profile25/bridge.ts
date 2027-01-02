// Functions for an explicitly paired, active Element device. No account discovery or token storage.
type Client = {
 getUserId():string|null
 getDeviceId():string|null
 getRooms():Array<{getMyMembership():string;getUnreadNotificationCount():number}>
 getProfileInfo(id:string):Promise<{displayname?:string, avatar_url?:string}>
 uploadContent(blob:Blob):Promise<{content_uri:string}>
 setAvatarUrl(url:string):Promise<unknown>
 setDisplayName(name:string):Promise<unknown>
}
export type Link={uid:number;mxid:string;device:string}
type Card={uid:number;rev:number;linked:boolean;name:string;picture:string}
export function bridge(link:Link, active:()=>Client|null) {
 const client=active()
 if(!client || !link.device || !/^@[^:]+:matrix\.pushok\.shop$/.test(link.mxid) || !Number.isSafeInteger(link.uid)||link.uid<=0)throw Error('Missing pairing')
 const target=Object.freeze({...link})
 let closed=false,busy=false,rev=-1,previousAvatar:string|undefined
 function current(){
  const c=active()
  if(closed||!c||c!==client||c.getUserId()!==target.mxid||c.getDeviceId()!==target.device)throw Error('Account changed')
  return c
 }
 current()
 return {
  total(uid:number,questions:number,notices:number){
   if(uid!==target.uid)throw Error('Wrong profile')
   const counts=current().getRooms().filter(r=>r.getMyMembership()==='join').map(r=>r.getUnreadNotificationCount())
   return [questions,notices,...counts].reduce((s,n)=>{
    if(!Number.isSafeInteger(n)||n<0||!Number.isSafeInteger(s+n))throw Error('Bad count')
    return s+n
   },0)
  },
  async apply({uid,rev:next,name,picture,linked}:Card){
   current()
   if(!linked||uid!==target.uid||!Number.isSafeInteger(next)||next<0||!name.trim()||name.length>60||picture.length>180000)throw Error('Invalid card')
   if(busy||next<=rev)return false
   busy=true
   try{
    const old=await current().getProfileInfo(target.mxid)
    if(picture&&picture!==previousAvatar){
     const bytes=Uint8Array.from(atob(picture),c=>c.charCodeAt(0))
     if(bytes[0]!==255||bytes[1]!==216||bytes[2]!==255)throw Error('JPEG expected')
     const file=await current().uploadContent(new Blob([bytes],{type:'image/jpeg'}))
     if(!file.content_uri.startsWith('mxc://'))throw Error('Upload failed')
     await current().setAvatarUrl(file.content_uri)
     previousAvatar=picture
    }else if(!picture&&previousAvatar&&old.avatar_url){
     await current().setAvatarUrl('')
     previousAvatar=undefined
    }
    if(old.displayname!==name)await current().setDisplayName(name)
    current();rev=next
    return true
   }finally{busy=false}
  },
  async end(uid:number, confirmed:boolean, exitElement:()=>Promise<void>, exitShop:()=>Promise<void>){
   if(!confirmed||uid!==target.uid||busy)throw Error('Not confirmed or busy')
   current();closed=true
   const [chat,shop]=await Promise.allSettled([Promise.resolve().then(exitElement),Promise.resolve().then(exitShop)])
   return {localElement:chat.status==='fulfilled'&&!active(),shop:shop.status==='fulfilled',idLogoutVerified:false,remoteRevocationVerified:false}
  }
 }
}
