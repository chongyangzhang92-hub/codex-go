// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { closeSync, openSync, readFileSync, readSync } from "node:fs";
import { join } from "node:path";
import { brotliDecompressSync, gunzipSync } from "node:zlib";
import { compactTextSource, patchReplyAnimation } from "../renderer-patches.mjs";
const compactSettledText = Function("return (" + compactTextSource + ")")();

const stock = "d=t.isStreaming&&(t.animate??!0)&&!c;return s[3]!==d";
test("an unrelated renderer with a similar or ambiguous adaptive queue fails closed", () => {
  for (const input of ["", stock, stock + stock, stock.replace("!c", "!r"), "async " + stock]) {
    expect(() => patchReplyAnimation(input)).toThrow("Unexpected chat renderer");
  }
});

// The private renderer must never be committed as a text fixture.
const runtime = process.env.CODEX_WEB_TEST_RUNTIME;
test.skipIf(!runtime)("pinned chat applies both streaming stages, migrates the old patch and supports repacks", () => {
  const index = JSON.parse(readFileSync(join(runtime!, "web.index.json"), "utf8"));
  const [start, size, codec] = index["/assets/async/351889.b8484945cd.js"];
  const fd = openSync(join(runtime!, "web.pack"), "r");
  const bytes = Buffer.alloc(size);
  try { expect(readSync(fd, bytes, 0, size, start)).toBe(size) } finally { closeSync(fd) }
  const original = (codec === 2 ? brotliDecompressSync(bytes) : codec === 1 ? gunzipSync(bytes) : bytes).toString();
  const patched = patchReplyAnimation(original);
  expect(patchReplyAnimation(patched)).toBe(patched);
  expect(() => patchReplyAnimation(patched + " ")).toThrow();
  expect(() => patchReplyAnimation(original + stock)).toThrow();
  const expression = patched.match(/d=(t\.isStreaming[^;]+);return s\[3\]!==d/)![1];
  const queue = Function("t", "c", "globalThis", "return " + expression);
  const fade = patched.match(/adaptiveStreaming:d,animate:([^,]+),fadeSegmentDelayMs/)![1];
  const animateText = Function("t", "c", "d", "return " + fade);
  const both = patched.replace(/let u=e\$\?\.textByToken\.get\(n\),r=[\s\S]*?\)\(u,eI\):u,a=\(0,v\.Y\)/,
    () => "let r=e$?.textByToken.get(n),a=(0,v.Y)");
  expect(both).not.toBe(patched);
  expect(() => patchReplyAnimation(both)).toThrow();
  const queueOnly = both.replace(fade, "!c&&t.animate");
  const unmodified = queueOnly.replace("d=" + expression + ";return s[3]!==d", stock);
  expect(unmodified).not.toBe(queueOnly);
  expect(patchReplyAnimation(unmodified)).toBe(patched);
  expect(patchReplyAnimation(queueOnly)).toBe(patched);
  expect(() => patchReplyAnimation(unmodified.replace("adaptiveStreaming:d,animate:!c&&t.animate,",
    "adaptiveStreaming:d,animate:" + fade + ","))).toThrow();
  for (const kind of [undefined, "assistant-message", "user-message", "other"]) {
    for (const isStreaming of [false, true]) for (const animate of [undefined, false, true]) {
      for (const reduce of [false, true]) for (const pref of [false, true, undefined, "true"]) {
        const active = isStreaming && animate !== false && !reduce;
        const props = { isStreaming, animate, textStyle: kind ? {kind} : undefined };
        const queued = queue(props, reduce, {__mobileReplyAnimation:pref});
        expect(queued).toBe(active && (kind !== "assistant-message" || pref === true));
        const original = !reduce && animate;
        const value = animateText(props, reduce, queued);
        const assistantStream = kind === "assistant-message" && isStreaming;
        expect(value).toBe(assistantStream && !queued ? false : original);
        // The renderer interprets an absent animate prop as isStreaming.
        if (assistantStream) expect(value ?? isStreaming).toBe(queued);
      }
    }
  }
});

function textToken() {
  return {
    segmentKeys: [1,2,3,4,5,6],
    parts: [{kind: "text", segments: ["👩🏽‍💻","中"," A","\n","é","！"]}],
    startIndex: 35,
  };
}

test("only already animated plain text is joined, without changing the pending tail or its keys", () => {
  const token = textToken();
  const timeline = {settledKeys: new Set([1,2,3,4,6])};
  const joined = compactSettledText(token, timeline);
  expect(joined.segmentKeys).toEqual([1,5,6]);
  expect(joined.parts[0].segments).toEqual(["👩🏽‍💻中 A\n","é","！"]);
  expect(joined.startIndex).toBe(35);
  expect(token).toEqual(textToken());
  timeline.settledKeys.add(5);
  const done = compactSettledText(token, timeline);
  expect(done.parts[0].segments).toEqual([token.parts[0].segments.join("")]);
  expect(done.segmentKeys).toEqual([1]);
});

test("a selection freezes the existing fade boundary until released", () => {
  const before = Object.getOwnPropertyDescriptor(globalThis, "getSelection");
  let selecting = true;
  Object.defineProperty(globalThis, "getSelection", {configurable:true, value:() => ({isCollapsed:!selecting})});
  try {
    const token = textToken(), timeline = {settledKeys: new Set([1,2,3,4])};
    expect(compactSettledText(token,timeline)).toBe(token);
    selecting = false;
    const first = compactSettledText(token,timeline);
    expect(first.segmentKeys).toEqual([1,5,6]);
    selecting = true;
    timeline.settledKeys.add(5).add(6);
    expect(compactSettledText(token,timeline)).toEqual(first);
    selecting = false;
    expect(compactSettledText(token,timeline).segmentKeys).toEqual([1]);
  } finally {
    if (before) Object.defineProperty(globalThis, "getSelection", before);
    else Reflect.deleteProperty(globalThis, "getSelection");
  }
});

test("non-text decoration, gaps, unrelated timelines and short tokens cannot be folded", () => {
  const done = {settledKeys: new Set([1,2,3,4,5,6])};
  const token = textToken();
  for (const unchanged of [
    {...token,parts:[...token.parts,{kind:"link"}]},
    {...token,parts:[{...token.parts[0],kind:"code"}]},
    {...token,segmentKeys:[1,2,3]},
    {...token,segmentKeys:[1,2,3,7,5,6]},
    {...token,parts:[]},
  ]) expect(compactSettledText(unchanged,done)).toBe(unchanged);
  expect(compactSettledText(token,{})).toBe(token);
  expect(compactSettledText(undefined,done)).toBeUndefined();
});
