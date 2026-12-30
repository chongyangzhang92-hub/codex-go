// SPDX-License-Identifier: Apache-2.0
import {test} from "node:test";
import assert from "node:assert/strict";
import {createHash} from "node:crypto";
import {spawnSync} from "node:child_process";
import {mkdtempSync, mkdirSync, readFileSync, rmSync, symlinkSync, writeFileSync} from "node:fs";
import {tmpdir} from "node:os";
import {join} from "node:path";
import {fileURLToPath} from "node:url";
import {gzipSync} from "node:zlib";
import {inventory, stageFile, target} from "./android-inputs.mjs";

function scratch(t) {
  const root = mkdtempSync(join(tmpdir(),"android input "));
  t.after(() => rmSync(root,{recursive:true,force:true}));
  return root;
}

test("1122 inventory separates compiled outputs from pinned native inputs", () => {
  const entries = Object.keys(inventory.runtime);
  assert.equal(entries.length,100);
  assert.equal(new Set(entries.map(target)).size,100);
  assert.equal(new Set([...entries,...inventory.builtAndBundled]).size,226);
  for (const digest of Object.values(inventory.runtime)) assert.match(digest,/^[a-f0-9]{64}$/);
  for (const leaf of ["libsol_kernel.so","libsol_t_exec.so","libsol_board_uci.so"]) {
    const name = "lib/arm64-v8a/" + leaf;
    assert(inventory.builtAndBundled.includes(name));
    assert.throws(() => target(name));
  }
  for (const name of ["lib/arm64-v8a/libsol_t_../../key.so","classes.dex","../file"]) assert.throws(() => target(name));
});

test("regular and gzip copies verify unpacked bytes, reject links, collisions and changes", async t => {
  const dir = scratch(t);
  const data = Buffer.from("python fixture");
  const expected = createHash("sha256").update(data).digest("hex");
  const out = join(dir,"out","library.tar");
  const plain = join(dir,"library.tar");
  writeFileSync(plain,data);
  writeFileSync(plain+".gz",gzipSync(data));
  await stageFile(plain+".gz",out,expected);
  assert.deepEqual(readFileSync(out),data);
  await assert.rejects(stageFile(plain,out,expected),/EEXIST/);
  symlinkSync(plain,plain+".link");
  await assert.rejects(stageFile(plain+".link",out+"1",expected),/regular file/);
  writeFileSync(plain,"corrupt");
  await assert.rejects(stageFile(plain,out+"2",expected),/SHA-256 mismatch/);
});

test("missing offline cache and invalid explicit inputs fail without fetching", t => {
  const dir = scratch(t);
  const file = join(dir,"broken.apk");
  writeFileSync(file,"not an apk");
  for (const mode of ["online","offline"]) {
    const bundle = join(dir,mode);
    mkdirSync(bundle);
    const script = fileURLToPath(new URL("android-inputs.mjs",import.meta.url));
    const result = spawnSync(process.execPath,[script,bundle,join(dir,"cache"),mode], {
      env:{PATH:dir,CODEX_GO_INPUT_APK:mode==="online" ? file : ""},encoding:"utf8",timeout:5000,
    });
    assert.equal(result.status,1);
    assert.match(result.stderr,mode==="online" ? /SHA-256 mismatch/ : /Offline cache unavailable/);
    assert.doesNotMatch(result.stderr,/curl|Could not verify input from/);
  }
});
