// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import {expect, test} from "bun:test";
import {Script} from "node:vm";
import {mobileDeviceThreadSelection, mobileModelListChanged, saveMobileModel} from "../renderer-patches.mjs";

// Exercise the isolated function as it is serialized into the pinned renderer.
const changed = new Script("(" + mobileModelListChanged + ")").runInNewContext();
const notification = {hostId:"local", params:{modelProvider:"gateway"}};

function fixture() {
  const queries = new Map<string, any>();
  const client = {getQueryCache:() => ({
    get:(hash:string) => queries.get(hash),
    findAll:({queryKey}:{queryKey:unknown[]}) =>
      [...queries.values()].filter(q => queryKey.every((part,i) => part === q.queryKey[i])),
  })};
  function add(key:unknown[], active=true) {
    const queryKey = ["models","list",...key];
    const original = {retry:3, queryFn:() => Promise.resolve()};
    const query = {
      queryKey, queryHash:JSON.stringify(queryKey), options:original,
      state:{fetchStatus:"idle"}, promise:undefined as Promise<void> | undefined,
      invalidated:0, reads:[] as unknown[], isActive:() => active, isStatic:() => false,
      invalidate() { this.invalidated++; },
      setOptions(options:typeof original) { this.options=options; },
      fetch(options:typeof original) {
        this.setOptions(options);
        this.reads.push(options);
        return this.promise=options.queryFn();
      },
    };
    queries.set(query.queryHash,query);
    return query;
  }
  return {client,add};
}

test("model/list/changed targets only this host's default and matching scoped lists", () => {
  const {client,add}=fixture();
  const current=add(["local","chatgpt",100]);
  const file=add(["local","no-auth",100,"sol_proxy","/home/solnext-models.json"]);
  const page=add(["local","apikey",12,"session",{modelProvider:"gateway"},"page"]);
  const inactive=add(["local","chatgpt",11],false);
  const other=add(["local","apikey",12,"session",{modelProvider:"other"},"page"]);
  const team=add(["local","team",{accountId:"team"}]);
  const remote=add(["remote","chatgpt",100]);
  changed(client,notification);
  for(const row of [current,file,page]) {
    expect(row.invalidated).toBe(1);
    expect(row.reads).toEqual([{...row.options,retry:false}]);
    expect(row.options.retry).toBe(3);
  }
  expect(inactive.invalidated).toBe(1);
  expect(inactive.reads).toHaveLength(0);
  for(const row of [other,team,remote]) expect(row.invalidated).toBe(0);
});

test("concurrent notifications wait for the first read and ignore replaced login state", async () => {
  const {client,add}=fixture();
  const key=["local","chatgpt",100];
  const former=add(key), current=add(["local","chatgpt",50]);
  for(const row of [former,current]) {
    row.state.fetchStatus="fetching";
    row.promise=Promise.resolve();
  }
  changed(client,notification);
  changed(client,notification);
  const replacement=add(key);
  expect(current.reads).toHaveLength(0);
  await Promise.resolve();
  expect(current.reads).toHaveLength(1);
  expect(former.invalidated).toBe(0);
  expect(replacement.invalidated).toBe(0);
});

test("invalid notifications never start reads and failed reads are not replayed", async () => {
  const {client,add}=fixture();
  const current=add(["local","apikey",100]);
  for (const invalid of [{}, {params:{}}, {...notification,hostId:""},
    {...notification,params:{modelProvider:"  "}}, {...notification,params:{modelProvider:7}}]) {
    changed(client,invalid);
  }
  expect(current.invalidated).toBe(0);
  current.options.queryFn=async () => {throw Error("denied")};
  changed(client,notification);
  current.state.fetchStatus="fetching";
  changed(client,notification);
  await Promise.resolve();
  expect(current.reads).toHaveLength(1);
  expect(current.options.retry).toBe(3);
});

test("manual local effort saves do not overwrite an identically named cloud model", async () => {
  const save = new Script("(" + saveMobileModel + ")").runInNewContext();
  const calls:unknown[] = [];
  const runtime = {
    sendRequest(method:string, body:unknown) { calls.push([method, body]); return {status:"ok"}; },
    setDefaultModelConfig(...args:unknown[]) { calls.push(args); return {status:"cloud"}; },
  };
  for (const model of ["gemma-4-e2b-it", "gemma-4-e4b-it"]) {
    const levels = ["none", "low", "medium", "high", "xhigh"];
    const row = {model, description:"Codex Go · On-device", supportedReasoningEfforts:levels.map(reasoningEffort => ({reasoningEffort}))};
    for (const value of levels) {
      const saved = await save(runtime, "local", [row], model, value, null);
      expect(saved.deviceEffortSaved).toBe(true);
      expect(calls.pop()).toEqual(["config/batchWrite", {
        edits:[{keyPath:"desktop.codexGoDeviceEffort." + model, value, mergeStrategy:"upsert"}],
        filePath:null, expectedVersion:null, reloadUserConfig:true,
      }]);
    }
    await expect(save(runtime, "local", [row], model, "max", null)).rejects.toThrow();
    expect(calls).toEqual([]);
    for (const [host, models] of [["local", [{...row, description:"Remote"}]], ["ssh", [row]]]) {
      expect(await save(runtime, host, models, model, "xhigh", "work")).toEqual({status:"cloud"});
      expect(calls.pop()).toEqual([model, "xhigh", "work"]);
    }
  }
});

test("a resumed thread follows only the current local artifact and its private effort", () => {
  const select = new Script("(" + mobileDeviceThreadSelection + ")").runInNewContext();
  const models = ["gemma-4-e2b-it", "gemma-4-e4b-it"];
  const levels = ["none", "low", "medium", "high", "xhigh"];
  const readNothing = () => { throw Error("unrelated selections must not read device state"); };
  for (const [i, model] of models.entries()) {
    const row = {model, description:"Codex Go · On-device", supportedReasoningEfforts:levels.map(reasoningEffort => ({reasoningEffort}))};
    const other = models[1-i]!;
    const choice = Object.freeze({model:other, reasoningEffort:"xhigh"});
    for (const old of [choice, {model:"cloud-model", reasoningEffort:"high"}]) {
      for (const saved of [...levels, undefined, "max", 4]) {
        const config = {model, model_reasoning_effort:"xhigh", desktop:{codexGoDeviceEffort:{[model]:saved,[other]:"xhigh"}}};
        const current = () => ({config, session:{model:other, deviceEffort:"xhigh"}});
        const expected = typeof saved === "string" && levels.includes(saved) ? saved : "none";
        expect(select("local", [row], old, current)).toEqual({model, reasoningEffort:expected});
        expect(select("local", [row], old, () => ({config, session:{model, deviceEffort:"medium"}})))
          .toEqual({model, reasoningEffort:"medium"});
      }
      // Ignore generic cloud defaults, even when the remote card has the same ID.
      expect(select("local", [row], old, () => ({config:{model,model_reasoning_effort:"high"}, session:{model,reasoningEffort:"high"}})))
        .toEqual({model, reasoningEffort:"none"});
    }
    expect(select("local", [row], {model, reasoningEffort:"low"}, readNothing)).toBeNull();
    for (const [host, catalog] of [["ssh",[row]], ["local",null], ["local",[]], ["local",[row,row]],
        ["local",[{...row, description:"cloud"}]], ["local",[{...row, model:"custom"}]]]) {
      expect(select(host, catalog, choice, readNothing)).toBeNull();
    }
  }
});
