'use strict';

function repoURL(id,tab='code',options={}){
  return page('project',{id,...(tab==='code'?{}:{tab}),...options});
}

function exploreAside(items){
  const topics=[...new Set(items.filter(item=>item.published).flatMap(item=>item.tags.split(/[,\s，]+/).filter(Boolean)))].slice(0,10);
  return `<aside class="sidebar">
    <section class="chat-card"><h3>${icon('globe')} ${labels.chat}</h3>
      <p>${t('和世界各地的创作者聊代码、工具和使用技巧。','Meet creators around the world. Share questions, code and tips.')}</p>
      <a class="button" href="#chat">${t('进入聊天室','Join the conversation')} ${icon('forward')}</a>
    </section>
    <section><h3>${t('浏览类别','Browse by category')}</h3>
      <div class="categories">${state.kinds.map(k=>`<a href="${page('discover',{kind:k})}"><i class="dot ${esc(k)}"></i>${labels[k]}</a>`).join('')}</div>
    </section>
    ${topics.length?`<section><h3>${t('相关话题','Related topics')}</h3><div class="tags">${topics.map(tag=>`<a class="pill tag" href="${page('discover',{q:tag})}">${esc(tag)}</a>`).join('')}</div></section>`:''}
    <section class="hint">${icon('lock')} ${t('草稿和收藏仅自己可见。公开发布前，请移除密钥和个人信息。','Drafts and bookmarks are private. Remove credentials and personal data before publishing.')}</section>
  </aside>`;
}

// A small Markdown subset. Construct every tag here, escape user text and never load remote embeds.
function markdown(source){
  const output=[],lines=source.replace(/\r\n?/g,'\n').split('\n');
  const inline=text=>text.split(/(`[^`\n]+`|\*\*[^*\n]+\*\*|\[[^\]\n]{1,240}\]\(https?:\/\/[^\s)]+\))/i).map((part,i)=>{
    if(i%2===0)return esc(part);
    if(part[0]==='`')return '<code>'+esc(part.slice(1,-1))+'</code>';
    if(part.startsWith('**'))return '<strong>'+esc(part.slice(2,-2))+'</strong>';
    const split=part.indexOf('](');
    try{
      const url=new URL(part.slice(split+2,-1));
      if(!['http:','https:'].includes(url.protocol)||url.username||url.password)return esc(part);
      return `<a href="${esc(url.href)}" rel="noopener noreferrer nofollow ugc" target="_blank">${esc(part.slice(1,split))}</a>`;
    }catch{return esc(part)}
  }).join('');
  const cells=line=>line.trim().replace(/^\||\|$/g,'').split('|').map(cell=>cell.trim());
  for(let i=0;i<lines.length;i++){
    const line=lines[i];
    if(!line.trim())continue;
    if(/^```/.test(line)){
      const block=[];
      while(++i<lines.length&&!/^```/.test(lines[i]))block.push(lines[i]);
      output.push('<pre><code>'+esc(block.join('\n'))+'</code></pre>');
      continue;
    }
    if(line.includes('|')&&lines[i+1]?.includes('|')&&cells(lines[i+1]).every(cell=>/^:?-{2,}:?$/.test(cell))){
      const headers=cells(line).map(c=>'<th>'+inline(c)+'</th>').join(''),rows=[];
      i++;
      while(lines[i+1]?.includes('|'))rows.push('<tr>'+cells(lines[++i]).map(c=>'<td>'+inline(c)+'</td>').join('')+'</tr>');
      output.push(`<div class="table"><table><thead><tr>${headers}</tr></thead><tbody>${rows.join('')}</tbody></table></div>`);
      continue;
    }
    const heading=line.match(/^(#{1,6})\s+(.+)$/);
    if(heading){
      const level=Math.min(heading[1].length+1,6);
      output.push(`<h${level}>${inline(heading[2])}</h${level}>`);
      continue;
    }
    if(/^(-{3,}|\*{3,})$/.test(line)){output.push('<hr>');continue}
    if(/^>/.test(line)){output.push('<blockquote>'+inline(line.slice(1).trimStart())+'</blockquote>');continue}
    if(/^[-*+]\s+/.test(line)||/^\d+\.\s+/.test(line)){
      const ordered=/^\d/.test(line),list=ordered?'ol':'ul',pattern=ordered?/^\d+\.\s+/:/^[-*+]\s+/;
      const items=[];
      do{items.push('<li>'+inline(lines[i].replace(pattern,''))+'</li>')}while(pattern.test(lines[i+1]||'')&&++i);
      output.push(`<${list}>${items.join('')}</${list}>`);
      continue;
    }
    output.push('<p>'+inline(line)+'</p>');
  }
  return output.join('');
}

