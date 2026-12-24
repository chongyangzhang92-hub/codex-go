'use strict';

// Only a signed-in user who opted in on this browser may receive chat alerts.
// The cursor is a server sequence number. Message text stays out of storage and notifications.
let roomWatch=null,roomView=null;
const chatPreference=uid=>'cg-chat-alerts-v1:'+uid;
const chatMarker=uid=>'cg-chat-seen-v1:'+uid;
const chatAvailable=()=>window.isSecureContext&&'Notification' in window&&'serviceWorker' in navigator;
function alertsOn(uid){
  try{return !!uid&&chatAvailable()&&Notification.permission==='granted'&&localStorage.getItem(chatPreference(uid))==='on'}
  catch{return false}
}
async function chatWorker(){
  await navigator.serviceWorker.register('./sw.js',{scope:'./'});
  return navigator.serviceWorker.ready;
}
async function closeAlerts(){
  if(!('serviceWorker' in navigator))return;
  try{
    const sw=await navigator.serviceWorker.getRegistration('./');
    if(sw)for(const n of await sw.getNotifications({tag:'cg-global-chat'}))n.close();
  }catch{}
}
async function alertChat(watch,item){
  const {uid}=watch;
  if(!item||item.mine||!alertsOn(uid)||roomWatch!==watch)return;
  const notify=async()=>{
    const sw=await chatWorker();
    if(roomWatch!==watch||!alertsOn(uid)||uid!==state.user?.id)return;
    const marker=chatMarker(uid);
    if(Number(localStorage.getItem(marker))>=item.id)return;
    localStorage.setItem(marker,String(item.id));
    await sw.showNotification('codex go · '+labels.chat,{
      body:t('聊天室有新消息，点按查看。','New messages in global chat. Tap to open.'),
      icon:new URL('./icon.svg',location.href).href,
      tag:'cg-global-chat',renotify:true,data:{language:zh?'zh':'en'}
    });
  };
  // Serialize the shared cursor across tabs. Older browsers still collapse matching tags.
  if(navigator.locks)await navigator.locks.request('cg-chat:'+uid,notify);
  else await notify();
}
async function requestRoom(query='',signal){
  const response=await fetch('./api/chat'+query,{cache:'no-store',signal});
  const data=await response.json();
  if(!response.ok)throw Error(data.error);
  if((data.user?.id||null)!==(state.user?.id||null))throw Error('accountChanged');
  return data;
}
function stopWatching(){
  const watch=roomWatch;
  roomWatch=null;
  if(!watch)return;
  clearTimeout(watch.retry);
  clearTimeout(watch.deadline);
  watch.controller?.abort();
}
function chatLeave(){
  roomView=null;
  if(!alertsOn(roomWatch?.uid))stopWatching();
}
function chatSession(view){
  if(roomWatch?.uid!==state.user?.id)stopWatching();
  if(view!=='chat'&&alertsOn(state.user?.id))watchRoom();
}
function watchRoom(){
  const uid=state.user?.id||null;
  if(!roomView&&!alertsOn(uid))return stopWatching();
  if(roomWatch&&roomWatch.uid===uid){
    if(roomWatch.cursor!==null)roomView?.initial(roomWatch);
    return;
  }
  stopWatching();
  const watch={uid,cursor:null,messages:[],more:false,retries:0};
  roomWatch=watch;
  const update=async()=>{
    if(roomWatch!==watch)return;
    watch.reconnect=null;
    const initial=watch.cursor===null;
    watch.controller=new AbortController();
    watch.deadline=setTimeout(()=>watch.controller.abort(),initial?15000:30000);
    try{
      const data=await requestRoom(initial?'':'?after='+watch.cursor+'&wait=20',watch.controller.signal);
      if(roomWatch!==watch)return;
      if(!Number.isSafeInteger(data.cursor)||data.cursor<0)throw Error('server');
      const removed=new Set(data.removed||[]);
      const added=data.items.filter(m=>!removed.has(m.id)&&(initial||m.id>watch.cursor));
      watch.messages=watch.messages.filter(m=>!removed.has(m.id)).concat(added);
      if(initial)watch.more=data.more;
      if(watch.messages.length>100){
        watch.messages=watch.messages.slice(-100);
        watch.more=true;
      }
      watch.cursor=data.cursor;
      watch.retries=0;
      roomView?.status(true);
      if(initial)roomView?.initial(watch);
      else {
        roomView?.update(added,removed);
        const newest=added.filter(item=>!item.mine).at(-1);
        if(newest&&alertsOn(uid))alertChat(watch,newest).catch(()=>roomView?.notifyError());
      }
    }catch(e){
      if(roomWatch!==watch)return;
      if(e.message==='accountChanged'||e.message==='signIn'){
        stopWatching();closeAlerts();
        if(roomView){dirty=false;route()}
        return;
      }
      watch.retries++;
      watch.reconnect=update;
      roomView?.status(false);
    }finally{
      clearTimeout(watch.deadline);
      if(roomWatch===watch){
        if(!roomView&&!alertsOn(uid))stopWatching();
        else watch.retry=setTimeout(update,watch.retries?Math.min(30000,1000*2**Math.min(5,watch.retries-1))+Math.random()*500:60);
      }
    }
  };
  update();
}
window.addEventListener('storage',event=>{
  if(event.key==='community-session'){
    stopWatching();closeAlerts();
  }else if(event.key===chatPreference(state.user?.id)){
    roomView?.preference();
    watchRoom();
    if(!alertsOn(state.user?.id))closeAlerts();
  }
});
window.addEventListener('pagehide',stopWatching);
window.addEventListener('online',()=>{
  if(roomWatch?.reconnect){
    clearTimeout(roomWatch.retry);
    const resume=roomWatch.reconnect;
    roomWatch.reconnect=null;
    resume();
  }
});
function chatRoom(ticket){
  const uid=state.user?.id;
  $('main').innerHTML=back()+`<section class="room box">
    <div class="room-head">
      <div><h1>${icon('globe')} ${labels.chat}</h1>
      <div role="status" id="chat-status" class="hint">${t('正在连接…','Connecting…')}</div></div>
      ${uid?`<button class="notify" id="notify" role="switch" aria-checked="false">
        ${icon('bell')} ${t('聊天室新消息通知','New chat notifications')} <span></span></button>`:''}
    </div>
    <p class="room-info hint">${t('对话公开可见，请勿发送个人信息和密钥。','This room is public. Keep personal details and credentials private.')}
    ${uid?t('开启后，社区页面运行期间可收到提醒。','Alerts work while the community page is running.'):''}</p>
    <div class="room-scroll" id="scroll-room">
      <button id="older" hidden>${t('更早的消息','Earlier messages')}</button>
      <div id="room-list" role="log" aria-label="${labels.chat}" aria-relevant="additions"></div>
      <div id="room-empty" class="empty" hidden>${icon('chat')}<h3>${t('发出第一条消息','Start the conversation')}</h3>
      <p>${t('提个问题，或分享今天写的代码。','Ask a question or share what you built today.')}</p></div>
    </div>
    <button id="jump" hidden>${t('跳至最新消息','Jump to latest')}</button>
    ${uid?`<form class="room-compose" id="send-chat">
      <div class="row"><textarea required maxlength="2000" rows="2" id="chat-text" aria-label="${t('发送消息','Message')}" placeholder="${t('发送公开消息…','Post a public message…')}"></textarea>
      <button class="primary">${t('发送','Send')} ${icon('forward')}</button></div>
      <div class="between hint"><span>Ctrl / ⌘ + Enter</span><span id="chat-count">0 / 2000</span></div>
      <div class="error" role="alert"></div></form>`:
      `<div class="room-compose"><a class="button primary" href="${loginLink()}">${t('登录后参与聊天','Sign in to chat')}</a></div>`}
  </section>`;
  const list=$('room-list'),scroll=$('scroll-room'),older=$('older'),jump=$('jump');
  const current=()=>ticket===epoch&&roomView===view;
  const bottom=()=>scroll.scrollHeight-scroll.scrollTop-scroll.clientHeight<70;
  const latest=()=>{scroll.scrollTop=scroll.scrollHeight;jump.hidden=true};
  const seen=new Set(),removedIds=new Set();
  const prune=()=>{
    if(list.childElementCount<=300||!bottom())return;
    while(list.childElementCount>200){
      const oldest=list.firstElementChild;
      seen.delete(Number(oldest.id.slice(4)));
      oldest.remove();
    }
    older.hidden=false;
  };
  function add(messages,prepend=false){
    const nodes=document.createDocumentFragment();
    for(const msg of messages){
      if(seen.has(msg.id)||removedIds.has(msg.id))continue;
      seen.add(msg.id);
      const el=document.createElement('article');
      el.id='msg-'+msg.id;
      el.className='message'+(msg.mine?' mine':'');
      el.innerHTML=`<span class="avatar hue-${msg.author.charCodeAt(0)%6}" aria-hidden="true">${esc(msg.author[0].toUpperCase())}</span>
        <div><div class="byline"><a href="${page('latest',{author:msg.author})}">${esc(msg.author)}</a>
        <time>${new Date(msg.created).toLocaleString(zh?'zh-CN':'en',{month:'short',day:'numeric',hour:'2-digit',minute:'2-digit'})}</time>
        ${msg.mine?`<span class="pill">${t('我','You')}</span>`:''}
        ${uid?`<button class="quiet" type="button">${msg.mine?t('撤回','Remove'):labels.report}</button>`:''}</div>
        <p class="prose" dir="auto">${esc(msg.body)}</p></div>`;
      const action=el.querySelector('button');
      if(action)action.onclick=async()=>{
        if(!current())return;
        action.disabled=true;
        try{
          if(msg.mine){
            if(!confirm(t('撤回这条消息？','Remove your message?')))return;
            await api('./api/chat/remove',{id:msg.id});
            if(current())view.update([],new Set([msg.id]));
          }else{
            const reason=prompt(t('请说明举报原因','Why are you reporting this message?'));
            if(!reason?.trim())return;
            await api('./api/chat/report',{id:msg.id,reason});
            toast(t('举报已提交','Report submitted'));
          }
        }catch(e){toast(message(e))}
        finally{action.disabled=false}
      };
      nodes.append(el);
    }
    if(prepend)list.prepend(nodes);
    else if(list.lastElementChild&&nodes.firstElementChild&&Number(nodes.firstElementChild.id.slice(4))<Number(list.lastElementChild.id.slice(4))){
      // The POST acknowledgement can arrive before a pending long poll with an earlier message.
      for(const node of [...nodes.children]){
        let after=list.lastElementChild;
        while(after&&Number(after.id.slice(4))>Number(node.id.slice(4)))after=after.previousElementSibling;
        if(after)after.after(node);else list.prepend(node);
      }
    }else list.append(nodes);
    $('room-empty').hidden=!!list.childElementCount;
  }
  const view={
    status(connected){
      $('chat-status').textContent=connected?t('已连接','Connected'):t('连接中断，正在恢复…','Reconnecting…');
      $('chat-status').classList.toggle('connected',connected);
    },
    preference(){
      if(!uid)return;
      $('notify').setAttribute('aria-checked',String(alertsOn(uid)));
    },
    notifyError(){toast(t('通知不可用，请检查浏览器和系统权限。','Check your browser and system notification permissions.'))},
    initial(watch){
      if(list.childElementCount)list.replaceChildren();
      seen.clear();
      add(watch.messages);
      older.hidden=!watch.more;
      view.status(true);
      latest();
    },
    update(messages,removed){
      const follow=bottom();
      for(const id of removed){
        removedIds.add(id);
        if(removedIds.size>500)removedIds.delete(removedIds.values().next().value);
        seen.delete(id);
        $('msg-'+id)?.remove();
      }
      add(messages);
      if(messages.length){
        if(follow)latest();
        else jump.hidden=false;
      }
      if(follow)prune();
    }
  };
  roomView=view;
  view.preference();
  bind('jump',()=>{latest();prune()});
  scroll.addEventListener('scroll',()=>{if(bottom()){jump.hidden=true;prune()}},{passive:true});
  bind('older',async()=>{
    const first=list.firstElementChild;
    if(!first){older.hidden=true;return}
    const data=await requestRoom('?before='+first.id.slice(4));
    if(!current())return;
    const start=first.offsetTop;
    add(data.items,true);
    older.hidden=!data.more;
    scroll.scrollTop+=first.offsetTop-start;
  });
  bind('notify',async()=>{
    if(alertsOn(uid)){
      localStorage.removeItem(chatPreference(uid));
      view.preference();
      await closeAlerts();
      return;
    }
    if(!chatAvailable())return view.notifyError();
    try{
      const permission=Notification.permission==='default'?await Notification.requestPermission():Notification.permission;
      if(!current())return;
      if(permission!=='granted')return view.notifyError();
      await chatWorker();
      const baseline=await requestRoom();
      if(!current())return;
      localStorage.setItem(chatMarker(uid),String(baseline.cursor));
      localStorage.setItem(chatPreference(uid),'on');
      view.preference();
    }catch{view.notifyError()}
  });
  let pending;
  const input=$('chat-text');
  if(input){
    input.oninput=()=>{$('chat-count').textContent=input.value.length+' / 2000'};
    input.onkeydown=event=>{
      if(event.key==='Enter'&&!event.isComposing&&(event.ctrlKey||event.metaKey)){
        event.preventDefault();$('send-chat').requestSubmit();
      }
    };
  }
  bind('send-chat',async()=>{
    const body=input.value.trim();
    if(!body)return;
    if(pending?.body!==body)pending={body,nonce:crypto.randomUUID()};
    const msg=await api('./api/chat',pending);
    if(!current())return;
    if(input.value.trim()===body){input.value='';input.oninput()}
    pending=null;
    view.update([msg],new Set());
    latest();
  },'submit');
  watchRoom();
}
