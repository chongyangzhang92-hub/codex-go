/** Build from the original private desktop archive or the verified APK's desktop inputs. */
import { createHash } from "node:crypto";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";
import {stageMarketplace} from "./marketplace.mjs";
import {stageSkills} from "./skills.mjs";
import {patchRenderer} from "./renderer-patches.mjs";
import {mobileBootstraps, patchMobileBootstrap} from "./startup-patches.mjs";
import {upgradeWebPack,writeWebPack} from "./web-pack.mjs";
import fs from "node:fs";
import path from "node:path";
import { execFileSync } from "node:child_process";
const dir = path.dirname(fileURLToPath(import.meta.url));
const repo = path.join(dir,"codex-web");
const require = createRequire(path.resolve(process.env.CODEX_WEB_MODULES || path.join(repo,"node_modules"),"../package.json"));
const fromApk = process.argv.includes("--from-apk");
const asar = fromApk ? null : require("@electron/asar");
const input = path.resolve(process.env.CODEX_DESKTOP_ASAR || "");
const dest = path.resolve(process.argv[2] || path.join(dir,"../build/mobile"));
const stage = path.join(dest,"stage");
const runtime = path.join(dest,"runtime");
const app = path.join(runtime,"scratch/asar");
const assets = path.join(dest,"assets/codex-mobile");
const mkdir = p => fs.mkdirSync(p,{recursive:true});
const save = (name, value) => { mkdir(path.dirname(name)); fs.writeFileSync(name,value) };
const copy = (from,to) => fs.cpSync(from,to,{recursive:true,force:true});
const digest = b => createHash("sha256").update(b).digest("hex");
const expected = "a77588b2dcfa9b394d722dd8c2c8b13d3a09bacd49c839cc715245742dba6048";
if (!fromApk && (!fs.statSync(input).isFile() || digest(fs.readFileSync(input))!==expected))
  throw new Error("Expected the user's unmodified desktop app.asar 26.1103.60933");
