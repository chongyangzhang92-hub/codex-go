'use strict';
const $=id=>document.getElementById(id);
const lang=new URL(location.href).searchParams.get('lang') || navigator.language;
const zh=lang.toLowerCase().startsWith('zh');
document.documentElement.lang=zh?'zh-CN':'en';
const t=(cn,en)=>zh?cn:en;
const esc=v=>String(v??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const icons={
  plus:'M5 12h14M12 5v14',find:'M20 20l-5-5 M17 10a7 7 0 1 1-14 0 7 7 0 0 1 14 0',
  discover:'M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0 M16 8l-2.5 5.5L8 16l2.5-5.5Z',
  latest:'M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0 M12 6v6l4 2',
  saved:'M6 3h12v18l-6-4-6 4Z',mine:'M4 20V5Q4 3 6 3h13v18H6q-4-1 0-4h13M8 7h6',
  drafts:'M14 3H5a1 1 0 0 0-1 1v16a1 1 0 0 0 1 1h14a1 1 0 0 0 1-1V9ZM14 3v6h6M8 13h7m-7 4h5',
  like:'M12 2l3.05 6.3L22 9.28l-5 4.85 1.17 6.87L12 17.78 5.83 21 7 14.13 2 9.28l6.95-.98Z',
  code:'M8 6 2 12l6 6m8-12 6 6-6 6m-3-14-2 16',
  issue:'M22 12a10 10 0 1 1-20 0 10 10 0 1 1 20 0M14 12a2 2 0 1 1-4 0 2 2 0 1 1 4 0',
  pull:'M7 5a2 2 0 1 0-4 0 2 2 0 1 0 4 0M7 19a2 2 0 1 0-4 0 2 2 0 1 0 4 0M5 7v10m16 2a2 2 0 1 0-4 0 2 2 0 1 0 4 0M19 17V9q0-4-4-4h-3m3-3-3 3 3 3',
  fork:'M7 5a2 2 0 1 0-4 0 2 2 0 1 0 4 0M21 5a2 2 0 1 0-4 0 2 2 0 1 0 4 0M5 7v2q0 3 3 3h8q3 0 3-3V7m-7 5v5m2 2a2 2 0 1 0-4 0 2 2 0 1 0 4 0',
  branch:'M7 4v13m2 2a2 2 0 1 1-4 0 2 2 0 1 1 4 0m11-14a2 2 0 1 1-4 0 2 2 0 1 1 4 0M18 7c0 10-9 4-11 10',
  bell:'M4 17h16l-2-4V9a6 6 0 0 0-12 0v4Zm6 3q2 3 4 0',
  releases:'M2 4q0-2 2-2h8l10 10-10 10L2 12ZM9 7a2 2 0 1 1-4 0 2 2 0 1 1 4 0',
  file:'M5 2h9l5 5v15H5ZM14 2v6h5',
  folder:'M2 5h8l2 2h10v12H2Z',
  check:'m5 12 4 4L19 6',
  copy:'M7 7h14v14H7ZM3 16V3h13',
  globe:'M22 12a10 10 0 1 1-20 0 10 10 0 1 1 20 0M2 12h20M12 2c-6 5-6 15 0 20 6-5 6-15 0-20Z',
  diff:'M2 4h20v16H2ZM6 12h4m4 0h4m-2-2v4',
  chat:'M4 4h16q1 0 1 1v11q0 1-1 1h-9l-6 4v-4H4q-1 0-1-1V5q0-1 1-1Z',
  download:'M12 2v13m-5-5 5 5 5-5M4 16v4h16v-4',
  upload:'M12 16V3M7 8l5-5 5 5M4 16v4h16v-4',back:'M20 12H4m7-7-7 7 7 7',
  forward:'M4 12h16m-7-7 7 7-7 7',close:'M6 6l12 12M6 18 18 6',
  lock:'M5 11h14v10H5ZM8 11V8a4 4 0 0 1 8 0v3M12 15v2',
  user:'M16 8a4 4 0 1 1-8 0 4 4 0 0 1 8 0M4 21a8 7 0 0 1 16 0',
  flag:'M5 22V4q3-3 7-1t7 0v11q-4 2-7 0t-7 1',
  share:'M10 14a5 5 0 0 0 7 0l3-3a5 5 0 0 0-7-7l-2 2M14 10a5 5 0 0 0-7 0l-3 3a5 5 0 0 0 7 7l2-2'
};
const icon=(name,fill=false)=>`<svg aria-hidden="true" viewBox="0 0 24 24" fill="${fill?'currentColor':'none'}" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="${icons[name]}"/></svg>`;
const logo=`<svg class="logo" aria-hidden="true" viewBox="0 0 32 32" fill="none" stroke="currentColor" stroke-linecap="round" stroke-linejoin="round" stroke-width="2.5"><path d="M15 3 4 9.5v13L15 29l12-6.5v-13ZM4 10l11 6 12-6M15 16v13"/><path stroke="#85e4a6" d="M10 6l11.5 6.5v6"/></svg>`;
const art=`<svg class="art" viewBox="0 0 190 118" fill="none" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
<ellipse cx="94" cy="105" rx="73" ry="6" fill="var(--edge)" opacity=".48"/>
<path d="M9 62h12M16 55v14m146-42h9m-4-5v10" stroke="#edae3a" stroke-width="3"/>
<circle cx="34" cy="23" r="4" stroke="#7f9cc4" stroke-width="2"/><circle cx="173" cy="73" r="3.5" fill="#43b979"/>
<g stroke="#335476" stroke-width="2.2"><path d="M44 57 94 30l51 27-51 28Z" fill="#b9daf3"/>
<path d="M44 57 94 82v24L44 81Z" fill="#a9cef9"/><path d="M94 82l51-25v24l-51 25Z" fill="#7caaf1"/>
<g transform="rotate(9 95 54)"><rect x="62" y="12" width="72" height="60" rx="7" fill="#fff"/><path d="M63 26h70"/>
<path d="M71 19h1m6 0h1m6 0h1" stroke-width="3.5"/><path d="m86 38-9 8 9 8m22-16 9 8-9 8m-7-19L93 57" stroke="#2c9455" stroke-width="3"/></g>
<path d="m44 57 50 25-16 13-51-25Z" fill="#dcecff"/><path d="m94 82 51-25 17 13-51 25Z" fill="#eef6ff"/>
</g></svg>`;
const labels={
  chat:t('全球聊天室','Global chat'),issues:t('议题','Issues'),pulls:t('合并请求','Pull requests'),
  releases:t('发行版','Releases'),code:t('代码','Code'),star:t('星标','Star'),fork:t('派生','Fork'),
  open:t('开启','Open'),closed:t('已关闭','Closed'),merged:t('已合并','Merged'),
  discover:t('发现','Explore'),latest:t('最新','Latest'),mine:t('我的仓库','My repositories'),
  starred:t('我的星标','Starred'),saved:t('收藏','Saved'),drafts:t('草稿','Drafts'),app:t('应用','App'),skill:t('技能','Skill'),
  workflow:t('工作流','Workflow'),tool:t('工具','Tool'),design:t('设计','Design'),other:t('其他','Other'),
  reserved:t('保留所有权利','All rights reserved'),login:t('登录','Sign in'),register:t('注册','Sign up'),
  new:t('新建仓库','New repository'),edit:t('编辑草稿','Edit draft'),release:t('发布新版本','New release'),
  account:t('社区账号','Community account'),community:t('社区','Community'),
  title:t('仓库名称','Repository name'),summary:t('一句话介绍','Short description'),
  version:t('版本号','Version'),tags:t('标签','Tags'),license:t('许可协议','License'),
  body:'README',notes:t('版本说明','Release notes'),files:t('附件','Files'),
  discussion:t('讨论','Discussions'),remove:t('删除','Delete'),report:t('举报','Report'),
  signIn:t('请先登录社区。','Sign in to continue.'),incorrect:t('账号或密码有误。','Incorrect username or password.'),
  credentials:t('请检查用户名及密码长度。','Check your username and password length.'),
  conflict:t('作品已在其他页面更新，请保留本页内容后刷新。','This project changed. Copy your edits before reloading.'),
  accountChanged:t('账号已切换，请刷新后重试。','Account changed. Reload to continue.'),
  notFound:t('内容已移除或无权查看。','This content is unavailable.'),
  fileMissing:t('附件已失效，请重新上传。','File unavailable. Please upload again.'),
  hasDraft:t('请先删除关联的私密草稿。','Delete the private draft first.'),
  invalid:t('请检查必填字段和文件名。','Check required fields and filenames.'),
  nameTaken:t('用户名已被占用。','This username is taken.'),versionUsed:t('此版本号已发布，请更换。','This version already exists.'),
  content:t('请填写作品说明或添加附件。','Add a description or attach a file.'),
  tooLarge:t('文件为空或超出大小限制。','File is empty or too large.'),
  quota:t('已超出个人存储额度。','Personal storage quota reached.'),
  rate:t('操作过于频繁，请稍后重试。','Please wait before trying again.'),
  noChanges:t('没有可合并的变更。','No changes to merge.'),
  forbidden:t('你无权执行此操作。','You cannot perform this action.'),
  duplicatePath:t('文件路径重复，请先移除旧文件。','Duplicate file path. Remove the old file first.'),
  incompatibleLicense:t('两边仓库需要使用同一许可协议。','Both repositories must use the same license.'),
  openPull:t('这个派生仓库已有待处理的合并请求。','This fork already has an open pull request.'),
  storageFull:t('暂时没有足够的存储空间，请稍后再上传。','There is not enough storage. Try uploading later.'),
  offline:t('网络已断开。请在重新连接后重试。','You are offline. Reconnect and try again.'),
  timeout:t('等待超时，请检查网络。提交过的内容请先确认是否已保存。','Timed out. Check your connection and any pending changes.'),
  server:t('连接异常，请稍后重试。','Could not complete the request. Please try again.')
};
const size=v=>v<1024?v+' B':v<1048576?(v/1024).toFixed(1)+' KB':(v/1048576).toFixed(1)+' MB';
const date=v=>new Date(v).toLocaleDateString(zh?'zh-CN':'en',{year:'numeric',month:'short',day:'numeric'});
const project=id=>'./api/projects/'+encodeURIComponent(id);
const page=(name,params={})=>'#'+name+(Object.keys(params).length?'?'+new URLSearchParams(params):'');
const options=(values,selected)=>values.map(v=>`<option value="${esc(v)}" ${selected===v?'selected':''}>${esc(labels[v]||v)}</option>`).join('');
let state={},epoch=0,dirty=false,activeHash='',toastTimer;
const message=e=>Object.hasOwn(labels,e.message)?labels[e.message]:labels.server;
async function api(path,data,raw=false){
  const opt={cache:'no-store'};
  if(data!==undefined){
    opt.method='POST';
    opt.headers={'Content-Type':raw?'application/octet-stream':'application/json','X-Community-User':state.user?.id||''};
    opt.body=raw?data:JSON.stringify(data);
  }
  const controller=new AbortController();
  const timer=setTimeout(()=>controller.abort(),raw?600000:25000);
  try{
    const res=await fetch(path,{...opt,signal:controller.signal});
    const obj=await res.json().catch(()=>null);
    if(!res.ok||!obj)throw new Error(obj?.error||({429:'rate',413:'tooLarge',507:'storageFull'})[res.status]||'server');
    return obj;
  }catch(e){
    if(controller.signal.aborted)throw Error('timeout');
    if(!navigator.onLine)throw Error('offline');
    throw e;
  }finally{clearTimeout(timer)}
}
function toast(msg){
  clearTimeout(toastTimer);
  $('toast').textContent=msg;$('toast').hidden=false;
  toastTimer=setTimeout(()=>$('toast').hidden=true,2200);
}
function bind(id,fn,event='click'){
  const el=$(id);
  if(!el)return;
  el.addEventListener(event,async ev=>{
    ev.preventDefault();
    if(el.dataset.busy)return;
    // Disabled controls are omitted from FormData, including a select on change.
    const btn=ev.submitter||(el.matches('button')?el:null);
    el.dataset.busy='1';
    if(btn)btn.disabled=true;
    const error=el.querySelector('.error');
    if(error)error.textContent='';
    try{await fn(ev)}
    catch(e){
      if(!el.isConnected)return;
      if(error){error.textContent=message(e);error.scrollIntoView({block:'nearest'})}else toast(message(e));
    }finally{delete el.dataset.busy;if(btn)btn.disabled=false}
  });
}
const leave=t('离开将丢失未保存的更改，继续吗？','Discard your unsaved changes?');
const draftFields=['title','summary','kind','license','body','tags','version','notes'];
const draftPrefix=uid=>'cg-editor-v1:'+uid+':';
const draftKey=(uid,id)=>draftPrefix(uid)+(id||'new');
function readDraft(key){
  try{
    const snapshot=JSON.parse(sessionStorage.getItem(key));
    if(snapshot&&draftFields.every(name=>typeof snapshot.values?.[name]==='string')&&
      Array.isArray(snapshot.files)&&snapshot.files.length<=100&&snapshot.files.every(f=>
        typeof f.name==='string'&&typeof f.id==='string'&&Number.isSafeInteger(f.size)))return snapshot;
  }catch{}
  return null;
}
function forgetDraft(key){
  try{sessionStorage.removeItem(key)}catch{}
}
function clearAccountDrafts(uid){
  if(!uid)return;
  try{
    const prefix=draftPrefix(uid);
    for(const key of Object.keys(sessionStorage))if(key.startsWith(prefix))forgetDraft(key);
  }catch{}
}
function draftPrompt(){
  if(!state.user)return '';
  const snapshot=readDraft(draftKey(state.user.id));
  if(!snapshot)return '';
  return `<aside class="notice resume-draft">${icon('drafts')}<span>${t('此标签页有未提交的仓库','Unsubmitted repository in this tab')}${snapshot.values.title?' · '+esc(snapshot.values.title):''}</span>
    <a href="#new">${t('继续编辑','Resume')}</a></aside>`;
}
const go=hash=>{if(location.hash===hash)route();else location.hash=hash};
const loginLink=(view='login')=>page(view,{next:/^#(?:login|register)/.test(location.hash)?
  new URLSearchParams(location.hash.split('?')[1]).get('next')||'#discover':location.hash||'#discover'});
const back=()=>`<div class="crumb"><a href="#discover">${icon('back')} ${t('返回社区','Back to community')}</a></div>`;
function mast(){
  $('mast').innerHTML=`<a class="brand" href="#discover">${logo}codex go <i>/</i><span>${labels.community}</span></a>
    <a class="global-chat" href="#chat" ${activeHash==='#chat'?'aria-current="page"':''}>${icon('chat')} ${t('聊天室','Chat')}</a>
    <button id="lang" type="button">${t('EN','中文')}</button>
    ${state.user?`<a class="button account" href="#account" aria-label="${labels.account}">${icon('user')} ${esc(state.user.name)}</a>`:(/^#(?:register|login)/.test(activeHash)?
      `<a class="button" href="${loginLink(activeHash.startsWith('#register')?'login':'register')}">${activeHash.startsWith('#register')?labels.login:labels.register}</a>`:
      `<a class="button" href="${loginLink()}">${labels.login}</a>`)}`;
  bind('lang',()=>{
    const url=new URL(location.href);
    url.searchParams.set('lang',zh?'en':'zh');
    location.href=url.href;
  });
}
function auth(view,q){
  const register=view==='register';
  const next=q.get('next')||'#discover';
  const redirect=/^#(?:discover|latest|mine|saved|starred|drafts|account|new|edit|project|chat)(?:\?|$)/.test(next)?next:'#discover';
  const alt=register?'login':'register';
  const intent=redirect.split('?')[0];
  const hint=intent==='#new'?t('登录后继续新建仓库','Continue to your new repository'):
    intent==='#chat'?t('登录后返回全球聊天室','Continue to global chat'):intent==='#project'?t('登录后返回仓库','Continue to the repository'):'';
  $('main').innerHTML=back()+`<section class="narrow box pad stack auth-card">
    ${hint?`<p class="intent">${icon('forward')} ${hint}</p>`:''}<h1>${register?t('创建社区账号','Create community account'):t('登录社区','Sign in to the community')}</h1>
    <p class="hint">${t('社区账号与手机应用账号分开使用。首次访问请注册社区账号。','Community accounts are separate from app accounts. Sign up on your first visit.')}</p>
    <form class="stack" id="auth" novalidate>
      <label>${t('社区用户名','Community username')}<input name="name" placeholder="${t('例如 maple_26','e.g. maple_26')}" required minlength="3" maxlength="32" autocomplete="username" autocapitalize="none" spellcheck="false"><small class="hint">${t('3–32 位英文字母、数字、下划线或连字符，首位为字母或数字。','3–32 letters, digits, _ or -, starting with a letter or digit.')}</small></label>
      <label for="community-password">${t('密码','Password')}</label>
      <div class="secret-field"><input id="community-password" type="password" name="password" required minlength="10" maxlength="160" autocomplete="${register?'new':'current'}-password"><button type="button" class="quiet" id="reveal" aria-controls="community-password" aria-pressed="false">${t('显示','Show')}</button></div>
      <small class="hint">${register?t('10–160 个字符，请使用独立密码。','Use a unique password of 10–160 characters.'):t('请输入社区密码。','Enter your community password.')}</small>
      <span role="alert" class="error"></span><button class="primary">${labels[view]}</button>
    </form>
    <p class="center">${register?t('已有账号？','Already registered? '):t('还没有账号？','New here? ')}<a href="${page(alt,{next:redirect})}">${labels[alt]}</a></p>
  </section>`;
  bind('reveal',()=>{
    const input=$('community-password'),show=input.type==='password';
    input.type=show?'text':'password';
    $('reveal').textContent=show?t('隐藏','Hide'):t('显示','Show');
    $('reveal').setAttribute('aria-pressed',String(show));
  });
  const authForm=$('auth');
  bind('auth',async ev=>{
    const data=Object.fromEntries(new FormData(authForm));
    data.name=data.name.trim();
    function flag(name,hint){
      authForm.querySelector('.error').textContent=hint;
      authForm.elements.namedItem(name).focus();
    }
    if(!/^[a-zA-Z0-9][a-zA-Z0-9_-]{2,31}$/.test(data.name))
      return flag('name',t('请填写 3–32 位社区用户名，以英文字母或数字开头，只能包含英文字母、数字、下划线和连字符。','Use 3–32 letters, digits, _ or -, starting with a letter or digit.'));
    if(data.password.length<10)return flag('password',t('社区密码至少需要 10 个字符。','Enter at least 10 characters.'));
    const submit=ev.submitter||authForm.querySelector('.primary');
    submit.textContent=register?t('正在注册…','Creating…'):t('正在登录…','Signing in…');
    try{await api('./api/'+view,data)}
    finally{submit.textContent=labels[view]}
    accountSignal();
    if(authForm.isConnected)location.replace(redirect);
    else route();
  },'submit');
}
function account(){
  $('main').innerHTML=back()+`<section class="narrow box pad stack">
   <h2>${icon('user')} ${esc(state.user.name)}</h2>
   <p class="hint">${t('这是社区独立账号。草稿和收藏仅自己可见。','Separate community account. Your drafts and saved list are private.')}</p>
   ${['mine','drafts','starred','saved'].map(k=>`<a class="button" href="#${k}">${icon(k==='starred'?'like':k)}${labels[k]}</a>`).join('')}
   <button id="out" class="danger">${t('退出登录','Sign out')}</button></section>`;
  bind('out',async()=>{
    const uid=state.user.id;
    await api('./api/logout',{});
    clearAccountDrafts(uid);
    accountSignal();
    location.replace('#discover');
  });
}
function tags(r){
  return `<div class="tags"><span class="pill">${labels[r.kind]}</span>${r.tags.split(/[,\s，]+/).filter(Boolean).map(tag=>`<a class="pill tag" href="${page('discover',{q:tag})}">${esc(tag)}</a>`).join('')}</div>`;
}
function card(r){
  const draft=!r.published;
  const target=page(draft?'edit':'project',{id:r.id});
  return `<article class="card">
    <h2>${icon('mine')} <a href="${page('latest',{author:r.author})}"><span>${esc(r.author)}</span></a><span> / </span><a href="${target}">${esc(r.title)}</a></h2>
    ${r.summary?`<p>${esc(r.summary)}</p>`:''}${tags(r)}
    <div class="meta">${draft?`<span>${icon('lock')} ${t('仅自己可见','Private')}</span>`:
      `<button class="quiet quick-star" id="star-${r.id}" aria-pressed="${!!r.liked}" aria-label="${labels.star} ${esc(r.title)}">${icon('like',r.liked)} ${r.likes}</button><a href="${target}">${icon('fork')} ${r.forks??0}</a>
      <a href="${repoURL(r.id,'issues')}">${icon('issue')} ${r.issues??0}</a>
      <a href="${repoURL(r.id,'pulls')}">${icon('pull')} ${r.pulls??0}</a>
      <a href="${repoURL(r.id,'discussion')}">${icon('chat')} ${r.discussion}</a>`}
    ${r.fileCount?`<span>${icon('drafts')} ${r.fileCount}</span>`:''}<span>${esc(r.version)}</span><time>${date(r.updated)}</time></div>
    </article>`;
}
async function list(view,q,ticket){
  const tabs=['discover','latest','mine',...(state.user?['starred']:[]),'saved','drafts'];
  if(!tabs.includes(view))view='discover';
  q.set('tab',view);
  const {items,more}=await api('./api/projects?'+q);
  if(ticket!==epoch)return;
  const filtered=q.get('q')||q.get('kind')||q.get('author');
  const offset=Math.max(0,parseInt(q.get('offset'))||0);
  const empty={
    drafts:[t('没有私密草稿','No private drafts'),t('随时开始创作，保存后可在这里继续编辑。','Save a draft to pick up where you left off.')],
    starred:[t('还没有星标仓库','No starred repositories'),t('点仓库旁边的星星，方便在这里找回它。','Star a repository to find it here later.')],
    saved:[t('还没有收藏','No saved projects'),t('在作品页点收藏，就能在这里找到它。','Bookmark a project to find it here later.')],
    mine:[t('你的作品将在这里展示','Your projects will appear here'),t('发布第一个作品，分享你的创造和经验。','Publish a project to share what you have learned.')]
  };
  const info=filtered||offset?[t('未找到作品','No results'),t('换个关键词或清除筛选后重试。','Try other keywords or remove your filters.')]:
    empty[view]||[t('分享第一个作品','Share the first project'),t('从一个实用的小工具开始，写下使用说明，让更多人用上你的创意。','Share a useful tool, add instructions and help someone build on your ideas.')];
  const nav=n=>page(view,{...Object.fromEntries(q),offset:n});
  const start=!items.length&&!filtered&&!offset&&['discover','latest'].includes(view);
  const filterLinks=Object.fromEntries(['q','kind','author'].filter(k=>q.get(k)).map(k=>[k,q.get(k)]));
  const withFilters=k=>page(k,filterLinks);
  $('main').innerHTML=`<div class="between title"><div><h1>${t('全球社区','Global community')}</h1>
   <p>${t('分享项目、查找工具，和其他创作者协作。','Share projects, find tools and build together.')}</p></div>
   <a class="button primary" href="#new">${icon('plus')} ${labels.new}</a></div>
   <nav class="tabs browse" aria-label="${t('浏览仓库','Browse repositories')}">${tabs.map(k=>`<a href="${withFilters(k)}" ${view===k?'aria-current="page"':''}>${icon(k==='starred'?'like':k)}${k==='mine'?t('我的仓库','My repos'):labels[k]}</a>`).join('')}</nav>
   <div class="repo-grid browse-layout"><div><form id="search" class="bar"><div class="search">${icon('find')}<input name="q" type="search" aria-label="${t('搜索','Search')}" placeholder="${t('搜索作品、作者或标签','Search projects, people, tags')}" maxlength="120" value="${esc(q.get('q'))}"></div>
   <select id="filter" name="kind" aria-label="${t('类别','Category')}"><option value="">${t('所有类别','All types')}</option>${options(state.kinds,q.get('kind'))}</select>
   <button>${t('搜索','Search')}</button></form>
   ${filtered?`<div class="bar between"><span>${q.get('author')?'@'+esc(q.get('author')):''}</span><a href="#${view}">${icon('close')} ${t('清除筛选','Clear filters')}</a></div>`:''}
   ${!filtered&&!offset&&['drafts','mine','discover'].includes(view)?draftPrompt():''}
   ${start?`<section class="welcome box">
      <div class="welcome-intro"><span class="hero-icon">${icon('mine')}</span>
      <h2>${t('这里还没有公开仓库','No public repositories yet')}</h2>
      <p>${t('先保存一份私密草稿，准备好后再公开代码、工具或使用指南。','Start with a private draft. Publish code, tools or a guide when you are ready.')}</p>
      <a href="#new" class="button">${icon('drafts')} ${t('写第一份草稿','Start a draft')}</a></div>
      <div class="welcome-chat"><span class="hero-icon">${icon('chat')}</span>
      <h2>${labels.chat}</h2><p>${t('公开消息可以直接阅读，登录社区账号后就能参与讨论。','Read public messages or sign in to join the conversation.')}</p>
      <a href="#chat" class="button">${t('进入聊天室','Open chat')} ${icon('forward')}</a></div>
    </section>`:`<section class="box">${items.length?items.map(card).join(''):`<div class="empty">${art}<h2>${info[0]}</h2><p>${info[1]}</p>
     ${filtered||offset?`<a class="button" href="#${view}">${t('查看全部','Show all')}</a>`:
      ['saved','starred'].includes(view)?`<a href="#discover" class="button">${labels.discover} ${icon('forward')}</a>`:
      `<a class="button" href="#new">${icon('plus')} ${t('开始创作','Start creating')}</a>`}</div>`}</section>`}
   ${offset||more?`<div class="actions center space">${offset?`<a class="button" href="${nav(Math.max(0,offset-20))}">${t('上一页','Previous')}</a>`:''}${more?`<a class="button" href="${nav(offset+20)}">${t('下一页','Next')}</a>`:''}</div>`:''}</div>${exploreAside(items)}</div>`;
  if(start)document.querySelector('.browse-layout .chat-card')?.remove();
  for(const r of items)bind('star-'+r.id,async()=>{
    if(!state.user)return go(loginLink());
    const result=await api(project(r.id)+'/like',{active:!r.liked});
    if(ticket!==epoch)return;
    r.liked=result.active;
    if(view==='starred'&&!r.liked){
      if(items.length===1&&offset&&!more)go(nav(Math.max(0,offset-20)));
      else await route(false);
      return;
    }
    const button=$('star-'+r.id);
    button.setAttribute('aria-pressed',String(r.liked));
    button.innerHTML=icon('like',r.liked)+' '+result.count;
  });
  const active=document.querySelector('.tabs [aria-current]');
  active.parentElement.scrollLeft=active.offsetLeft-active.parentElement.offsetLeft-25;
  const search=()=>{
    const data=Object.fromEntries([...new FormData($('search'))].map(([k,v])=>[k,v.trim()]).filter(([,v])=>v));
    if(q.get('author'))data.author=q.get('author');
    go(page(view,data));
  };
  bind('search',search,'submit');
  bind('filter',search,'change');
}
function fileRow(f,index){
  const download=index===undefined;
  return `<div class="file">${icon('drafts')}<div><b>${esc(f.name)}</b>
    <div class="hint">${size(f.size)}${download?' · '+f.downloads+' '+t('次下载','downloads'):''}</div>
    ${download?`<details><summary>SHA-256</summary><span class="mono">${esc(f.digest)}</span></details>`:''}</div>
    ${download?`<a class="button" href="./api/files/${f.id}" download="${esc(f.name.split('/').at(-1))}">${icon('download')} ${t('下载','Download')}</a>`:
      `<button type="button" class="quiet" id="detach${index}" aria-label="${labels.remove}">${icon('close')}</button>`}
    </div>`;
}
async function removeProject(r,draft){
  const msg=draft?t('永久删除此草稿？','Permanently delete this draft?'):t('永久删除作品、全部版本和评论？','Permanently delete this project, all releases and comments?');
  if(!confirm(msg))return;
  const uid=state.user.id,ticket=epoch;
  await api(project(r.id)+'/delete',{draft,expected:draft?r.draft:r.current});
  forgetDraft(draftKey(uid,r.id));
  if(ticket!==epoch)return;
  dirty=false;
  go(draft?'#drafts':'#mine');
}
async function edit(view,q,ticket){
  let r={kind:'app',license:'reserved',files:[]};
  if(view==='edit'){
    const id=q.get('id');
    r=await api(project(id)+(q.get('new')?'':'?draft=1'));
    if(ticket!==epoch)return;
    if(!r.mine)throw new Error('notFound');
    if(r.published&&r.draft)return go(page('edit',{id}));
    if(r.published){r.version='';r.notes=''}
  }
  const key=draftKey(state.user.id,r.id);
  const base=r.draft||r.current||null;
  const snapshot=readDraft(key);
  const recover=snapshot?.base===base;
  const files=recover?snapshot.files:[...r.files];
  const field=(name,max,rows,required=false)=>{
    const attrs=`name="${name}" maxlength="${max}" ${required?'required':''}`;
    const prompt=['summary','version'].includes(name)?t('（发布必填）',' (required to publish)'):'';
    return `<label>${labels[name]}${required?' *':prompt}${rows?`<textarea ${attrs} rows="${rows}">${esc(r[name])}</textarea>`:`<input ${attrs} value="${esc(r[name])}">`}
      <small id="err-${name}" class="field-error" hidden></small></label>`;
  };
  $('main').innerHTML=back()+`<div class="title"><h1>${r.published?labels.release:labels[view]}</h1>
    <p>${t('草稿仅自己可见。发布后，任何人都可以查看和下载这个版本。','Drafts are private. Anyone can view and download a published release.')}</p></div>
    <form id="editor" class="box pad stack" novalidate>
      <div class="draft-status">${icon('drafts')} <span id="draft-state" role="status"></span>
        <button type="button" class="quiet" id="clear-local" disabled>${t('放弃更改','Discard edits')}</button></div>
      ${field('title',90,0,true)}
      ${field('summary',240,2)}
      <div class="cols">
        <label>${t('类别','Category')}<select name="kind">${options(state.kinds,r.kind)}</select></label>
        <label>${labels.license}<select name="license">${options(state.licenses,r.license)}</select></label>
      </div>
      <div class="box">
        <div class="section actions"><button type="button" id="write" aria-pressed="true">${t('编写','Write')}</button>
        <button type="button" id="preview" aria-pressed="false">${t('预览','Preview')}</button>
        <span class="hint">Markdown</span></div>
        <div class="pad" id="compose">${field('body',40000,8)}</div>
        <article class="pad markdown" id="render" hidden></article>
      </div>
      <div class="cols">${field('tags',120,0)}${field('version',40,0)}</div>
      <div class="hint">${t('标签用空格或逗号分隔。版本号不可重复，例如 1.0.0。','Separate tags with commas or spaces. Use a unique version number such as 1.0.0.')}</div>
      ${field('notes',5000,3)}
      <div class="stack">
        <h3>${labels.files}</h3>
        <div id="attached"></div>
        <label class="drop">${icon('upload')}${t('选择要上传的文件','Select files to upload')}
          <small class="hint">${t('最多 100 个附件，每个不超过 ','Up to 100 files, each up to ')}${size(state.maxBytes)}</small>
          <input id="picker" type="file" multiple>
        </label>
        <label class="drop folder-input" hidden>${icon('folder')}${t('上传目录','Upload folder')}
          <small class="hint">${t('保留目录结构。请检查隐藏文件，避免上传凭据。','Folder structure is preserved. Check hidden files for credentials.')}</small>
          <input id="directory" type="file" webkitdirectory multiple>
        </label>
        <div id="progress" class="hint" role="status"></div>
      </div>
      <div class="notice hint">${icon('lock')} ${t('发布需填写简介、版本号，并提供作品说明或附件。请确认拥有分享权限，移除密钥和个人信息。','Publishing requires a summary, version and either a README or an attachment. Share only what you have rights to publish. Remove secrets and personal data.')}</div>
      <p class="error" role="alert"></p>
      <div class="actions">
        <button id="publish" class="primary" type="submit">${icon('upload')} ${t('公开发布','Publish')}</button>
        <button id="save" type="submit">${icon('lock')} ${t('保存草稿','Save draft')}</button>
        ${r.draft?`<button type="button" id="discard" class="danger">${t('删除草稿','Delete draft')}</button>`:''}
      </div>
    </form>`;
  const editor=$('editor');
  const status=$('draft-state');
  const clear=$('clear-local');
  const localNote=t('仅在此标签页暂存。关闭或退出前请保存草稿。','Edits stay in this tab. Save a draft before closing or signing out.');
  const savedNote=t('已在此标签页暂存。关闭或退出前请保存草稿。','Saved in this tab. Save a draft before closing or signing out.');
  let hasEdits=recover;
  status.textContent=localNote;
  if(recover){
    for(const name of draftFields)editor.elements.namedItem(name).value=snapshot.values[name];
    clear.disabled=false;
    status.textContent=t('已恢复本页的更改。关闭或退出前请保存草稿。','Restored edits from this tab. Save a draft to keep them.');
  }
  function clearError(name){
    const note=$('err-'+name);
    if(!note)return;
    note.hidden=true;
    const control=editor.elements.namedItem(name);
    control.removeAttribute('aria-invalid');
    control.removeAttribute('aria-describedby');
  }
  function flag(name,hint){
    if(name==='body'&&$('compose').hidden)$('write').click();
    const control=editor.elements.namedItem(name),note=$('err-'+name);
    note.textContent=hint;
    note.hidden=false;
    control.setAttribute('aria-invalid','true');
    control.setAttribute('aria-describedby',note.id);
    control.focus({preventScroll:true});
    control.scrollIntoView({block:'center'});
  }
  function remember(){
    if(ticket!==epoch||!editor.isConnected)return;
    const values=Object.fromEntries(draftFields.map(name=>[name,editor.elements.namedItem(name).value]));
    const changed=draftFields.some(name=>values[name]!==String(r[name]??''))||
      files.length!==r.files.length||files.some((f,i)=>f.id!==r.files[i]?.id);
    hasEdits=changed;
    clear.disabled=!changed||uploading;
    if(!changed){
      forgetDraft(key);
      dirty=false;
      status.textContent=localNote;
      return;
    }
    try{
      // Keep only project fields and completed upload references, never raw
      // files or credentials. Separate accounts and repositories use independent keys.
      const refs=files.map(({id,name,size})=>({id,name,size}));
      sessionStorage.setItem(key,JSON.stringify({base,values,files:refs}));
      dirty=false;
      if(status.textContent!==savedNote)status.textContent=savedNote;
    }catch{
      forgetDraft(key);
      dirty=true;
      status.textContent=t('浏览器无法暂存，请先保存草稿。','Browser storage unavailable. Save a draft before leaving.');
    }
  }
  editor.oninput=event=>{
    if(!draftFields.includes(event.target.name))return;
    clearError(event.target.name);
    remember();
  };
  bind('clear-local',()=>{
    if(!confirm(t('放弃此标签页中未提交的编辑？','Discard edits from this tab?')))return;
    forgetDraft(key);
    dirty=false;
    route();
  });
  for(const mode of ['write','preview'])bind(mode,()=>{
    const preview=mode==='preview';
    $('compose').hidden=preview;
    $('render').hidden=!preview;
    $('preview').setAttribute('aria-pressed',String(preview));
    $('write').setAttribute('aria-pressed',String(!preview));
    if(preview)$('render').innerHTML=markdown(editor.elements.body.value)||t('暂无内容','Nothing to preview');
  });
  function attached(){
    $('attached').className=files.length?'box':'';
    $('attached').hidden=!files.length;
    $('attached').innerHTML=files.map((f,i)=>fileRow(f,i)).join('');
    files.forEach((f,i)=>bind('detach'+i,()=>{files.splice(i,1);remember();attached()}));
  }
  attached();
  let uploading=false;
  const buttons=Array.from(editor.querySelectorAll('button[type=submit],#discard,#clear-local'));
  const pickers=[$('picker'),$('directory')];
  $('directory').parentElement.hidden=!('webkitdirectory' in $('directory'));
  for(const picker of pickers)bind(picker.id,async()=>{
    const chosen=Array.from(picker.files);
    if(uploading||!chosen.length)return;
    picker.value='';
    const progress=$('progress');
    if(chosen.length+files.length>100)return toast(t('附件上限为 100 个','Up to 100 attachments'));
    if(chosen.some(f=>!f.size||f.size>state.maxBytes))throw Error('tooLarge');
    const paths=chosen.map(f=>f.webkitRelativePath||f.name);
    const combined=[...paths,...files.map(f=>f.name)].map(name=>name.normalize('NFC'));
    if(new Set(combined).size!==combined.length)throw Error('duplicatePath');
    if(picker.id==='directory'&&!confirm(t('确认上传以下文件？','Upload these files?')+'\n\n'+paths.join('\n')))return;
    uploading=true;
    pickers.forEach(p=>p.disabled=true);
    buttons.forEach(b=>b.disabled=true);
    try{
      for(const [index,file] of chosen.entries()){
        if(ticket!==epoch)return;
        progress.textContent=t('上传中 ','Uploading ')+(index+1)+' / '+chosen.length+' · '+file.name;
        const f=await api('./api/files?name='+encodeURIComponent(paths[index]),file,true);
        if(ticket!==epoch)return;
        files.push(f);
        clearError('body');
        remember();
        attached();
      }
    }finally{
      progress.textContent='';
      uploading=false;
      pickers.forEach(p=>p.disabled=false);
      buttons.forEach(b=>b.disabled=false);
      clear.disabled=!hasEdits;
    }
  },'change');
  bind('discard',()=>removeProject(r,true));
  bind('editor',async ev=>{
    if(uploading)return;
    const publish=ev.submitter?.id==='publish';
    const data=Object.fromEntries(new FormData(editor));
    for(const name of draftFields)clearError(name);
    if(!data.title.trim())return flag('title',t('请先填写仓库名称。','Enter a repository name.'));
    if(publish){
      if(!data.summary.trim())return flag('summary',t('请用一句话介绍这个仓库。','Add a short description of this repository.'));
      if(!data.version.trim())return flag('version',t('请填写发布版本号，例如 1.0.0。','Enter a release version, such as 1.0.0.'));
      if(!data.body.trim()&&!files.length)return flag('body',t('请填写 README 或在下方上传附件。','Write a README or upload a file below.'));
      if(!confirm(t('确认将此版本及其全部附件公开？','Publish this release and all attached files publicly?')))return;
    }
    const locked=editor.querySelectorAll('input,select,textarea,button');
    locked.forEach(el=>el.disabled=true);
    const saved=readDraft(key);
    try{
      const result=await api('./api/projects',{...data,id:r.id,current:r.current,draft:r.draft,files:files.map(f=>f.id),publish});
      if(JSON.stringify(saved)===JSON.stringify(readDraft(key)))forgetDraft(key);
      if(ticket!==epoch)return;
      dirty=false;
      toast(publish?t('已发布','Published'):t('草稿已保存','Draft saved'));
      location.replace(publish?page('project',{id:result.id}):'#drafts');
    }catch(e){
      if(ticket!==epoch)return;
      if(e.message!=='versionUsed')throw e;
      editor.elements.version.disabled=false;
      flag('version',labels.versionUsed);
    }finally{
      locked.forEach(el=>el.disabled=false);
      clear.disabled=!hasEdits;
    }
  },'submit');
}
async function detail(q,ticket){
  const id=q.get('id'),base=project(id);
  const r=await api(base+(q.get('release')?'?release='+encodeURIComponent(q.get('release')):''));
  if(ticket!==epoch)return;
  let comments=r.comments;
  const post=(action,data)=>api(base+'/'+action,data);
  function signed(){if(state.user)return true;go(loginLink());return false}
  const section=['issues','pulls','discussion','releases'].includes(q.get('tab'))?q.get('tab'):'code';
  const action=(name,symbol,label,active)=>`<button id="${name}" class="${active?'active':''}" aria-pressed="${!!active}">${icon(symbol,active)} ${label} <span class="count">${r[name+'s']}</span></button>`;
  const actions=()=>`${action('like','like',r.liked?t('已星标','Starred'):labels.star,r.liked)}${action('save','saved',r.saved?t('已收藏','Saved'):t('收藏','Save'),r.saved)}
    ${r.myFork?`<a class="button" href="${repoURL(r.myFork)}">${icon('fork')} ${t('我的派生仓库','My fork')}</a>`:
      `<button id="fork" ${r.mine||r.license==='reserved'?'disabled':''} title="${r.mine?t('自己的仓库','Own repository'):r.license==='reserved'?t('作者保留所有权利','All rights reserved'):labels.fork}">${icon('fork')} Fork <span class="count">${r.forks??0}</span></button>`}
    <button id="share" aria-label="${t('复制链接','Copy link')}" title="${t('复制链接','Copy link')}">${icon('share')}</button>
    ${r.mine?`<a class="button primary" href="${page('edit',{id,new:r.draft?'':'1'})}">${icon('plus')} ${r.draft?labels.edit:labels.release}</a>`:
      `<button id="report" class="quiet">${icon('flag')} ${labels.report}</button>`}`;
  document.title=`${r.author}/${r.title} · ${labels[section]} · codex go`;
  $('main').innerHTML=back()+`<article>
    <div class="between repo-head">
    <div class="repository-title"><h1>${icon('mine')} <a href="${page('latest',{author:r.author})}">${esc(r.author)}</a> / <a href="${repoURL(id)}">${esc(r.title)}</a>
      <span class="pill">${t('公开','Public')}</span></h1>
    ${r.parent?`<p class="hint">${t('派生自','Forked from')} <a href="${repoURL(r.parent.id)}">${esc(r.parent.author)}/${esc(r.parent.title)}</a></p>`:''}</div>
    <div id="actions" class="actions">${actions()}</div></div>
    <nav class="tabs repo-tabs" aria-label="${t('仓库','Repository')}">${['code','issues','pulls','discussion','releases'].map(tab=>{
      const count={issues:r.issues,pulls:r.pulls,discussion:r.discussion,releases:r.versions.length}[tab];
      return `<a href="${repoURL(id,tab)}" ${tab===section?'aria-current="page"':''}>${icon(({pulls:'pull',issues:'issue',discussion:'chat'})[tab]||tab)} ${labels[tab]} ${count?`<span class="count">${count}</span>`:''}</a>`;
    }).join('')}</nav>
    <div id="repo-content" class="stack">${section==='discussion'?`
    <h2>${labels.discussion} · ${r.discussion}</h2>
    ${state.user?`<form class="stack" id="comment"><textarea class="wide" name="body" rows="3" maxlength="3000" required placeholder="${t('写下你的想法…','Leave a comment…')}" aria-label="${labels.discussion}"></textarea>
      <div class="error" role="alert"></div><div><button class="primary">${t('发表评论','Comment')}</button></div></form>`:
      `<a href="${loginLink()}" class="button">${t('登录后参与讨论','Sign in to join the discussion')}</a>`}
    <div id="comments"></div>
    <button id="loadMore" ${comments.length>=r.discussion?'hidden':''}>${t('更多评论','More comments')}</button>

    `:''}</div>
    </article>`;
  const active=document.querySelector('.repo-tabs [aria-current]');
  active.parentElement.scrollLeft=Math.max(0,active.offsetLeft-active.parentElement.offsetLeft-36);
  const report=async(comment='')=>{
    if(!signed())return;
    const reason=prompt(t('请说明举报原因','Describe the issue'));
    if(!reason?.trim())return;
    await post('report',{comment,reason});
    toast(t('举报已提交','Report submitted'));
  };
  function wireActions(){
    for(const name of ['like','save']){
      const key=name==='like'?'liked':'saved';
      bind(name,async()=>{
        if(!signed())return;
        const result=await post(name,{active:!r[key]});
        if(ticket!==epoch)return;
        r[key]=result.active;
        r[name+'s']=result.count;
        const total=$('likes-count');
        if(total)total.textContent=String(r.likes);
        $('actions').innerHTML=actions();
        wireActions();
      });
    }
    bind('fork',async()=>{
      if(!signed())return;
      if(!confirm(t('将当前最新版本派生到你的公开仓库？','Create a public fork of the latest release?')))return;
      const result=await post('fork',{});
      if(ticket===epoch)go(repoURL(result.id));
    });
    bind('report',()=>report());
    bind('share',async()=>{
      const link=new URL(section==='code'?repoURL(id,section,{...Object.fromEntries(new URLSearchParams(activeHash.split('?')[1])),release:r.release}):activeHash,location.href).href;
      try{await navigator.clipboard.writeText(link);toast(t('链接已复制','Link copied'))}
      catch{prompt(t('复制以下链接','Copy the link below'),link)}
    });
  }
  wireActions();
  if(section==='issues'||section==='pulls')return collaboration(r,section,q,ticket);
  if(section!=='discussion')return repository(r,section,q,ticket);
  function showComments(){
    $('comments').innerHTML=comments.map(c=>`<article class="comment"><div class="section between">
      <div><a href="${page('latest',{author:c.author})}">${esc(c.author)}</a> <time>${date(c.created)}</time></div>
      <button class="quiet" id="c${c.id}">${c.mine?labels.remove:labels.report}</button>
      </div><div class="prose">${esc(c.body)}</div></article>`).join('');
    comments.forEach(c=>bind('c'+c.id,async()=>{
      if(!c.mine)return report(c.id);
      if(!confirm(t('删除此评论？','Delete your comment?')))return;
      await post('remove-comment',{comment:c.id});
      if(ticket===epoch)await route(false);
    }));
    $('loadMore').hidden=comments.length>=r.discussion;
  }
  showComments();
  bind('loadMore',async()=>{
    const batch=await api(base+'/comments?offset='+comments.length);
    if(ticket!==epoch)return;
    comments.push(...batch);
    showComments();
    if(batch.length<50)$('loadMore').hidden=true;
  });
  bind('comment',async()=>{
    const body=new FormData($('comment')).get('body');
    await post('comments',{body});
    if(ticket===epoch)await route(false);
  },'submit');
}
const initialContent=$('main').innerHTML;
async function route(reset=true){
  if(dirty&&!confirm(leave)){history.replaceState(null,'',activeHash||'#discover');return}
  dirty=false;
  const ticket=++epoch;
  chatLeave();
  activeHash=location.hash;
  const [name,query]=activeHash.slice(1).split('?');
  const view=name||'discover';
  const q=new URLSearchParams(query);
  const main=$('main');
  const loader=$('loading');
  main.setAttribute('aria-busy','true');
  const pending=setTimeout(()=>{
    if(ticket===epoch&&loader)loader.innerHTML=`<span>${t('正在加载…','Loading…')}</span>`;
  },160);
  // Keep the old surface in place during I/O. Freeze it until its replacement
  // arrives, without blocking a newly rendered file or its retry controls.
  for(const node of main.children)node.inert=true;
  try{
    const info=await api('./api/me');
    if(ticket!==epoch)return;
    const previous=state.user?.id;
    if(previous&&previous!==info.user?.id){
      clearAccountDrafts(previous);
      main.innerHTML=initialContent;
    }
    main.dataset.view=view;
    state=info;
    chatSession(view,ticket);
    mast();
    document.title=(Object.hasOwn(labels,view)?labels[view]:labels.community)+' · codex go';
    const login=['register','login'].includes(view);
    if(login&&state.user)return location.replace('#account');
    if(login)return auth(view,q);
    if(!state.user&&['new','edit','account','mine','starred','saved','drafts'].includes(view))return location.replace(loginLink());
    if(view==='account')return account();
    if(view==='chat')return chatRoom(ticket);
    if(view==='new'||view==='edit')await edit(view,q,ticket);
    else if(view==='project')await detail(q,ticket);
    else await list(view,q,ticket);
  }catch(e){
    if(ticket!==epoch)return;
    main.innerHTML=back()+`<div class="box pad stack"><p role="alert">${esc(message(e))}</p><button id="retry">${t('重试','Try again')}</button></div>`;
    bind('retry',()=>route());
  }finally{
    clearTimeout(pending);
    if(ticket===epoch){
      if(loader)loader.replaceChildren();
      main.setAttribute('aria-busy','false');
      if(reset)scrollTo(0,0);
    }
  }
}
function accountSignal(){
  stopWatching();closeAlerts();
  try{localStorage.setItem('community-session',String(Date.now()))}catch{}
}
function verifyAccount(){
  dirty=false;
  $('main').innerHTML=initialContent;
  $('mast').replaceChildren();
  route();
}
window.addEventListener('storage',event=>{if(event.key==='community-session')verifyAccount()});
window.addEventListener('pageshow',event=>{if(event.persisted)verifyAccount()});
$('skip').textContent=t('跳至正文','Skip to content');
$('skip').onclick=ev=>{ev.preventDefault();$('main').focus()};
window.addEventListener('keydown',event=>{
  if(event.key==='/'&&!event.metaKey&&!event.ctrlKey&&!event.altKey&&!event.target.closest('input,textarea,select,[contenteditable]')&&$('search')){
    event.preventDefault();$('search').elements.q.focus();
  }
});
window.addEventListener('hashchange',()=>route());
window.addEventListener('beforeunload',e=>{if(dirty){e.preventDefault();e.returnValue=''}});
route();
