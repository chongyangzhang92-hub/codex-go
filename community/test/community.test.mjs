import {test} from 'node:test';
import assert from 'node:assert/strict';
import {once} from 'node:events';
import {randomUUID, createHash} from 'node:crypto';
import {mkdtemp,mkdir,rm,readFile,writeFile,access} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {createCommunity} from '../server.mjs';

async function fixture(t){
  const root=await mkdtemp(join(tmpdir(),'cg-community-'));
  const dir=join(root,'db'),files=join(root,'volume');
  await mkdir(files);
  let app,base;
  async function start(){
    app=createCommunity({dir,files,maxBytes:32,quota:40});
    app.server.listen(0,'127.0.0.1');
    await once(app.server,'listening');
    base='http://127.0.0.1:'+app.server.address().port;
  }
  async function stop(){
    if(!app.server.listening)return;
    app.server.close();
    await once(app.server,'close');
  }
  await start();
  t.after(async()=>{await stop();await rm(root,{recursive:true,force:true})});
  function client(){
    const who={cookie:'',id:''};
    async function call(path,body,status=200,headers={}){
      const raw=Buffer.isBuffer(body);
      const res=await fetch(base+path,{
        method:body===undefined?'GET':'POST',
        headers:{cookie:who.cookie,origin:base,'x-community-user':who.id,
          'content-type':raw?'application/octet-stream':'application/json',...headers},
        body:raw?body:JSON.stringify(body)
      });
      assert.equal(res.status,status,path+' '+res.status);
      if(res.headers.get('content-type').startsWith('application/octet-stream')){
        assert.match(res.headers.get('content-disposition'),/^attachment;/);
        return Buffer.from(await res.arrayBuffer());
      }
      const obj=await res.json();
      if(res.headers.has('set-cookie')){
        who.cookie=res.headers.get('set-cookie').split(';')[0];
        who.id=obj.user?.id||'';
      }
      return obj;
    }
    return Object.assign(call,{who,register:name=>call('/api/register',{name,password:'temporary local password'})});
  }
  return {client,dir,files,restart:async()=>{await stop();await start()},store:()=>app.store};
}
const sample={title:'演示 Demo',summary:'Description',kind:'skill',license:'MIT',body:'Text',tags:'工具, Example',notes:'First release',version:'1.0.0',files:[],publish:true};

test('private draft, attachments, immutable releases, optimistic saves and restart',async t=>{
  const f=await fixture(t);
  const a=f.client(),b=f.client(),anon=f.client();
  await a.register('User_one');await b.register('User_two');
  const bytes=Buffer.from('你好 World');
  const file=await a('/api/files?name='+encodeURIComponent('你好.txt'),bytes,201);
  assert.equal(file.digest,createHash('sha256').update(bytes).digest('hex'));
  assert.deepEqual(await readFile(join(f.files,'codex-go-community-files',file.id)),bytes);
  const data={...sample,files:[file.id]};
  await b('/api/projects',data,404);
  const draft=await a('/api/projects',{...data,publish:false});
  const url='/api/projects/'+draft.id;
  const download='/api/files/'+file.id;
  await anon(url,undefined,404);await b(url+'?draft=1',undefined,404);
  await b(download,undefined,404);await anon(download,undefined,404);
  assert.deepEqual(await a(download),bytes);
  assert.equal((await b('/api/projects?tab=drafts')).items.length,0);
  assert.equal((await a('/api/projects?tab=drafts')).items[0].release,draft.release);
  assert.equal((await anon('/api/projects')).items.length,0);
  const first=await a('/api/projects',{...data,id:draft.id,draft:draft.release});
  assert.deepEqual(await anon(download),bytes);
  assert.equal((await anon('/api/projects?kind=skill&q=DEMO+EXAMPLE')).items.length,1);
  assert.equal((await anon('/api/projects?q='+encodeURIComponent('演示'))).items.length,1);
  const next={...sample,id:first.id,current:first.release};
  assert.equal((await a('/api/projects',next,409)).error,'versionUsed');
  const secondDraft=await a('/api/projects',{...next,publish:false,version:'2.0.0',title:'Private'});
  assert.equal((await anon(url)).title,data.title);
  assert.equal((await b(url)).draft,undefined);
  await b(url+'?release='+secondDraft.release,undefined,404);
  await a('/api/projects',{...next,version:'2.0.0'},409);
  await a(url+'/delete',{expected:first.release},409);
  const latest=await a('/api/projects',{...next,draft:secondDraft.release,version:'2.0.0'});
  await f.restart();
  assert.equal((await a('/api/me')).user.name,'User_one');
  assert.equal((await anon(url)).versions.length,2);
  assert.equal((await anon(url)).files.length,0);
  assert.equal((await anon(url+'?release='+first.release)).files[0].name,'你好.txt');
  assert.deepEqual(await anon(download),bytes);
  await b(url+'/delete',{expected:latest.release},404);
  await a(url+'/delete',{expected:latest.release});
  await anon(download,undefined,404);
});

