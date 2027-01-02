#!/usr/bin/env node
// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// Offline inspection only. Requires Node, Info-ZIP unzip and the source checker.
// No APK code runs. Compare the whole-file hash with the trusted release list.
import {execFileSync, spawn} from "node:child_process";
import {createHash} from "node:crypto";
import {once} from "node:events";
import {createReadStream, statSync} from "node:fs";
import {resolve} from "node:path";
import {fileURLToPath} from "node:url";

const commit = "ca3330cf1adbff537f9e28969c3708981d73b88f";
const version = "0.181.0-alpha.34";
const arm64 = {
  path: "lib/arm64-v8a/libsol_agent_rt.so", triple: "aarch64-unknown-linux-musl",
  type: 2, machine: 183, bytes: 317728672,
  sha256: "90c7e0b19e306abe608f05e006fa025b03641fc9dd7f7f7dd9ffe064e10c2151",
};
const x64 = {
  path: "lib/x86_64/libsol_agent_rt.so", triple: "x86_64-unknown-linux-musl",
  type: 3, machine: 62, bytes: 323127480,
  sha256: "edf7959c77c38d205e0e7c13740015bcc43c5109096aeaa99935c8782a50fe33",
};
const desktopPath = "assets/codex-mobile/desktop.zip";
const hashPath = "assets/codex-mobile/desktop.sha256";
const usage = "Usage: node scripts/solnext-verify-apk.mjs <arm64-or-universal.apk>";

// Ignore user unzip defaults that can change listing, extraction or CRC behavior.
const env = {...process.env};
for (const key of ["UNZIP", "UNZIPOPT", "ZIPINFO", "ZIPINFOOPT", "TAR_OPTIONS"]) delete env[key];

async function readMember(apk, name, limit, consume) {
  const child = spawn("unzip", ["-p", apk, name], {env, stdio: ["ignore", "pipe", "inherit"]});
  const closed = once(child, "close");
  let size = 0;
  try {
    for await (const chunk of child.stdout) {
      if (size + chunk.length > limit) throw new Error("Oversized APK entry " + name);
      consume(chunk, size);
      size += chunk.length;
    }
  } catch (error) {
    child.kill();
    await closed;
    throw error;
  }
  const [status] = await closed;
  if (status !== 0 || !size) throw new Error("Cannot read or verify APK entry " + name);
  return size;
}

function checkElf(header, target) {
  // The pinned AArch64 ELF is ET_EXEC. The x86_64 static PIE uses PT_DYNAMIC for relocations.
  if (header.length < 64 || header.toString("hex", 0, 7) !== "7f454c46020101" ||
      header.readUInt16LE(16) !== target.type || header.readUInt16LE(18) !== target.machine) {
    throw new Error("Unexpected ELF64 executable for " + target.triple);
  }
  const offset = Number(header.readBigUInt64LE(32));
  const stride = header.readUInt16LE(54);
  const count = header.readUInt16LE(56);
  if (!count || offset < 64 || stride !== 56 || offset + count * stride > header.length) {
    throw new Error("Invalid ELF program headers");
  }
  const types = Array.from({length: count}, (_, i) => header.readUInt32LE(offset + i * stride));
  if (!types.includes(1) || types.includes(3) || (target.type === 2 && types.includes(2))) {
    throw new Error("Unexpected ELF program headers for " + target.triple);
  }
}

async function checkCli(apk, target) {
  const markers = [commit, "version: " + version, target.triple];
  const offsets = new Map();
  const overlap = Math.max(...markers.map(s => s.length)) - 1;
  const header = Buffer.alloc(4096);
  let tail = Buffer.alloc(0);
  const digest = createHash("sha256");
  const size = await readMember(apk, target.path, target.bytes, (chunk, start) => {
    digest.update(chunk);
    if (start < header.length) chunk.copy(header, start);
    if (offsets.size === markers.length) return;
    const bytes = Buffer.concat([tail, chunk]);
    for (const marker of markers) {
      if (offsets.has(marker)) continue;
      const position = bytes.indexOf(marker);
      if (position >= 0) offsets.set(marker, start - tail.length + position);
    }
    tail = bytes.subarray(-overlap);
  });
  if (size !== target.bytes) throw new Error("Wrong CLI size for " + target.triple);
  checkElf(header.subarray(0, size), target);
  for (const marker of markers) {
    if (!offsets.has(marker)) throw new Error("Missing CLI marker " + marker);
  }
  const hash = digest.digest("hex");
  if (hash !== target.sha256) throw new Error("CLI binary differs from the pinned " + version + " " + target.triple);
  console.log("Verified Android CLI", commit, hash);
  console.log("Static ELF64 executable,", target.triple, size, "bytes");
  for (const marker of markers) console.log("CLI marker at byte", offsets.get(marker), marker);
}

// The desktop payload and CLI binary are imported separately from the Android
// assets. Compare the two files used by SolWebModelCatalog to the verified source.
async function checkModelAssets(apk) {
  const source = fileURLToPath(new URL("../codex-mobile/upstream/openai-codex-" + version + ".tar.gz", import.meta.url));
  for (const name of ["models.json", "prompt.md"]) {
    const upstream = execFileSync("tar", ["-xOzf", source, `codex-${commit}/codex-rs/models-manager/${name}`],
      {env, maxBuffer: 2 * 1024 * 1024});
    const digest = createHash("sha256");
    await readMember(apk, "assets/solnext-models/" + name, 2 * 1024 * 1024, chunk => digest.update(chunk));
    const actual = digest.digest("hex");
    if (actual !== createHash("sha256").update(upstream).digest("hex")) {
      throw new Error("Unexpected CLI model asset " + name);
    }
  }
  console.log("Verified CLI model assets", commit);
}

async function verify(apk) {
  if (!statSync(apk).isFile()) throw new Error("Expected a regular APK file");
  const checker = fileURLToPath(new URL("solnext-codex-source.sh", import.meta.url));
  execFileSync("bash", [checker, "--verify"], {env, stdio: "inherit"});

  const listing = execFileSync("unzip", ["-Z1", apk], {env, encoding: "utf8", maxBuffer: 16 * 1024 * 1024});
  const names = listing.replace(/\r?\n$/, "").split(/\r?\n/);
  const paths = new Set(names);
  if (paths.size !== names.length) throw new Error("APK contains duplicate paths");
  for (const path of ["AndroidManifest.xml", arm64.path, desktopPath, hashPath]) {
    if (!paths.has(path)) throw new Error("Missing APK entry " + path);
  }
  let expected = "";
  await readMember(apk, hashPath, 128, chunk => { expected += chunk.toString("utf8"); });
  expected = expected.trim();
  if (!/^[a-f0-9]{64}$/.test(expected)) throw new Error("Invalid desktop SHA-256 entry");

  await checkModelAssets(apk);
  await checkCli(apk, arm64);
  if (paths.has(x64.path)) await checkCli(apk, x64);
  const desktop = createHash("sha256");
  await readMember(apk, desktopPath, 1024 ** 3, chunk => desktop.update(chunk));
  if (desktop.digest("hex") !== expected) throw new Error("Invalid desktop payload hash");
  console.log("Verified desktop payload", expected);

  const digest = createHash("sha256");
  for await (const chunk of createReadStream(apk, {highWaterMark: 1024 ** 2})) digest.update(chunk);
  console.log("APK SHA-256", digest.digest("hex"));
}

try {
  if (process.argv.length !== 3) throw new Error(usage);
  if (["-h", "--help"].includes(process.argv[2])) console.log(usage);
  else await verify(resolve(process.argv[2]));
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
}
