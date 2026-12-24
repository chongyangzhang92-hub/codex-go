import {createServer} from 'node:http';
import {randomBytes, randomUUID, createHash, scrypt, timingSafeEqual} from 'node:crypto';
import {promisify} from 'node:util';
import {fileURLToPath} from 'node:url';
import {join, resolve} from 'node:path';
import {open, readFile, rename, unlink} from 'node:fs/promises';
import {pipeline} from 'node:stream/promises';
import {openStore,fail,kinds,licenses} from './store.mjs';

const hash=promisify(scrypt);
const digest=value=>createHash('sha256').update(value).digest('hex');
const day=86400;
const token=()=>randomBytes(32).toString('hex');
const staticFiles=new Map([
  ['/icon.svg',['icon.svg','image/svg+xml']],
  ['/',['index.html','text/html']], ['/app.js',['app.js','text/javascript']],['/app.css',['app.css','text/css']]
]);
const json=(res,obj,status=200)=>{
  res.writeHead(status,{'Content-Type':'application/json; charset=utf-8'});
  res.end(JSON.stringify(obj));
};
async function readJSON(req){
  if(req.headers['content-type']?.split(';')[0]!=='application/json')fail('invalid',415);
  const chunks=[];
  let size=0;
  for await(const chunk of req){
    size+=chunk.length;
    if(size>300000)fail('tooLarge',413);
    chunks.push(chunk);
  }
  let value;
  try{value=JSON.parse(Buffer.concat(chunks).toString())}catch{fail('invalid')}
  if(!value || typeof value!=='object' || Array.isArray(value))fail('invalid');
  return value;
}
const text=(v,max)=>{
  if(typeof v!=='string'||!v.trim()||v.length>max||v.includes('\0'))fail('invalid');
  return v.trim();
};
const bounded=(n,cap)=>Number.isSafeInteger(n)&&n>0&&n<=cap?n:fail('invalid');
export function createCommunity(opts={}){
  const maxBytes=bounded(Number(opts.maxBytes??process.env.COMMUNITY_MAX_FILE_BYTES??104857600),10737418240);
  const quota=bounded(Number(opts.quota??process.env.COMMUNITY_USER_BYTES??1073741824),Number.MAX_SAFE_INTEGER);
  const origin=opts.origin||process.env.COMMUNITY_ORIGIN;
  if(origin && (!origin.startsWith('https://')||new URL(origin).origin!==origin))throw Error('Expected an HTTPS origin, no path or trailing slash.');
  const cookieName=origin?'__Host-cgcommunity':'cgcommunity';
  const db=openStore(opts);
  db.clean();
  const cleanup=setInterval(()=>db.clean(),3600000).unref();
  const rates=new Map();
  const rate=(key,max)=>{
    const now=Date.now();
    if(!rates.has(key)||rates.get(key).until<now)rates.set(key,{until:now+60000,n:0});
    if(++rates.get(key).n>max)fail('rate',429);
  };
  const trim=setInterval(()=>{for(const [k,v] of rates)if(v.until<Date.now())rates.delete(k)},60000).unref();
  let hashing=0;
  function setCookie(res,session,age){
    res.setHeader('Set-Cookie',cookieName+'='+session+'; Max-Age='+age+'; Path=/; HttpOnly; SameSite=Strict'+(origin?'; Secure':''));
  }
  async function account(req,res,register,old){
    const {name,password}=await readJSON(req);
    if(typeof name!=='string'||!/^[a-zA-Z0-9][a-zA-Z0-9_-]{2,31}$/.test(name)||
       typeof password!=='string'||password.length<10||password.length>160)fail('credentials');
    rate('auth'+name.toLowerCase(),12);
    if(hashing>=4)fail('rate',429);
    let user=register?null:db.get('SELECT * FROM users WHERE name=?',name);
    const salt=user?.salt||token();
    let verifier;
    hashing++;
    try{
      verifier=await hash(password,salt,64,{N:32768,r:8,p:2,maxmem:64*1024*1024});
    }finally{hashing--}
    if(register){
      if(db.get('SELECT 1 FROM users WHERE name=?',name))fail('nameTaken',409);
      user={id:randomUUID(),name};
      db.run('INSERT INTO users VALUES(?,?,?,?,?)',user.id,name,salt,verifier.toString('hex'),Date.now());
    }else if(!user||!timingSafeEqual(verifier,Buffer.from(user.verifier,'hex')))fail('incorrect',401);
    const session=token();
    db.run('DELETE FROM sessions WHERE digest=?',old);
    db.run('INSERT INTO sessions VALUES(?,?,?)',digest(session),user.id,Date.now()+30*day*1000);
    setCookie(res,session,30*day);
    json(res,{user:{id:user.id,name:user.name}});
  }
  const pending=new Map();
  async function upload(req,res,uid,q){
    const name=text(q.get('name'),200);
    if(/[\/\\\u0000-\u001f\u007f\u202a-\u202e\u2066-\u2069]/u.test(name)||name==='.'||name==='..')fail('invalid');
    if(req.headers['content-type']!=='application/octet-stream')fail('invalid',415);
    const bytes=Number(req.headers['content-length']);
    if(!Number.isSafeInteger(bytes)||bytes<=0||bytes>maxBytes)fail('tooLarge',413);
    const used=db.get('SELECT coalesce(sum(size),0) n FROM uploads WHERE owner=?',uid).n;
    if(used+(pending.get(uid)||0)+bytes>quota)fail('quota',413);
    pending.set(uid,(pending.get(uid)||0)+bytes);
    const id=randomUUID(), path=join(db.files,id);
    const h=createHash('sha256');
    let handle,committed=false,temp=false,moved=false;
    try{
      handle=await open(path+'.part','wx',0o600);
      temp=true;
      let size=0;
      for await(const chunk of req){
        size+=chunk.length;
        if(size>bytes)fail('tooLarge',413);
        h.update(chunk);
        await handle.writeFile(chunk);
      }
      if(size!==bytes)fail('invalid');
      await handle.sync();
      await handle.close();
      handle=null;
      const digest=h.digest('hex');
      await rename(path+'.part',path);
      moved=true;
      db.run('INSERT INTO uploads (id,owner,name,size,digest,created) VALUES(?,?,?,?,?,?)',id,uid,name,size,digest,Date.now());
      committed=true;
      json(res,{id,name,size,digest},201);
    }finally{
      if(handle)await handle.close().catch(()=>{});
      if(temp&&!committed)await unlink(moved?path:path+'.part').catch(()=>{});
      const remaining=pending.get(uid)-bytes;
      if(remaining)pending.set(uid,remaining);else pending.delete(uid);
    }
  }
  async function download(res,id,uid){
    const file=db.get('SELECT * FROM uploads WHERE id=? AND EXISTS ('+
      'SELECT 1 FROM attachments a JOIN releases r ON a.release=r.id JOIN projects p ON r.project=p.id '+
      'WHERE a.file=uploads.id AND p.hidden=0 AND (r.published IS NOT NULL OR (p.owner=? AND p.draft=r.id)))',id,uid);
    if(!file)fail('notFound',404);
    const handle=await open(join(db.files,id),'r').catch(()=>fail('fileMissing',404));
    try{
      res.writeHead(200,{'Content-Type':'application/octet-stream','Content-Length':file.size,
        'Content-Disposition':"attachment; filename=\"download\"; filename*=UTF-8''"+encodeURIComponent(file.name).replace(/['()*]/g,c=>'%'+c.charCodeAt(0).toString(16))});
      await pipeline(handle.createReadStream(),res);
      db.run('UPDATE uploads SET downloads=downloads+1 WHERE id=?',id);
    }finally{await handle.close()}
  }
  async function route(req,res){
    const host=req.headers.host, actual='http://'+host;
    const address=origin||actual;
    if(origin ? host!==new URL(origin).host : !/^(localhost|127\.0\.0\.1)(:\d+)?$/.test(host))fail('forbidden',403);
    const url=new URL(req.url,address);
    if(url.origin!==address)fail('forbidden',403);
    const path=url.pathname,q=url.searchParams,get=req.method==='GET';
    if(get&&staticFiles.has(path)){
      const [file,type]=staticFiles.get(path);
      const data=await readFile(new URL('./public/'+file,import.meta.url));
      res.writeHead(200,{'Content-Type':type+'; charset=utf-8'});
      return res.end(data);
    }
    if(!get && (req.method!=='POST'||req.headers.origin!==address))fail('forbidden',403);
    const sid=(req.headers.cookie||'').split(';').map(s=>s.trim()).find(s=>s.startsWith(cookieName+'='))?.slice(cookieName.length+1);
    const key=digest(sid||'');
    const user=sid?db.get('SELECT u.id,u.name FROM users u JOIN sessions s ON u.id=s.user WHERE s.digest=? AND s.expires>?',key,Date.now())||null:null;
    const uid=user?.id||null;
    if(path==='/api/me'&&get)return json(res,{user,maxBytes,quota,kinds,licenses});
    if(!get&&(path==='/api/login'||path==='/api/register'))return account(req,res,path==='/api/register',key);
    if(!get){
      if(!uid)fail('signIn',401);
      if(req.headers['x-community-user']!==uid)fail('accountChanged',409);
      rate(uid,120);
    }
    if(!get&&path==='/api/logout'){
      db.run('DELETE FROM sessions WHERE digest=?',key);
      setCookie(res,'',0);
      return json(res,{ok:true});
    }
    if(get&&path==='/api/projects')return json(res,db.list(q,uid));
    if(!get&&path==='/api/projects')return json(res,db.save(await readJSON(req),uid));
    if(!get&&path==='/api/files')return upload(req,res,uid,q);
    const asset=path.match(/^\/api\/files\/([a-f0-9-]{36})$/);
    if(get&&asset)return download(res,asset[1],uid);
    const match=path.match(/^\/api\/projects\/([a-f0-9-]{36})(?:\/(delete|like|save|comments|report|remove-comment))?$/);
    if(!match)fail('notFound',404);
    const [,id,action]=match;
    if(get&&!action)return json(res,db.detail(id,uid,{draft:q.get('draft')==='1',release:q.get('release')}));
    if(get&&action==='comments')return json(res,db.comments(id,uid,Math.max(0,parseInt(q.get('offset'))||0)));
    if(get)fail('notFound',404);
    const input=await readJSON(req);
    if(action==='delete'){
      db.remove(id,uid,input.draft===true,input.expected);
      return json(res,{ok:true});
    }
    db.visible(id);
    if(action==='like'||action==='save'){
      if(typeof input.active!=='boolean')fail('invalid');
      db.run(input.active?'INSERT OR IGNORE INTO reactions VALUES(?,?,?)':'DELETE FROM reactions WHERE project=? AND user=? AND kind=?',id,uid,action);
      return json(res,{active:input.active,count:db.get('SELECT count(*) n FROM reactions WHERE project=? AND kind=?',id,action).n});
    }
    if(action==='comments'){
      rate(uid+'discussion',20);
      db.run('INSERT INTO comments VALUES(?,?,?,?,?)',randomUUID(),id,uid,text(input.body,3000),Date.now());
      return json(res,{ok:true},201);
    }
    if(action==='remove-comment'){
      if(!db.run('DELETE FROM comments WHERE project=? AND id=? AND author=?',id,text(input.comment,36),uid).changes)fail('notFound',404);
      return json(res,{ok:true});
    }
    if(action==='report'){
      const comment=input.comment?text(input.comment,36):'';
      if(comment&&!db.get('SELECT 1 FROM comments WHERE project=? AND id=?',id,comment))fail('notFound',404);
      db.run('INSERT INTO reports VALUES(?,?,?,?,?,?,NULL) ON CONFLICT(project,comment,reporter) DO UPDATE SET reason=excluded.reason,created=excluded.created,resolved=NULL',
        randomUUID(),id,comment,uid,text(input.reason,1000),Date.now());
      return json(res,{ok:true});
    }
    fail('notFound',404);
  }
  const server=createServer({requestTimeout:600000,headersTimeout:15000},(req,res)=>{
    res.setHeader('X-Content-Type-Options','nosniff');
    res.setHeader('Cache-Control','no-store');
    res.setHeader('Referrer-Policy','no-referrer');
    res.setHeader('Cross-Origin-Resource-Policy','same-origin');
    res.setHeader('Content-Security-Policy',"default-src 'self'; base-uri 'none'; frame-ancestors 'none'; object-src 'none'; form-action 'self'");
    route(req,res).catch(e=>{
      if(res.headersSent||res.destroyed)return res.destroy();
      if(!e.status)console.error('[community]',e.code||e.name);
      json(res,{error:e.status?e.code:'server'},e.status||500);
    });
  });
  server.on('close',()=>{clearInterval(cleanup);clearInterval(trim);db.db.close()});
  return {server,store:db};
}
if(process.argv[1]&&resolve(process.argv[1])===fileURLToPath(import.meta.url)){
  process.umask(0o077);
  const port=bounded(Number(process.env.COMMUNITY_PORT||41738),65535);
  const {server}=createCommunity();
  server.listen(port,'127.0.0.1',()=>console.log('Community listening on http://127.0.0.1:'+port+'/'));
  for(const sig of ['SIGTERM','SIGINT'])process.once(sig,()=>server.close());
}
