// Targeted patches for the pinned desktop runtime used inside the phone shell.
// Keep this separate from the web-pack edits so the mobile package can be
// reproduced and the exact source guard stays visible in tests.
import {createHash} from "node:crypto";

const titleFile = "early-bootstrap-815-e030c49be4b9c405.js";
const streamFile = "early-bootstrap-339-cb7e73ca5a71df7c.js";
const titleDigest = "7561062c072b0baafcdc59aabbc87e27e07d802a869bf689a752b6bd67ae829b";
const streamDigest = "2dd5cefc9452ffdce9b41e7e8463204b444202d7821b049b71dd6f3ac22783de";

// Accept exactly the pinned mobile source or its complete, byte-identical
// upgrade. Never mix a new bootstrap with a partially applied old patch.
function applyPinned(source, digest, edits) {
  const original = edits.reduce((s, [before, after]) => s.replace(after, () => before), source);
  if (createHash("sha256").update(original).digest("hex") !== digest)
    throw Error("Unexpected mobile bootstrap digest");
  const result = edits.reduce((s, [before, after]) => {
    if (s.split(before).length !== 2) throw Error("Unexpected mobile bootstrap marker");
    return s.replace(before, () => after);
  }, original);
  if (source !== original && source !== result) throw Error("Partial mobile bootstrap patch");
  return result;
}

/**
 * Defer automatic title generation until the first turn has been admitted.
 *
 * The stock startup path invokes onFirstTurnReady before executeTurnStart.
 * That callback sends a second Responses request for the title, which can
 * occupy the CLI's single local lane and delay the user's first observable
 * output. The callback remains intact and is still guarded by the original
 * error handling. Running it in finally preserves the title fallback even
 * when the first turn is rejected or fails.
 */
export function deferInitialTitle(source) {
  const before =
    's=b??h,null!=s?Promise.resolve().then(async()=>{await s({conversationId:et,cwd:en??null})}).catch(t=>{e.logger.warning("First turn ready callback failed",{safe:{},sensitive:{error:t}})}):t.runtimeSettings.onFirstTurnReady?.({conversationId:et,cwd:en??null,startParams:r});let m=E.flatMap';
  const after =
    's=b??h;try{let m=E.flatMap';
  const tail = 'A??u);return{status:"accepted",turnId:I.turn.id}}catch(e){';
  const deferredTail =
    'A??u);return{status:"accepted",turnId:I.turn.id}}finally{Promise.resolve().then(()=>null!=s?s({conversationId:et,cwd:en??null}):t.runtimeSettings.onFirstTurnReady?.({conversationId:et,cwd:en??null,startParams:r})).catch(t=>{e.logger.warning("First turn ready callback failed",{safe:{},sensitive:{error:t}})})}}catch(e){';
  return applyPinned(source, titleDigest, [[before, after], [tail, deferredTail]]);
}

// Coalesce only adjacent plain text notifications within the existing
// synchronous drain (normally at most 8ms/200 lines). No timer, stream reader
// or extra queue. The first delta of each run takes the original route.
export const burstProcessorSource = String.raw`function mobileProcessor(Processor, owner, options) {
  if (owner.options.transport.kind !== "stdio") return new Processor(options);
  let previous, pending, connection;
  function reset() {
    previous = pending = connection = undefined;
  }
  function flush() {
    const batch = pending, active = connection;
    reset();
    if (batch && active === owner.connection && owner.initialized)
      options.onMessage(batch.message, batch.bytes, batch.timing);
  }
  function nonempty(value) {
    return typeof value === "string" && value.length > 0;
  }
  function onMessage(message, bytes, timing) {
    const params = message?.params;
    if (!owner.initialized || !owner.connection ||
        message?.method !== "item/agentMessage/delta" || Object.keys(message).length !== 2 ||
        !nonempty(params?.delta) || !nonempty(params.itemId) || !nonempty(params.threadId) ||
        !nonempty(params.turnId) || Object.keys(params).length !== 4 ||
        !Number.isSafeInteger(bytes) || bytes <= 0 || bytes > 16384) {
      flush();
      return options.onMessage(message, bytes, timing);
    }
    if (connection !== owner.connection || previous?.threadId !== params.threadId ||
        previous.turnId !== params.turnId || previous.itemId !== params.itemId ||
        (pending && pending.bytes + bytes > 16384)) {
      flush();
      previous = params;
      connection = owner.connection;
      return options.onMessage(message, bytes, timing);
    }
    if (pending) {
      pending.message.params.delta += params.delta;
      pending.bytes += bytes;
    } else {
      pending = {message: {...message, params: {...params}}, bytes, timing};
    }
    return {routeKind: "notification", method: message.method};
  }
  return new class extends Processor {
    drainLineQueue(all) {
      flush();
      try { return super.drainLineQueue(all); }
      finally { flush(); }
    }
    reset() { reset(); return super.reset(); }
    setPaused(value) { if (value) flush(); return super.setPaused(value); }
  }({...options, onMessage});
}`;

export function patchMobileBootstrap(file, source) {
  const name = file.split("/").pop();
  if (name === titleFile) return deferInitialTitle(source);
  if (name !== streamFile) throw Error("Unknown mobile bootstrap " + name);
  return applyPinned(source, streamDigest, [[
    "this.incomingLineProcessor=new tP.d({logger:this.logger,decodePayload:rx,",
    "this.incomingLineProcessor=(" + burstProcessorSource + ")(tP.d,this,{logger:this.logger,decodePayload:rx,",
  ]]);
}

export const mobileBootstraps = [titleFile, streamFile];