function repoAside(r){
  return `<aside class="sidebar">
    <section><h3>${t('关于','About')}</h3><p>${esc(r.summary)}</p>${tags(r)}
      <div class="stack small meta-links">
        <span>${icon('mine')} ${esc(labels[r.license]||r.license)}</span>
        <span>${icon('like')} <b id="likes-count">${r.likes}</b> ${t('个星标','stars')}</span>
        <span>${icon('fork')} ${r.forks??0} ${t('个派生仓库','forks')}</span>
        <a href="${repoURL(r.id,'discussion')}">${icon('chat')} ${r.discussion} ${t('条讨论','comments')}</a>
      </div>
    </section>
    <section><h3><a href="${repoURL(r.id,'releases')}">${labels.releases}</a> <span class="count">${r.versions.length}</span></h3>
    <p><a href="${repoURL(r.id,'releases')}">${icon('releases')} ${esc(r.versions[0].version)}</a> <span class="pill latest">${labels.latest}</span></p>
    <time>${date(r.versions[0].published)}</time></section>
    <section class="hint">${t('附件由用户提供，未经检测。请先核实来源。','User uploads are unscanned. Verify their source before opening.')}</section>
    ${r.mine&&r.release===r.current?`<section><button class="quiet danger" id="remove">${t('删除仓库','Delete repository')}</button></section>`:''}
  </aside>`;
}

// The README entered in the editor has no upload id. Use the same list for
// browsing, file search and path-based navigation between releases.
function browsableFiles(r){
  if(!r.body||r.files.some(f=>f.name.toLowerCase()==='readme.md'))return r.files;
  return [...r.files,{name:'README.md',id:'readme',size:new TextEncoder().encode(r.body).length}];
}

function fileTree(r,dir,link){
  const folders=new Set(),files=[];
  for(const file of browsableFiles(r)){
    if(!file.name.startsWith(dir))continue;
    const leaf=file.name.slice(dir.length);
    if(leaf.includes('/'))folders.add(leaf.slice(0,leaf.indexOf('/')+1));
    else files.push({...file,leaf});
  }
  const row=(folder,name,url,extra)=>`<div class="tree-row">
    <a href="${url}" class="${folder?'folder':''}">${icon(folder?'folder':'file',folder)}<bdi>${esc(name)}</bdi></a>
    <span class="hint">${extra}</span></div>`;
  const entries=[];
  if(dir)entries.push(row(true,'..',link({dir:dir.slice(0,-1).split('/').slice(0,-1).map(s=>s+'/').join('')}),''));
  for(const folder of [...folders].sort())entries.push(row(true,folder.slice(0,-1),link({dir:dir+folder}), ''));
  for(const file of files.sort((a,b)=>a.leaf.localeCompare(b.leaf))){
    const download=file.id==='readme'?'':`<a class="quiet" aria-label="${t('下载','Download')} ${esc(file.leaf)}" href="./api/files/${file.id}" download="${esc(file.leaf)}">${icon('download')}</a>`;
    entries.push(row(false,file.leaf,link({file:file.id}),size(file.size)+download));
  }
  return `<div class="box file-tree"><div class="between section">
    <span><b>${esc(r.author)}</b> ${esc(r.version)}</span>
    <a href="${repoURL(r.id,'releases',{release:r.release})}">${icon('latest')} ${date(r.published)}</a>
  </div>${entries.join('')}</div>`;
}

function releaseChanges(base,head) {
  const previous=new Map(base.files.map(f=>[f.name,f]));
  const current=new Map(head.files.map(f=>[f.name,f]));
  const changes=[];
  for(const name of [...new Set([...previous.keys(),...current.keys()])].sort()){
    const a=previous.get(name),b=current.get(name);
    if(a?.digest===b?.digest)continue;
    changes.push({name,status:!a?'added':!b?'removed':'modified',before:a?.id,after:b?.id});
  }
  return {changes,oldBody:base.body,newBody:head.body};
}

