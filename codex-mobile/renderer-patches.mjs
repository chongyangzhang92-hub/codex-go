// Apply only to the user's pinned desktop version. The same function handles
// the original archive and rebuilding a previously produced private APK.
import fs from "node:fs";
import path from "node:path";
import zlib from "node:zlib";
import {createHash} from "node:crypto";
import {checkWebIndex} from "./web-pack.mjs";

// Both previous choices use the same local composer. Do not dispatch a mode
// change on upgrade: it navigates, can replace drafts and writes the user's
// conversation detail preference. Keep normal project selection and formatting.
const homePrompt = [
  'id:"home.hero.noProjectWhatShouldWeBuild",defaultMessage:"What should we build?"',
  'id:/*mobile-home*/"home.hero.workModeWhatShouldWeWorkOn",defaultMessage:"What should we work on?"',
];
const homeKey = "home.hero.workModeWhatShouldWeWorkOn";
const homeCopy = "自然语言对话，Codex 自主判断调用 CLI 或虚拟屏执行任务";
// Serialize into the pinned hero. Its actual child is either a string, a
// FormattedMessage (work mode has no logo), or the live project selector.
export function mobileHomeChildren(jsx, logo, heading, title, locale) {
  if (!/^zh(?:[-_]|$)/i.test(locale || "") || /^zh[-_](?:Hant|TW|HK|MO)(?:[-_]|$)/i.test(locale))
    return [logo, heading];
  const copy = "自然语言对话，Codex 自主判断调用 CLI 或虚拟屏执行任务";
  // Never inspect a project name or descend into nested interactive children.
  const text = Array.isArray(title) && title.every(x => typeof x === "string") ? title.join("") : title;
  if (text !== copy && text !== "我们要做什么？" && text?.props?.id !== "home.hero.workModeWhatShouldWeWorkOn")
    return [logo, heading];
  const split = copy.indexOf("，") + 1;
  const guide = jsx("h1", {
    "data-solnext-home-guide": "",
    children: [
      jsx("span", {children: copy.slice(0, split)}, "intro"),
      jsx("span", {children: copy.slice(split)}, "detail"),
    ],
  }, "home-guide");
  return [logo, guide];
}

const desktopHero = "variants:tB,children:[n,i]},w)";
// Pass r (the rendered title), not j (which can refer to a different project
// while switching). Replace only the old injected function on APK rebuilds.
const phoneHero = `variants:tB,children:(${mobileHomeChildren.toString()})(o.jsx,n,i,r,x.locale)},w)`;
export function upgradeHomeHero(source) {
  if (source.includes(desktopHero) || source.includes(phoneHero)) return source;
  const start = source.indexOf("variants:tB,children:(function mobileHomeChildren(");
  const tail = ")(o.jsx,n,i,j,x.locale)},w)";
  const end = source.indexOf(tail, start);
  if (start < 0 || end < start || end - start > 1200 ||
      !source.slice(start,end).includes('"data-solnext-home-guide"')) throw Error("Incompatible mobile home hero");
  return source.slice(0,start) + desktopHero + source.slice(end + tail.length);
}

// Keep the user's animation preference in both stages of the pinned renderer.
// Skipping only the adaptive queue leaves animate undefined. The Markdown
// component then defaults it to isStreaming and builds a fade span for each
// text segment, forcing layout of thousands of nodes while the user types.
const chatAsset = "351889.b8484945cd.js";
const chatDigest = "fcd948e01cc224932942a53489efa8213a56db7c21ee98b67c731b6b19307eef";
const chatOriginal = "d=t.isStreaming&&(t.animate??!0)&&!c;return s[3]!==d";
const chatMobile = chatOriginal.replace(";return",
  '&&(t.textStyle?.kind!=="assistant-message"||globalThis.__mobileReplyAnimation===true);return');

const fadeOriginal = "adaptiveStreaming:d,animate:!c&&t.animate,fadeSegmentDelayMs";
const fadeMobile = fadeOriginal.replace("!c&&t.animate",
  '!d&&t.isStreaming&&t.textStyle?.kind==="assistant-message"?!1:!c&&t.animate');