test('reactions, discussion, report, moderation and visibility',async t=>{
  const f=await fixture(t),a=f.client(),b=f.client(),guest=f.client();
  await a.register('Author');await b.register('Reader');
  const r=await a('/api/projects',sample),url='/api/projects/'+r.id;
  for(const action of ['like','save']){
    await guest(url+'/'+action,{active:true},401);
    await b(url+'/'+action,{active:true});
    assert.equal((await b(url+'/'+action,{active:true})).count,1);
  }
  assert.equal((await a('/api/projects?tab=saved')).items.length,0);
  assert.equal((await b('/api/projects?tab=saved')).items.length,1);
  await b(url+'/save',{active:false});
  assert.equal((await b('/api/projects?tab=saved')).items.length,0);
  await b(url+'/comments',{body:'<plain text>'},201);
  const [comment]=await guest(url+'/comments');
  assert.equal(comment.body,'<plain text>');
  await a(url+'/remove-comment',{comment:comment.id},404);
  await a(url+'/report',{comment:comment.id,reason:'Review'});
  await b(url+'/report',{reason:'Check release'});
  assert.equal(f.store().get('SELECT count(*) n FROM reports').n,2);
  await b(url+'/remove-comment',{comment:comment.id});
  assert.equal((await guest(url)).discussion,0);
  f.store().run('UPDATE projects SET hidden=1 WHERE id=?',r.id);
  await guest(url,undefined,404);
  assert.equal((await guest('/api/projects')).items.length,0);
});
test('session boundaries, quota, stale cleanup and independent volumes',async t=>{
  const f=await fixture(t),a=f.client(),b=f.client();
  await a.register('Alpha');
  await b('/api/register',{name:'ALPHA',password:'temporary local password'},409);
  await b('/api/projects?tab=mine',undefined,401);
  await a('/api/projects',sample,409,{'x-community-user':'other'});
  await a('/api/projects',sample,403,{origin:'https://example.org'});
  await a('/api/files?name=empty',Buffer.alloc(0),413);
  await a('/api/files?name=large',Buffer.alloc(33),413);
  const file=await a('/api/files?name=valid',Buffer.alloc(32),201);
  await a('/api/files?name=second',Buffer.alloc(9),413);
  const unrelated=join(f.files,randomUUID());
  await writeFile(unrelated,'Unrelated file');
  f.store().run('UPDATE uploads SET created=0 WHERE id=?',file.id);
  f.store().clean();
  await assert.rejects(access(join(f.store().files,file.id)),{code:'ENOENT'});
  assert.equal(await readFile(unrelated,'utf8'),'Unrelated file');
  const old=a.who.cookie;
  await a('/api/logout',{});
  assert.equal((await a('/api/me',undefined,200,{cookie:old})).user,null);
  await a('/api/login',{name:'Alpha',password:'wrong password'},401);
  await a('/api/login',{name:'alpha',password:'temporary local password'});
  assert.equal((await a('/api/me')).user.name,'Alpha');
});
