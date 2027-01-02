import {bridge} from './bridge.ts'
import assert from 'node:assert/strict'
const link={uid:5,device:'sample',mxid:'@test:matrix.pushok.shop'}
let actions=[],active=true
const c={getUserId:()=>link.mxid,getDeviceId:()=>link.device,getRooms:()=>['join','leave'].map((m,i)=>({getMyMembership:()=>m,getUnreadNotificationCount:()=>i?12:4})),getProfileInfo:async()=>({}),setDisplayName:async n=>actions.push(n),uploadContent:async()=>({content_uri:'mxc://matrix.pushok.shop/file'}),setAvatarUrl:async a=>actions.push(a)}
const a=bridge(link,()=>active?c:null),card={uid:5,linked:true,rev:3,name:'Проба',picture:'/9j/'}
assert.equal(a.total(5,2,1),7)
await assert.rejects(a.apply({...card,uid:7}))
await assert.rejects(a.apply({...card,picture:'YWJj'}))
assert.equal(await a.apply(card),true)
assert.equal(await a.apply(card),false)
assert.deepEqual(actions,['mxc://matrix.pushok.shop/file','Проба'])
link.device='new';assert.throws(()=>a.total(5,0,0));link.device='sample'
await assert.rejects(a.end(5,false))
assert.deepEqual(await a.end(5,true,async()=>active=false,async()=>{throw Error()}),{localElement:true,shop:false,idLogoutVerified:false,remoteRevocationVerified:false})
assert.throws(()=>a.total(5,1,1))
console.log('bridge logic OK')