// Serialize into this exact pinned assistant renderer. The timeline and its
// range metadata live only for this message. No conversation text is retained.
// Only contiguous plain text whose own animationend has fired may be joined.
// Inline decorations, links, code and every pending fade remain independent.
// Node and Bun format Function.toString() differently. Use one literal for
// reproducible packaging and byte-for-byte checks when rebuilding an APK.
export const compactTextSource = String.raw`function compactSettledText(entry, timeline) {
  const part = entry?.parts?.[0], keys = entry?.segmentKeys;
  if (!keys || keys.length < 4 || entry.parts?.length !== 1 ||
      part?.kind !== "text" || part.segments?.length !== keys.length || !timeline?.settledKeys) return entry;
  const values = part.segments;
  let end = 0;
  while (end < keys.length && typeof values[end] === "string" && timeline.settledKeys.has(keys[end])) end++;
  if (end < 4) return entry;
  const ranges = timeline.phoneTextRanges ??= new Map();
  // Retain the same prefix node while a user extends a selection. Unsettled
  // segments always keep their own key and their original animation.
  const old = ranges.get(keys[0]);
  if (!old || old.size !== end || old.last !== keys[end - 1]) {
    if (globalThis.getSelection?.()?.isCollapsed === false) {
      if (!old || old.size > end || old.last !== keys[old.size - 1]) return entry;
      end = old.size;
    } else {
      ranges.set(keys[0], {size:end, last:keys[end - 1]});
    }
  }
  const segments = [values.slice(0, end).join(""), ...values.slice(end)];
  const segmentKeys = [keys[0], ...keys.slice(end)];
  return {...entry, parts:[{...part, segments}], segmentKeys};
}`;

const textOriginal = "let r=e$?.textByToken.get(n),a=(0,v.Y)";
const textMobile = 'let u=e$?.textByToken.get(n),r=ef?.kind==="assistant-message"&&eb&&ey&&K&&eC===0?('
  + compactTextSource + ')(u,eI):u,a=(0,v.Y)';

export function patchReplyAnimation(source) {
  // Applying the patch twice must be safe. A new build or a second match
  // must never be interpreted as the pinned conversation renderer.
  // Desktop, previous mobile (queue only), or current mobile (all three edits).
  if (source.includes(fadeMobile) !== source.includes(textMobile) ||
      (source.includes(fadeMobile) && !source.includes(chatMobile)))
    throw Error("Unexpected chat renderer " + chatAsset);
  const original = source.replace(chatMobile, chatOriginal).replace(fadeMobile, fadeOriginal)
    .replace(textMobile, () => textOriginal);
  if (original.split(chatOriginal).length !== 2 || original.split(fadeOriginal).length !== 2 ||
      original.split(textOriginal).length !== 2 ||
      createHash("sha256").update(original).digest("hex") !== chatDigest)
    throw Error("Unexpected chat renderer " + chatAsset);
  return original.replace(chatOriginal, chatMobile).replace(fadeOriginal, fadeMobile)
    .replace(textOriginal, () => textMobile);
}

// Skip the one mount-only batch in AppPrefetchImpl. Keep the same hook
// position, staged capability/data checks and each component's own lazy
// import. No idle timer should bring the entire batch back during a turn.
const demandAssets = new Map([
  ["815047.009dfb95bb.js", {
    digest: "36f0d91e67f55ef6f5270bad68c4a11cd9d95c9e9ec8cf13021e1de6acd5fc28",
    before: "(0,s.useEffect)(ec,D)",
    after: "(0,s.useEffect)(()=>{},D)",
  }],
  // B8ii's prepare and play exports both call the existing cached audio
  // factory. Only remove the import-time warmup, leaving resume, decode,
  // cancellation, retry and idle suspension in their original paths.
  ["4317.02e560f7a7.js", {
    digest: "9dbf1a91358be355d3986b22cd722ab0b5276f4d82114bf584f5cb2923117657",
    before: '"u">typeof window&&window.setTimeout(()=>{try{u()}catch{}},0)},P8HG',
    after: "/*mobile-lazy-cues*/},P8HG",
  }],
]);

