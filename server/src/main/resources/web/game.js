'use strict';
const $ = id => document.getElementById(id);
const canvas=$('map'), ctx=canvas.getContext('2d'), keys=new Set();
const colors=['#66f4d2','#ff8963'];
let retryDelay=1000, matchId, socket, credentials, me, current, before, stamp=0, seq=0, active=false, retry=true;
let mouse={x:600,y:360}, held=false, reload=false, tap=false;
let walls=[[225,125,55,150],[225,445,55,150],[920,125,55,150],[920,445,55,150],
 [440,190,130,42],[630,488,130,42],[555,314,90,92],[535,55,130,32],[535,633,130,32]]
 .map(([x,y,w,h])=>({x,y,w,h}));
const send=(op,params={})=>{
  if(socket?.readyState===1)socket.send(JSON.stringify({op,...params}));
};
// 与 Snapshot.java 对应。4001 只用于 TCP，WebSocket 直接收到大端序负载。
function decodeSnapshot(buffer){
  const d=new DataView(buffer);
  let i=0;
  const u8=()=>d.getUint8(i++), i16=()=>{const n=d.getInt16(i);i+=2;return n;};
  const i32=()=>{const n=d.getInt32(i);i+=4;return n;};
  const f64=()=>{const n=d.getFloat64(i);i+=8;return n;};
  if(u8()!==1)throw Error('未知快照版本');
  const tick=i32(),left=i32(),blue=i32(),red=i32(),count=u8(),bullets=i16();
  if(count<2||count>10||bullets<0)throw Error('快照数量异常');
  const players=[],shots=[];
  for(let k=0;k<count;k++){
    const len=u8();
    if(!len||len>16)throw Error('玩家名长度异常');
    const name=String.fromCharCode(...new Uint8Array(buffer,i,len));
    i+=len;
    players.push({name,team:u8(),x:i16(),y:i16(),hp:u8(),ammo:u8(),angle:f64(),
      kills:i32(),deaths:i32(),respawn:i16(),reload:i16(),ack:i32()});
  }
  if(i+bullets*9!==buffer.byteLength)throw Error('快照长度异常');
  for(let k=0;k<bullets;k++)shots.push({id:i32(),x:i16(),y:i16(),team:u8()});
  return {type:'frame',data:{tick,left,blue,red,players,shots}};
}
function connect(){
  const ws=socket=new WebSocket((location.protocol==='https:'?'wss://':'ws://')+location.host+'/ws');
  ws.binaryType='arraybuffer';
  ws.onopen=()=>{
    $('status').textContent='● 服务器在线';
    if(credentials)send('login',credentials);
  };
  ws.onclose=()=>{
    active=false; resetKeys();
    $('status').textContent=retry?'○ 重新连接中':'○ 会话已结束';
    if(retry){
      setTimeout(connect,retryDelay*(0.5+Math.random()*0.5));
      retryDelay=Math.min(30000,retryDelay*2);
    }
  };
  ws.onmessage=e=>{
    const {type,data:d}=typeof e.data==='string'?JSON.parse(e.data):decodeSnapshot(e.data);
    switch(type){
      case 'error':
        $('notice').textContent=d;
        if(!me)credentials=null;
        break;
      case 'kick':
        retry=false;credentials=null;panel('已在其他窗口登录','刷新页面重新连接');
        $('match').hidden=true;$('stats').hidden=true;break;
      case 'welcome':
        retryDelay=1000;me=d.name;$('password').value='';
        panel('准备就绪',me+'　/　匹配后由机器人补位');break;
      case 'waiting':
        $('title').textContent='正在匹配';$('hint').textContent='已进入队列 · 等待玩家加入';
        $('match').hidden=true;$('cancel').hidden=false;break;
      case 'lobby':panel('准备就绪',me+'　/　训练港');break;
      case 'start':
        matchId=d.id;walls=d.walls;paintFloor();current=before=null;active=true;
        $('panel').hidden=true;$('hud').hidden=$('life').hidden=false;
        $('board').close();$('status').textContent='● 房间 '+d.id.slice(0,8);
        break;
      case 'delta':
        if(!current||current.tick!==d.base)break;
        d.players=current.players.map(p=>d.players.find(q=>q.name===p.name)||p);
        // 增量还原后，和完整快照共用渲染路径
      case 'frame':
        before=current; current=d;stamp=performance.now();
        $('blue').textContent=d.blue;$('red').textContent=d.red;
        const t=Math.ceil(d.left/30),self=d.players.find(p=>p.name===me);
        $('time').textContent=[Math.floor(t/60),t%60].map(x=>String(x).padStart(2,'0')).join(':');
        $('life').textContent=self.hp?('HP '+self.hp+'　 /　 '+(self.reload?'换弹中':'弹药 '+self.ammo+' · 12')):'复活倒计时 '+Math.ceil(self.respawn/30);
        $('info').textContent='K / D　'+self.kills+' / '+self.deaths+'　·　TICK '+d.tick;
        break;
      case 'end':{
        const row=d.find(r=>r.name===me),p=current?.players.find(p=>p.name===me);
        const diff=current?(current.blue-current.red)*(p?.team===0?1:-1):0;
        panel(!row?'对局中止':diff===0?'平局':diff>0?'胜利':'战败',
          row?row.kills+' 击杀　'+row.deaths+' 阵亡　+'+row.points+' 积分 · 结算中':'请重新匹配');
        break;
      }
      case "saved":if(!active&&d===matchId)$('hint').textContent=$('hint').textContent.replace('结算中','已入账');break;
      case 'stats':
        if(active)break;
        $('ranks').textContent=d.leaders.map((r,i)=>(i+1)+'. '+r.name.padEnd(17)+r.points).join('\n')||'等待首场结算';
        $('history').textContent=d.history.map(r=>r.match.slice(0,6)+'　'+r.kills+' 杀 '+r.deaths+' 死　+'+r.points).join('\n')||'还没有战绩';
        $('board').showModal();break;
    }
  };
}
function panel(title,hint){
  active=false;resetKeys();
  $('status').textContent='● '+me;
  $('title').textContent=title;$('hint').textContent=hint;$('notice').textContent='';
  $('panel').hidden=$('lobby').hidden=$('match').hidden=false;
  $('hud').hidden=$('life').hidden=$('auth').hidden=$('cancel').hidden=true;
}
$('auth').onsubmit=e=>{
  e.preventDefault();
  if(socket.readyState!==1){$('notice').textContent='连接尚未就绪';return;}
  credentials={name:$('name').value,password:$('password').value,binary:true};
  send(e.submitter?.value||'login',credentials);
};
for(const op of ['match','cancel','stats'])$(op).onclick=()=>send(op);
$('logout').onclick=()=>location.reload();
$('close').onclick=()=>$('board').close();
function resetKeys(){keys.clear();held=reload=tap=false;}
window.onblur=resetKeys;
window.onkeydown=e=>{if(active){keys.add(e.code);if(e.code==='KeyR'&&!e.repeat)reload=true;}};
window.onkeyup=e=>keys.delete(e.code);
canvas.onpointermove=e=>{
  const r=canvas.getBoundingClientRect();
  mouse={x:(e.clientX-r.left)*1200/r.width,y:(e.clientY-r.top)*720/r.height};
};
canvas.onpointerdown=e=>{if(e.button===0){canvas.onpointermove(e);held=tap=true;}};
window.onpointerup=()=>held=false;
const axis=(a,b)=>Number(keys.has('Key'+a))-Number(keys.has('Key'+b));
setInterval(()=>{
  if(!active||!current)return;
  const p=current.players.find(p=>p.name===me);
  send('input',{seq:++seq,dx:axis('D','A'),dy:axis('S','W'),angle:Math.atan2(mouse.y-p.y,mouse.x-p.x),fire:tap||held,reload});
  tap=reload=false;
},1000/30);
setInterval(()=>send('ping'),10000);
const floor=document.createElement('canvas');
floor.width=1200;floor.height=720;
function paintFloor(){
  const g=floor.getContext('2d');
  g.fillStyle='#142431';g.fillRect(0,0,1200,720);
  for(let x=0;x<1200;x+=40)for(let y=0;y<720;y+=40){
    g.strokeStyle='#203340';g.strokeRect(x,y,40,40);
    if((x+y)%120===0){g.fillStyle='#52606a';g.fillRect(x,y,2,2);}
  }
  g.textAlign='center';g.font='bold 64px monospace';
  for(let i=0;i<2;i++){
    const x=i?1120:80;
    g.fillStyle=colors[i]+'12';g.fillRect(x-80,0,160,720);
    g.fillStyle=colors[i]+'55';g.fillText(i?'B':'A',x,380);
    g.fillStyle=colors[i];g.fillRect(i?1193:0,0,7,720);
  }
  g.strokeStyle='#50616b';g.beginPath();g.arc(600,360,156,0,Math.PI*2);g.stroke();
  for(const {x,y,w,h} of walls){
    g.fillStyle='#07141e';g.fillRect(x+5,y+8,w,h);
    g.fillStyle='#415465';g.fillRect(x,y,w,h);g.strokeStyle='#91a3a7';g.strokeRect(x,y,w,h);
    g.fillStyle='#2c3e4d';g.fillRect(x+7,y+7,w-14,h-14);
    g.fillStyle='#efb461';g.fillRect(x,y,17,4);g.fillRect(x+w-17,y+h-4,17,4);
  }
}
function circle(x,y,r,c){
  ctx.beginPath();ctx.arc(x,y,r,0,Math.PI*2);ctx.fillStyle=c;ctx.fill();
}
function draw(){
  ctx.drawImage(floor,0,0);
  const blend=Math.min(1,(performance.now()-stamp)/67);
  for(const p of current?.players||[]){
    if(!p.hp)continue;
    const prev=before?.players.find(q=>q.name===p.name);
    const k=p.name===me||!prev?.hp?1:blend;
    const x=p.x+((prev?.x??p.x)-p.x)*(1-k), y=p.y+((prev?.y??p.y)-p.y)*(1-k);
    const c=colors[p.team];
    if(p.name===me){circle(x,y,21,'#fff');circle(x,y,19,'#0c1823');}
    ctx.save();ctx.translate(x,y);ctx.rotate(p.name===me?Math.atan2(mouse.y-y,mouse.x-x):p.angle);
    circle(0,0,15,c);circle(-3,0,9,'#213747');ctx.fillStyle=c;ctx.fillRect(6,-4,22,8);
    ctx.restore();
    ctx.fillStyle='#050d11';ctx.fillRect(x-20,y-27,40,4);
    ctx.fillStyle=c;ctx.fillRect(x-20,y-27,p.hp*.4,4);
    ctx.textAlign='center';ctx.font='bold 14px monospace';ctx.fillStyle='#fff';
    ctx.fillText(p.name===me?'▼ YOU':p.name,x,y-32);
  }
  for(const b of current?.shots||[]){
    circle(b.x,b.y,7,colors[b.team]+'45');circle(b.x,b.y,3,colors[b.team]);
  }
  requestAnimationFrame(draw);
}
paintFloor();draw();connect();