const read = key => fromApk ? fs.readFileSync(path.join(app,key)) : asar.extractFile(input,key);
const meta = JSON.parse(read("package.json"));
if(meta.version !== "26.1103.60933") throw Error("Unexpected desktop version");
function patch(key, content) {
  let s = content.toString("utf8").replaceAll('encodingLevel="structuredClonable"','encodingLevel="jsonCompatible"');
  function swap(a,b) {
    if(s.split(a).length !== 2) throw Error("Unexpected desktop build: "+key+" "+a.slice(0,30));
    s=s.replace(a,()=>b);
  }
  if(key.endsWith("early-bootstrap-815-e030c49be4b9c405.js"))
    swap('setWindowContext:e=>{for(let t of(Z=e,er.BrowserWindow.getAllWindows()))','setWindowContext:e=>{globalThis.__codexElectronIpcBridge?.setRendererWindowFactory(()=>X.createPrimaryWindow({show:!1}));for(let t of(Z=e,er.BrowserWindow.getAllWindows()))');
  if(key.endsWith("early-bootstrap-815-e030c49be4b9c405.js")){
    // Electron utilityProcess is not part of Bun. Use the bundled worker_threads path.
    swap('if("git"===this.id){let n=new er.MessageChannelMain','if("git"===this.id&&typeof er.utilityProcess?.fork==="function"){let n=new er.MessageChannelMain');
    swap(':"/tmp/codex-app-tools";',':process.env.TMPDIR+"/codex-app-tools";');
  }
  // Keep AF_UNIX names below 108 bytes. Android cannot use the desktop /tmp fallback.
  if(key.endsWith("early-bootstrap-824-8c6252e0131a7fe3.js"))
    swap('let e=o.join((0,l.D)(),"ipc"),t=o.join(e,"ipc.sock")','let e=process.env.SOL_WEB_IPC_DIR||o.join((0,l.D)(),"ipc"),t=o.join(e,"ipc.sock")');
  if(key===".vite/build/preload.js")
    swap('isDeviceCheckSupported:()=>"darwin"===process.platform&&"arm64"===process.arch','isDeviceCheckSupported:()=>false');
  if(key.endsWith("182735.7f13786b92.js")){
    // The Electron-only Git port cannot be transferred across the mobile IPC
    // transport. Use the same registered channel as the other native workers.
    swap('"git"!==e&&window.electronBridge?.subscribeToWorkerMessages?.(this.workerId','window.electronBridge?.subscribeToWorkerMessages?.(this.workerId');
    swap('async sendMessage(e){if("git"===e.workerId){null==this.directConnection','async sendMessage(e){if("git"===e.workerId&&!window.__ELECTRON_SHIM__){null==this.directConnection');
    swap('if("git"===this.workerId?!a?.connectGitWorker:!a?.sendWorkerMessageFromView)','if(!a?.sendWorkerMessageFromView)');
    // Bind the existing picker and download adapter before the renderer caches
    // the desktop services. Keep the renderer's file chips and commands intact.
    swap('(0,J.setAppServices)(await J.appHost.services)', '(0,J.setAppServices)(window.__OPENBLUE_NATIVE_COMPAT__(await J.appHost.services))');
    s=s.replace("urlConfig:this._initializeUrlConfig,data:n,retries:2,isStatsigEncodable:!0,priority:i","urlConfig:this._initializeUrlConfig,data:n,retries:0,isStatsigEncodable:!0,priority:i")
      .replace('enableLiveValuesAutoRefresh:!0,...!0===e&&!(0,L.l)()?{}:{disableStorage:!0,loggingEnabled:"disabled"}','enableLiveValuesAutoRefresh:!0,loggingEnabled:"disabled"')
      .replace('enqueue(e){if(!this._shouldLogEvent(e))return;', 'enqueue(e){if("disabled"===this._loggingEnabled||!this._shouldLogEvent(e))return;');
    swap('return e=new p(m),n=(t=(0,s.aE)','return e=new p(m??[window.__ELECTRON_SHIM__.initialRoute]),n=(t=(0,s.aE)');
    swap('{router:y,history:E}=v;return d[2]', '{router:y,history:E}=v;(0,a.useEffect)(()=>y.subscribe(state=>window.__ELECTRON_SHIM__.onMemoryNavigationChanged({action:state.historyAction,location:state.location})),[y]);return d[2]');
    swap('let M=t,L=x?.get("locale_source","IDE")','let M=true,L=x?.get("locale_source","IDE")');
    swap('let t={...nA,enableLiveValuesAutoRefresh:!0','let t={...nA,overrideAdapter:window.__ELECTRON_SHIM__.overrideAdapter,enableLiveValuesAutoRefresh:!0');
  }
  return Buffer.from(s);
}
const files = fromApk ? [] : asar.listPackage(input).map(k=>k.slice(1)).filter(k=>!asar.statFile(input,k).files);
mkdir(stage); mkdir(assets); mkdir(app);
if (fromApk && fs.existsSync(path.join(runtime,"skills.sha256"))) {
  if (!fs.existsSync(path.join(runtime,"skills")) || !fs.existsSync(path.join(runtime,"marketplace"))) {
    throw Error("Incomplete APK skill or marketplace payload");
  }
} else {
  if (fromApk) {
    process.env.CODEX_4096_SKILLS = path.join(dir,"components/skills");
    process.env.CODEX_4096_PLUGINS = path.join(dir,"components/openai-plugins");
  }
  stageSkills(runtime);
  stageMarketplace(runtime);
}
// A desktop OAuth application secret must never be redistributed inside a phone APK.
// Keep the optional MCP server and use the user's own supported authorization flow.
const githubMcp = path.join(runtime, "marketplace/plugins/github/.mcp.json");
const githubConfig = JSON.parse(fs.readFileSync(githubMcp, "utf8"));
if (githubConfig.mcpServers.github.oauth?.client_secret) {
  delete githubConfig.mcpServers.github.oauth;
  save(githubMcp, JSON.stringify(githubConfig, null, 2) + "\n");
}
for (const name of fs.readdirSync(path.join(runtime, "marketplace/plugins"))) {
  const mcp = path.join(runtime, "marketplace/plugins", name, ".mcp.json");
  if (!fs.existsSync(mcp)) continue;
  const content = JSON.parse(fs.readFileSync(mcp, "utf8"));
  for (const server of Object.values(content.mcpServers ?? {})) {
    const secret = server.oauth?.client_secret;
    if (secret && !/^(?:<[A-Z0-9_]+>|\$?\{[A-Z0-9_]+\})$/.test(secret)) {
      throw Error("Do not package OAuth secrets in " + name);
    }
  }
}
for(const key of files) {
  if(!/^(?:package\.json$|\.vite\/build\/|node_modules\/tslib\/|native-menu-locales\/)/.test(key)) continue;
  const data=read(key);
  save(path.join(app,key),key.endsWith(".js")?patch(key,data):data);
}
// Both freshly staged ASARs and trusted APK imports use the same pinned
// source checks. Never reapply the other Electron-only compatibility edits.
for (const file of mobileBootstraps) {
  const target = path.join(app, ".vite/build", file);
  const source = fs.readFileSync(target, "utf8");
  const result = patchMobileBootstrap(file, source);
  if (result !== source) save(target, result);
}
// The whole webview is indexed. Only bridge files are rebuilt when iterating.
const pack = path.join(runtime,"web.pack"), index = path.join(runtime,"web.index.json");
const stamp=path.join(dest,"web-input.sha256");
const buildKey=expected+"-"+digest(fs.readFileSync(fileURLToPath(import.meta.url)))+
  "-"+digest(fs.readFileSync(path.join(dir,"web-pack.mjs")));