export function patchOnDemand(file, source) {
  const rule = demandAssets.get(file);
  if (!rule) throw Error("Unknown on-demand renderer " + file);
  const {digest, before, after} = rule;
  const original = source.replace(after, () => before);
  if (original.split(before).length !== 2 ||
      createHash("sha256").update(original).digest("hex") !== digest)
    throw Error("Unexpected on-demand renderer " + file);
  return original.replace(before, () => after);
}

const patches = new Map([
  ...Array.from(demandAssets.keys(), file => [file, []]),
  [chatAsset, []],
  // Also covers the standalone work-mode headline and compact new-chat
  // templates. Only this literal in the pinned simplified Chinese catalog.
  ["1561.0f4c0bdc0f.js", [
    [`"${homeKey}":"我们要做什么？"`,`"${homeKey}":"${homeCopy}"`],
  ]],
  ["499225.6d2e47bea2.js", [
    // A plain heading in the original title slot. The existing New Chat action
    // directly below remains the sole entry, without an inert dropdown button.
    ['(0,r.jsx)(ht,{codexAvailable:E,navigationHeading:I,disabled:N,mode:T,workModeAccess:M,onNewChat:a,onModeSelect:s})',
     '(0,r.jsx)("span",{"data-solnext-title":"",role:"heading","aria-level":1,children:"codex go"})'],
    // Offer both families of destinations. Leave each feature's account,
    // capability, local host, plug-in and availability checks in place.
    ['E=T||"chatgpt"===a,N=(0,n_.Zj)(!!E&&!!j.isCapable&&a1.N)',
     'E=!0,N=(0,n_.Zj)(!!E&&!!j.isCapable&&a1.N)'],
    ['R=T||"codex"===a,O=(0,n_.Zj)(!!j.isCapable&&(0,rM.g)())',
     'R=!0,O=(0,n_.Zj)(!!j.isCapable&&(0,rM.g)())'],
    ['[iq.Ke["code-review"].destinationId]:"codex"===e(tB.l)&&e(aD.Tm)',
     '[iq.Ke["code-review"].destinationId]:e(aD.Tm)'],
  ]],
  ["437740.3f6b842a62.js", [homePrompt]],
  ["596785.beac9065c9.js", [homePrompt]],
  ["634175.4437e0034c.js", [
    homePrompt,
    [desktopHero,phoneHero],
    ['id:"home.hero.whatShouldWeBuildInSelectedProject",defaultMessage:"What should we build in <projectSelect>{projectName}?</projectSelect>"',
     'id:/*mobile-project*/"home.hero.whatShouldWeWorkOnInProject",defaultMessage:"What should we work on in <projectSelect>{projectName}?</projectSelect>"'],
  ]],
  // Remove the Dot notification row from the actual settings tree and search
  // index in every locale. Leave other notification controls and hooks intact.
  ["906413.d516cc1a4f.js", [
    ["children:[R,Z,et,eo,ef,ep,eg]", "children:[R,Z,et,eo,ep,eg]"],
  ]],
  ["327607.eb8f3adafc.js", [
    ['{defaultMessage:"Show alerts when your dot sends you a message",id:"notifications.dot.description"},{defaultMessage:"Enable dot notifications",id:"notifications.dot.label"},',
      '/*mobile-notification-index*/'],
  ]],
  ["405910.89912dbb76.js", [
    ['id:"settings-search",className:"min-w-0 flex-1",inputRef:h,autoFocus:!0',
      'id:"settings-search",className:"min-w-0 flex-1",inputRef:h,autoFocus:!1'],
  ]],
  // Settings -> Configuration calls openWorkspaceFile directly. The older
  // open-config-toml IPC is used only from the startup recovery screen.
  ["182735.7f13786b92.js", [
    ["openWorkspaceFile:function(e){let t=e.openedAtMs??Date.now()",
     "openWorkspaceFile:function(e){if(globalThis.__mobileOpenConfig?.(e))return;let t=e.openedAtMs??Date.now()"],
  ]],
  // Localize the UI template *before* interpolating names, messages, file paths,
  // MCP data or other user values. Never rewrite IDs or rendered user text.
  ["299366.cf79ea855a.js", [
    ["let p=String(h),w=i&&Object.prototype.hasOwnProperty.call(i,p)&&i[p];if(Array.isArray(w)",
      "let p=String(h),w=i&&Object.prototype.hasOwnProperty.call(i,p)&&i[p];if(globalThis.__mobileLabel){w=globalThis.__mobileLabel(w,p);m=globalThis.__mobileLabel(m,p)}if(Array.isArray(w)"],
  ]],
  ["906498.9a5baab08f.js", [
    ["var w=String(v),x=d&&Object.prototype.hasOwnProperty.call(d,w)&&d[w];if(Array.isArray(x)",
      "var w=String(v),x=d&&Object.prototype.hasOwnProperty.call(d,w)&&d[w];if(globalThis.__mobileLabel){x=globalThis.__mobileLabel(x,w);b=globalThis.__mobileLabel(b,w)}if(Array.isArray(x)"],
  ]],
]);