async function compareReleases(r,baseId,ticket){
  if(!r.versions.some(v=>v.id===baseId))throw Error('notFound');
  const base=await api(project(r.id)+'?release='+encodeURIComponent(baseId));
  if(ticket!==epoch)return;
  const comparison=releaseChanges(base,r);
  const count=comparison.changes.length+Number(base.body!==r.body);
  const versions=(id,what,selected)=>`<label>${what}<select id="${id}" class="wide">${r.versions.map(v=>`<option value="${v.id}" ${v.id===selected?'selected':''}>${esc(v.version)}</option>`).join('')}</select></label>`;
  const url=(from,to)=>repoURL(r.id,'releases',{base:from,release:to});
  $('repo-content').innerHTML=`<div class="between wide-mobile"><h2>${icon('diff')} ${t('比较版本','Compare releases')}</h2>
    <a class="button" href="${repoURL(r.id,'releases',{release:r.release})}">${labels.releases}</a></div>
    <div class="box pad compare-select">
    ${versions('base',t('基准版本','Base'),base.release)}
    <a class="button" href="${url(r.release,base.release)}" aria-label="${t('交换版本','Swap versions')}">⇄</a>
    ${versions('head',t('对比版本','Compare'),r.release)}</div>
    <h3>${count?`${count} ${t('个文件有变化','changed files')}`:t('两个版本的文件和 README 相同。','Identical files and README.')}</h3>
    <div id="changes" class="stack"></div>`;
  for(const id of ['base','head'])bind(id,()=>go(url($('base').value,$('head').value)),'change');
  reviewChanges(comparison,ticket);
}

function bindHistory(r,selected,readme,ticket){
  let cursor=0;
  const versions=r.versions;
  const history=$('file-history');
  const more=$('more-history');
  const mount=$('history-rows');
  async function loadNext(){
    const end=Math.min(cursor+6,versions.length);
    for(;cursor<end;cursor++){
      const v=versions[cursor];
      const data=v.id===r.release?r:await api(project(r.id)+'?release='+encodeURIComponent(v.id));
      if(ticket!==epoch)return;
      const file=readme?(data.body?{id:'readme'}:null):data.files.find(f=>f.name===selected.name);
      const url=repoURL(r.id,'code',{release:v.id,file:file?.id});
      const row=document.createElement('div');
      row.className='between history-row';
      row.innerHTML=`<div>${file?`<a href="${url}">${esc(v.version)}</a>`:`${esc(v.version)} · ${t('文件不存在','Absent')}`}
        ${v.id===r.release?`<span class="pill latest">${t('当前查看','Viewing')}</span>`:''}
        <time>${date(v.published)}</time></div>
        ${cursor+1<versions.length?`<a href="${repoURL(r.id,'releases',{base:versions[cursor+1].id,release:v.id})}">${icon('diff')} ${t('比较版本','Compare')}</a>`:''}`;
      mount.appendChild(row);
    }
    more.hidden=cursor===versions.length;
  }
  bind('more-history',loadNext);
  bind('history',()=>{
    history.hidden=!history.hidden;
    $('history').setAttribute('aria-expanded',String(!history.hidden));
    if(!history.hidden&&!cursor)more.click();
  });
}

function fileCode(text,truncated=false,makeLink){
  if(text===null)return `<div class="pad hint">${t('二进制文件无法预览，请下载查看。','Binary file. Download to view it.')}</div>`;
  // A carriage return inside a span becomes a second line break in HTML.
  const lines=text.replace(/\r\n?/g,'\n').replace(/\n$/,'').split('\n'),count=Math.min(5000,lines.length);
  const nums=Array.from({length:count},(_,i)=>`<a data-line="${i+1}" href="${makeLink(i+1)}">${i+1}</a>`).join('\n');
  const body=lines.slice(0,count).map((s,i)=>`<span data-row="${i+1}">${esc(s)}</span>`).join('\n');
  const listing=`<div class="source" dir="ltr"><pre class="numbers">${nums}</pre><pre><code>${body}</code></pre></div>`;
  return listing+(count<lines.length||truncated?`<p class="notice">${t('已显示部分内容。请下载完整文件。','Partial preview. Download for the full file.')}</p>`:'');
}