if(fromApk) {
  // The renderer in a trusted APK is already patched. Upgrade its storage
  // once, without applying the desktop code patches a second time.
  upgradeWebPack(runtime);
} else if(!fs.existsSync(pack) || !fs.existsSync(index) || !fs.existsSync(stamp) ||
  fs.readFileSync(stamp,"utf8")!==buildKey || process.argv.includes("--repack")){
  function* rendererAssets(){
    for(const key of files) {
      if(!key.startsWith("webview/")||key==="webview/index.html")continue;
      let bytes=read(key);
      if(key.endsWith(".js") && (key.endsWith("182735.7f13786b92.js") || bytes.includes('encodingLevel="structuredClonable"')))bytes=patch(key,bytes);
      yield [key.slice(7),bytes];
    }
  }
  writeWebPack(runtime,rendererAssets());
  save(stamp,buildKey);
}
patchRenderer(runtime);
const view=path.join(app,"webview");
fs.rmSync(path.join(view,"assets"),{recursive:true,force:true});
mkdir(path.join(view,"assets"));
let html=read("webview/index.html").toString();
if(!fromApk) html=html.replace(/<meta\s+http-equiv="Content-Security-Policy"[^>]*>/,'')
 .replace('<!-- PROD_BASE_TAG_HERE -->','<base href="/" /><script src="/session.js"></script><script src="/boot-connection.js"></script><script defer src="/personal.js"></script><script defer src="/native-browser.js"></script><script type="module" src="/assets/preload.js"></script>')
 .replace('</head>','<link rel="stylesheet" href="/mobile.css"><script defer src="/mobile.js"></script><link rel="stylesheet" href="/identity.css"><script defer src="/identity.js"></script><link rel="stylesheet" href="/phone.css"><script defer src="/phone.js"></script></head>')
 .replace('<title>ChatGPT</title>','<title>codex go</title><link rel="icon" href="/codex-go.png">');
// Keep the original renderer root and the CSS layer order. Drop the bundled
// duplicate blossom loader. CodexLaunchMark renders the native motion once,
// from cold start through the first interactive frame.
html=html.replace(/--startup-logo-shimmer-base:[\s\S]*?(?=\n\s*html,\s*\n\s*body \{)/,"}\n")
  .replace(/\.startup-loader \{[\s\S]*?(?=<\/style>)/,"")
  .replace(/<div id="root">\s*<div class="startup-loader"[\s\S]*?<\/span>\s*<\/div>\s*<\/div>/,'<div id="root"></div>');
if (html.includes("startup-loader") || html.includes("openai-blossom") ||
    !html.includes('<div id="root"></div>') || !html.includes('src="/assets/preload.js"') ||
    !html.includes('src="/native-browser.js"')) throw new Error("Unexpected startup document");
save(path.join(view,'index.html'),html);
for(const name of ["src","vite.browser.config.ts","package.json"])copy(path.join(repo,name),path.join(stage,name));
for(const [name,target] of [["node_modules",path.resolve(process.env.CODEX_WEB_MODULES||path.join(repo,"node_modules"))],["scratch",path.join(runtime,"scratch")]]){
 const link=path.join(stage,name);
 if(!fs.existsSync(link))fs.symlinkSync(target,link,"dir");
}
execFileSync(process.execPath,[path.join(stage,"node_modules/vite/bin/vite.js"),"build","--config","vite.browser.config.ts","--sourcemap=false"],{cwd:stage,stdio:"inherit"});
copy(path.join(repo,"src/server"),path.join(runtime,"src/server"));
for(const name of ["session.js","boot-connection.js","mobile.css","mobile.js","personal.js","native-browser.js","identity.js","identity.css","phone.js","phone.css"]) {
 const from=path.join(dir,"android",name);
 save(path.join(view,name),fs.readFileSync(from));
}
copy(path.join(dir,"../app/src/main/res/drawable-nodpi/codex_go.png"),path.join(view,"codex-go.png"));
const webManifest=JSON.parse(fs.readFileSync(path.join(repo,"assets/manifest.json"),"utf8"));
save(path.join(view,"manifest.json"),JSON.stringify({...webManifest, name:"codex go", short_name:"codex go",
  icons:[{src:"/codex-go.png",sizes:"1024x1024",type:"image/png"}]}));
for(const name of ["boot.cjs","access.cjs","sqlite.cjs","pty.cjs"])copy(path.join(dir,"android",name),path.join(runtime,name));
save(path.join(runtime,"node_modules/@parcel/watcher/index.js"),"module.exports = require('../../../src/server/electron/parcel-watcher.ts');");
save(path.join(runtime,"node_modules/node-pty/index.js"),"module.exports = require('../../pty.cjs');");
save(path.join(runtime,"node_modules/electron/index.js"),"module.exports = require('../../src/server/electron/index.ts');");
save(path.join(runtime,"node_modules/better-sqlite3/index.js"),"module.exports = require('../../sqlite.cjs');");
if (!process.argv.includes("--dev")) {
  const out=path.join(assets,"desktop.zip");
  if (fs.existsSync(out))fs.unlinkSync(out);
  execFileSync("zip",["-qr","-n",".pack",out,"web.pack","web.index.json","skills","skills.sha256","marketplace","boot.cjs","access.cjs","sqlite.cjs","pty.cjs","scratch","src","node_modules","-x","src/server/*.map","src/server/*.d.ts","*/.DS_Store"],{cwd:runtime});
  const checksum=createHash("sha256");
  for await (const bytes of fs.createReadStream(out)) checksum.update(bytes);
  const hash=checksum.digest("hex");
  save(path.join(assets,"desktop.sha256"),hash+"\n");
  console.log("Verified mobile build payload",hash);
}
