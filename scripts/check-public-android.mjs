// SPDX-License-Identifier: Apache-2.0
// Local builds have independent signing keys. Official release checks stay separate.
import {execFileSync} from "node:child_process";
import {createHash} from "node:crypto";
import {readFileSync} from "node:fs";
import {join} from "node:path";
import {fileURLToPath} from "node:url";
import assert from "node:assert/strict";
import {inspectApk, mobileResources} from "./solnext-release-check.mjs";

const [tools, certificate, apk, reference] = process.argv.slice(2);
assert(reference && process.argv.length === 6, "Usage: check-public-android.mjs BUILD_TOOLS CERT.der APK PINNED_APK");
const root = fileURLToPath(new URL("../", import.meta.url));
const sha = bytes => createHash("sha256").update(bytes).digest("hex");
const read = (file, name) => execFileSync("unzip", ["-p", file, name], {maxBuffer: 64 << 20});
const entries = file => new Set(execFileSync("unzip", ["-Z1", file], {encoding: "utf8", maxBuffer: 16 << 20})
  .split(/\r?\n/).filter(name => /^(assets|lib)\//.test(name) && !name.endsWith("/")));

const report = execFileSync(join(tools, "apksigner"), ["verify", "--print-certs", apk], {encoding: "utf8"});
const signers = Array.from(report.matchAll(/^Signer #\d+ certificate SHA-256 digest: ([a-f0-9]{64})$/gmi), m => m[1].toLowerCase());
assert.deepEqual(signers, [sha(readFileSync(certificate))], "Expected exactly the local release certificate");
const {code, version} = await inspectApk(tools, "arm64", apk);
const expected = entries(reference);
const actual = entries(apk);
for (const name of expected) assert(actual.has(name), "Missing release component " + name);
const manifest = JSON.parse(read(apk, "assets/codex-go-source/manifest.json"));
const archive = read(apk, "assets/codex-go-source/source.tgz");
assert.equal(manifest.versionCode, code);
assert.equal(manifest.versionName, version);
assert.equal(manifest.bytes, archive.length);
assert.equal(manifest.sourceSha256, sha(archive));
assert.equal(read(apk, "assets/codex-go-source/source.sha256").toString().trim(), manifest.sourceSha256);
for (const name of ["rust/sol-server/src/model_proxy.rs", "codex-mobile/prepare.mjs", "scripts/build-public-android.sh"]) {
  const member = execFileSync("tar", ["-xOzf", "-", name], {input: archive, maxBuffer: 16 << 20});
  assert.equal(sha(member), sha(readFileSync(join(root, name))), "Source mismatch in " + name);
}
const {desktop, digest} = await mobileResources("arm64", apk);
console.log("Verified public ARM64 Release", version, "build", code, "with", expected.size, "required assets and libraries");
console.log("Local signer SHA-256", signers[0]);
console.log("Desktop SHA-256", desktop);
console.log("APK SHA-256", digest);
console.log("APK", apk);