function bindCodeLines(link,file,q,ticket){
  const source=$('source');
  const lineLink=n=>link({file,line:n});
  const mark=(n,scroll)=>{
    const active=source.querySelector(`[data-line="${n}"]`);
    if(!active)return;
    for(const old of source.querySelectorAll('.marked'))old.classList.remove('marked');
    active.classList.add('marked');
    const row=source.querySelector(`[data-row="${n}"]`);
    row.classList.add('marked');
    if(scroll)requestAnimationFrame(()=>{if(ticket===epoch)active.scrollIntoView({block:'center'})});
  };
  const initial=Number(q.get('line'));
  if(Number.isInteger(initial)&&initial>0)mark(initial,true);
  source.addEventListener('click',e=>{
    const anchor=e.target.closest('a[data-line]');
    if(!anchor||e.metaKey||e.ctrlKey||e.altKey||e.shiftKey)return;
    e.preventDefault();
    const n=anchor.dataset.line;
    mark(n,false);
    activeHash=lineLink(n);
    history.replaceState(history.state,'',activeHash);
  });
}

async function repository(r,section,q,ticket){
  const link=opts=>repoURL(r.id,section,{release:r.release,...opts});
  const target=$('repo-content');
  const releaseURL=repoURL(r.id,'releases',{release:r.release});
  const previous=r.versions[r.versions.findIndex(v=>v.id===r.release)+1];
  const compare=previous||r.versions.find(v=>v.id!==r.release);
  const compareLink=compare?`<a class="button" id="compare-releases" href="${repoURL(r.id,'releases',{release:r.release,base:compare.id})}">${icon('diff')} ${t('比较版本','Compare')}</a>`:'';
  if(section==='releases'){
    if(q.has('base'))return compareReleases(r,q.get('base'),ticket);
    target.innerHTML=`<div class="release-grid">
    <nav class="box versions" aria-label="${labels.releases}"><h3 class="section">${labels.releases} · ${r.versions.length}</h3>
      ${r.versions.map(v=>`<a href="${link({release:v.id})}" ${r.release===v.id?'aria-current="page"':''}>${icon('releases')} ${esc(v.version)} <time>${date(v.published)}</time></a>`).join('')}
    </nav>
    <section class="stack">
      ${compareLink}
      <div class="box"><div class="section between wide-mobile"><h2>${esc(r.version)} ${r.release===r.current?`<span class="pill latest">${labels.latest}</span>`:''}</h2>
      <a class="button" href="${repoURL(r.id,'code',{release:r.release})}">${icon('code')} ${t('浏览文件','Browse files')}</a></div>
      <div class="pad"><p class="hint">${esc(r.author)} · ${date(r.published)}</p><div class="markdown space">${markdown(r.notes||r.summary)}</div></div></div>
      <div class="box"><div class="section"><h3>${t('发布文件','Assets')} · ${r.files.length}</h3>
        <p class="hint">${t('下载前请核对来源。文件未经检测。','Check the source before downloading. Files are unscanned.')}</p></div>
        ${r.files.length?r.files.map(f=>fileRow(f)).join(''):`<p class="pad hint">${t('这个版本仅包含 README。','This release contains only a README.')}</p>`}
      </div>
    </section></div>`;
    return;
  }
  const available=browsableFiles(r);
  const path=q.get('path');
  // Upload ids can change between releases. Resolve the old path against the
  // newly loaded snapshot once, then keep sharing immutable, id-based links.
  if(path){
    const match=available.find(f=>f.name===path);
    const opts={};
    if(match){
      opts.file=match.id;
      if(q.has('line'))opts.line=q.get('line');
    }else if(path.endsWith('/')&&r.files.some(f=>f.name.startsWith(path)))opts.dir=path;
    else toast(t('此版本没有该路径，已返回仓库根目录。','Path missing in this release. Showing the repository root.'));
    activeHash=link(opts);
    history.replaceState(history.state,'',activeHash);
    q=new URLSearchParams(opts);
  }
  const file=q.get('file'),readme=file==='readme'&&!!r.body;
  const selected=readme?{name:'README.md'}:r.files.find(f=>f.id===file);
  const dir=selected?selected.name.slice(0,selected.name.lastIndexOf('/')+1):q.get('dir')||'';
  if((file&&!selected)||(dir&&(!dir.endsWith('/')||!r.files.some(f=>f.name.startsWith(dir)))))throw Error('notFound');
  const crumbs=`<nav class="crumb path"><a href="${link({})}">${esc(r.title)}</a>${dir.split('/').filter(Boolean).map((part,index,array)=>` / <a href="${link({dir:array.slice(0,index+1).join('/')+'/'})}">${esc(part)}</a>`).join('')}${selected?' / '+esc(selected.name.split('/').at(-1)):''}</nav>`;
  const description=`<div class="box"><h3 class="section">${icon('mine')} README</h3><article class="pad markdown">${markdown(r.body)}</article></div>`;
  target.innerHTML=`<div class="repo-grid"><section class="stack">
    <div class="between toolbar">
      <label class="row">${icon('branch')}<select id="version" class="version" aria-label="${labels.version}">${r.versions.map(v=>`<option value="${v.id}" ${r.release===v.id?'selected':''}>${esc(v.version)}${v.id===r.current?' · '+labels.latest:''}</option>`).join('')}</select></label>
      ${available.length?`<button id="find-file" aria-expanded="false" aria-controls="file-search">${icon('find')} ${t('查找文件','Go to file')}</button>`:''}
      <a href="${releaseURL}" class="button primary">${icon('releases')} ${labels.releases}</a>
    </div>
    <div class="box pad stack" hidden id="file-search"><input id="filename" type="search" placeholder="${t('输入文件路径','Type a file path')}" aria-label="${t('查找文件','Find file')}"><div id="matches" class="stack small"></div></div>
    ${dir||file?crumbs:''}
    ${selected?`<section class="box"><div class="between section wide-mobile"><h3>${icon('file')} ${esc(selected.name.split('/').at(-1))}</h3>
      <div class="actions"><button id="history" aria-expanded="false" aria-controls="file-history">${icon('latest')} ${t('文件历史','History')}</button>
      <button id="copy-source">${icon('copy')} ${t('复制内容','Copy contents')}</button></div></div>
      <div id="file-history" hidden><div id="history-rows"></div><button id="more-history">${t('更多版本','More releases')}</button></div>
      <div id="source" aria-live="polite"><p class="pad">${t('正在加载…','Loading…')}</p></div>
      ${readme?'':fileRow(selected)}</section>`:
      fileTree(r,dir,link)+(!dir&&r.body?description:'')}
    </section>${repoAside(r)}</div>`;
  bind('version',()=>{
    const path=selected?.name||dir;
    const line=$('source')?.querySelector('[data-line].marked')?.dataset.line;
    go(link({release:$('version').value,...(path?{path}:{}),...(line?{line}:{})}));
  },'change');
  bind('remove',()=>removeProject(r,false));
  function search(){
    const searchTerm=$('filename').value.trim().toLowerCase();
    const entries=available.filter(f=>f.name.toLowerCase().includes(searchTerm));
    $('matches').innerHTML=entries.map(f=>`<a href="${link({file:f.id})}">${icon('file')} ${esc(f.name)}</a>`).join('')||t('未找到文件','No files found');
  }
  bind('find-file',()=>{
    const box=$('file-search');
    box.hidden=!box.hidden;
    $('find-file').setAttribute('aria-expanded',String(!box.hidden));
    if(!box.hidden){search();$('filename').focus()}
  });
  $('filename').addEventListener('keydown',ev=>{
    if(ev.key==='Escape'){
      ev.preventDefault();
      $('find-file').click();
      $('find-file').focus();
    }else if(ev.key==='Enter'&&!ev.isComposing)$('matches').querySelector('a')?.click();
  });
  $('filename').addEventListener('input',search);
  if(!selected)return;
  bindHistory(r,selected,readme,ticket);
  $('copy-source').hidden=true;
  async function loadPreview(){
    const source=$('source');
    source.setAttribute('aria-busy','true');
    try{
      const preview=readme?{text:r.body}:await api('./api/files/'+selected.id+'/preview');
      if(ticket!==epoch)return;
      source.innerHTML=fileCode(preview.text,preview.truncated,n=>link({file,line:n}));
      bindCodeLines(link,file,q,ticket);
      if(preview.text!==null&&!preview.truncated){
        $('copy-source').hidden=false;
        bind('copy-source',async()=>{
          try{
            await navigator.clipboard.writeText(preview.text);
            toast(t('内容已复制','Contents copied'));
          }catch{
            const range=document.createRange();
            range.selectNodeContents(source.querySelector('code'));
            const selection=window.getSelection();
            selection.removeAllRanges();
            selection.addRange(range);
            toast(t('浏览器未允许复制，已选中预览内容。','Clipboard unavailable. Preview text selected.'));
          }
        });
      }
    }catch(e){
      if(ticket!==epoch)return;
      source.innerHTML=`<div class="pad stack"><p role="alert">${t('预览加载失败。','Preview unavailable.')} ${esc(message(e))}</p>
        <button id="retry-preview">${t('重新加载预览','Retry preview')}</button></div>`;
      bind('retry-preview',loadPreview);
    }finally{source.setAttribute('aria-busy','false')}
  }
  await loadPreview();
}