export function patchRenderer(runtime) {
  const pack=path.join(runtime,"web.pack"),index=path.join(runtime,"web.index.json");
  const ix=JSON.parse(fs.readFileSync(index,"utf8"));
  const data=fs.readFileSync(pack);
  const entries=checkWebIndex(ix,data.length);
  const changed=new Map();
  for(const [file,rules] of patches) {
    const [start,length,codec]=ix["/assets/async/"+file]||[];
    if(!Number.isInteger(start))throw Error("Missing phone renderer input "+file);
    const block=data.subarray(start,start+length);
    let source=(codec===2?zlib.brotliDecompressSync(block):codec===1?zlib.gunzipSync(block):block).toString();
    const original = source;
    if (demandAssets.has(file)) source = patchOnDemand(file, source);
    if (file === chatAsset) source = patchReplyAnimation(source);
    if (file === "634175.4437e0034c.js") source = upgradeHomeHero(source);
    if (file === "499225.6d2e47bea2.js") source = source.replace(
      '"data-solnext-title":"",role:"heading","aria-level":1,children:"solnext"',
      '"data-solnext-title":"",role:"heading","aria-level":1,children:"codex go"');
    for(const [from,to] of rules){
      if(source.includes(to))continue;
      if(source.split(from).length!==2)throw Error("Incompatible renderer "+file);
      source=source.replace(from,()=>to);
    }
    if (source !== original) changed.set(start,zlib.brotliCompressSync(Buffer.from(source),{
      params:{[zlib.constants.BROTLI_PARAM_QUALITY]:6},
    }));
  }
  if(!changed.size)return;
  const ranges=new Map(entries.map(([,r])=>[r[0],r]));
  const next=new Map();
  const fd=fs.openSync(pack+".mobile","w");
  let offset=0;
  try{
    for(const [start,size,codec] of [...ranges.values()].sort((a,b)=>a[0]-b[0])){
      const updated=changed.get(start);
      const bytes=updated||data.subarray(start,start+size);
      fs.writeFileSync(fd,bytes);
      next.set(start,[offset,bytes.length,updated?2:codec]);
      offset+=bytes.length;
    }
    for (const [name,[start]] of entries)ix[name]=next.get(start);
    checkWebIndex(ix,fs.fstatSync(fd).size);
    fs.writeFileSync(index+".mobile",JSON.stringify(ix));
    fs.renameSync(pack+".mobile",pack);
    fs.renameSync(index+".mobile",index);
  }finally{fs.closeSync(fd);fs.rmSync(pack+".mobile",{force:true});fs.rmSync(index+".mobile",{force:true})}
  console.log("Patched",changed.size,"renderer resources with all",entries.length,"paths retained");
}
