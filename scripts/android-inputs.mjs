// SPDX-License-Identifier: Apache-2.0
// Stage only verified inputs. Never consume application code, the kernel or the
// Termux dispatcher from a previous Android build.
import fs from "node:fs";
import {createHash} from "node:crypto";
import {join, basename, dirname, resolve} from "node:path";
import {fileURLToPath} from "node:url";
import {execFileSync} from "node:child_process";
import {pipeline} from "node:stream/promises";
import {createGunzip} from "node:zlib";
import {extract, unpackDesktop} from "../codex-mobile/desktop-input.mjs";

export const inventory = JSON.parse(fs.readFileSync(new URL("android-1122-inputs.json", import.meta.url)));
const desktop = "assets/codex-mobile/desktop.zip";
const archiveHash = "e82fe516b696bcba9e7652ff18bc6e68ba040170ed175ce400afed0e9879ad02";
const inputs = {...inventory.runtime, [desktop]:archiveHash};
const name = "Sol-Next-v0.3.9-build.1122-arm64.apk";
const apkHash = "bc562fd5b29468e2fa89e42285e37e156a924169b641c823bf0c82f869519d3d";

export function target(entry) {
  if (entry === desktop) return "desktop.zip";
  if (/^assets\/ppocr6\/(det\.onnx|rec\.onnx|ppocr_keys_v1\.txt)$/.test(entry)) return "ocr/" + basename(entry);
  if (entry === "assets/termux/python312_stdlib.tar") return "termux/" + entry;
  if (entry === "lib/arm64-v8a/libsol_agent_rt.so") return "rt/" + entry.slice(4);
  if (/^lib\/arm64-v8a\/libsol_(t|py)_[a-zA-Z0-9._+-]+\.so$/.test(entry) && basename(entry) !== "libsol_t_exec.so")
    return "termux/jni/" + entry.slice(4);
  throw Error("Unexpected external component " + entry);
}

async function verify(file, expected) {
  if (!fs.lstatSync(file).isFile()) throw Error("Not a regular file: " + file);
  const hash = createHash("sha256");
  for await (const bytes of fs.createReadStream(file)) hash.update(bytes);
  if (hash.digest("hex") !== expected) throw Error("SHA-256 mismatch: " + file);
}

// Verify the private copy that the builder will use, even on cache hits.
export async function stageFile(source, dest, hash) {
  fs.mkdirSync(dirname(dest), {recursive:true});
  if (!fs.lstatSync(source).isFile()) throw Error("Not a regular file: " + source);
  if (source.endsWith(".tar.gz")) {
    await pipeline(fs.createReadStream(source), createGunzip(), fs.createWriteStream(dest, {flags:"wx"}));
  } else {
    fs.copyFileSync(source, dest, fs.constants.COPYFILE_EXCL | fs.constants.COPYFILE_FICLONE);
  }
  await verify(dest, hash);
}

async function independent(bundle) {
  const dirs = {rt:process.env.SOL_AGENT_RT_DIR, ocr:process.env.SOL_OCR_DIR, termux:process.env.SOL_TERMUX_DIR};
  for (const [entry, hash] of Object.entries(inventory.runtime)) {
    const path = target(entry);
    const [key, ...tail] = path.split("/");
    if (!dirs[key]) throw Error("Missing " + key + " directory. See docs/BUILD-ANDROID.md");
    let source = join(dirs[key], ...tail);
    if (source.endsWith(".tar") && !fs.existsSync(source)) source += ".gz";
    await stageFile(source, join(bundle,path), hash);
  }
  console.log("Verified independent runtime inputs", Object.keys(inventory.runtime).length);
}

async function bootstrap(bundle, supplied) {
  const apk = supplied ? resolve(supplied) : join(bundle, "bootstrap.apk");
  if (supplied) {
    await verify(apk, apkHash);
  } else {
    let ready = false;
    for (const url of ["https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.9-build.1122/",
                       "https://dl.solnext.app/v0.3.9/"]) {
      try {
        execFileSync("curl", ["-qfsSL","--proto","=https","--proto-redir","=https","--max-filesize","599403280",
          "--connect-timeout","20","--max-time","1200","--retry","2","-o",apk,url+name], {stdio:"inherit"});
        await verify(apk, apkHash);
        ready = true;
        break;
      } catch { console.warn("Could not verify input from " + new URL(url).hostname); }
    }
    if (!ready) throw Error("No verified public runtime. See CODEX_GO_INPUT_APK in --help");
  }
  const incoming = join(bundle, "unpacked");
  extract(apk, incoming, Object.keys(inputs));
  for (const [entry, hash] of Object.entries(inputs)) {
    const file = join(incoming, entry);
    await verify(file, hash);
    const dest = join(bundle, target(entry));
    fs.mkdirSync(dirname(dest), {recursive:true});
    fs.renameSync(file, dest);
  }
  if (!supplied) fs.unlinkSync(apk);
}

async function prepare(bundle, cache, mode) {
  if (!fs.lstatSync(bundle).isDirectory() || fs.readdirSync(bundle).length) throw Error("Expected empty staging directory");
  if (mode === "components") return independent(bundle);
  if (!["online", "offline"].includes(mode)) throw Error("Unknown input mode");
  const supplied = process.env.CODEX_GO_INPUT_APK;
  let cached = false;
  if (!supplied) {
    try {
      for (const [entry, hash] of Object.entries(inputs)) {
        await stageFile(join(cache,hash),join(bundle,target(entry)),hash);
      }
      cached = true;
      console.log("Verified all cached inputs. No APK needed.");
    } catch (err) {
      if (mode === "offline") throw Error("Offline cache unavailable or corrupt. Run once online. " + err.message);
    }
  }
  if (!cached) {
    // Explicit files always take precedence and never fall back on validation failure.
    console.log("Preparing the verified runtime cache");
    await bootstrap(bundle,supplied);
    try {
      fs.mkdirSync(cache, {recursive:true,mode:0o700});
      const tmp = fs.mkdtempSync(join(cache,".incoming-"));
      try {
        for (const [entry, hash] of Object.entries(inputs)) {
          const file = join(tmp,hash);
          fs.copyFileSync(join(bundle,target(entry)),file,fs.constants.COPYFILE_FICLONE);
          fs.chmodSync(file,0o600);
          fs.renameSync(file,join(cache,hash));
        }
      } finally { fs.rmSync(tmp,{recursive:true,force:true}); }
    } catch (err) {
      console.warn("Verified inputs ready, but offline cache could not be saved:", err.message);
    }
  }
  unpackDesktop(join(bundle,target(desktop)), join(bundle,"runtime"));
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    if (process.argv.length !== 5) throw Error("Use scripts/build-public-android.sh");
    await prepare(...process.argv.slice(2));
  } catch (err) {
    console.error("Android input preparation failed:",err.message);
    process.exitCode = 1;
  }
}
