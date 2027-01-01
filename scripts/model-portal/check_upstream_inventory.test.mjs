// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import { check, main, parseInventory } from './check_upstream_inventory.mjs'

const source = (...models) => ({
  object: 'list', data: models.map(id => typeof id === 'string' ? { id, object: 'model' } : id),
})
const kinds = report => report.issues.map(item => item.kind)
const cli = ['--upstream', '/one', '--upstream', '/two', '--open', '/open', '--paused', '/paused']
const routedCli = [...cli, '--routes', '/routes']
const route = (id, sources, options = {}) => ({ alias: 'go-' + id, id, kind: 'chat', enabled: true, sources, ...options })
function run(args = cli, changes = {}) {
  const files = {
    '/one': source('vendor/a', 'vendor/b'), '/two': source('vendor/c', 'vendor/a'),
    '/open': ['vendor/c', 'vendor/a'], '/paused': ['vendor/b'], ...changes,
  }
  const out = [], err = [], reads = []
  const code = main(args, {
    load(path) {
      reads.push(path)
      const body = files[path]
      if (body instanceof Error) throw body
      return parseInventory(typeof body === 'string' ? body : JSON.stringify(body))
    },
    log: { log: line => out.push(line), error: line => err.push(line) },
  })
  return { code, out, err, reads }
}

test('one complete snapshot, opaque IDs, exact matches, no required alias or implicit pause', () => {
  const ids = ['vendor/alpha:latest', 'other/alpha:latest', 'A-1.2_3@fast', '模型-v1', 'constructor', '__proto__']
  const docs = [source(...ids)]
  const original = JSON.stringify(docs)
  const report = check(docs, [...ids].reverse(), [])
  assert.deepEqual(report, {
    sources: 1, upstream: 6, open: 6, paused: 0, shared: 0, issues: [], notices: [],
  })
  assert.deepEqual(kinds(check(docs, [], ids)), [])
  assert.equal(JSON.stringify(docs), original)
})

test('shared IDs count once across sources and owner conflicts fail even if first owner is unknown', () => {
  const a = source('shared')
  const b = source({ id: 'shared', owned_by: 'vendor-a' })
  const c = source({ id: 'shared', owned_by: 'vendor-b' })
  const same = check([a, b, b], ['shared'], [])
  assert.equal(same.shared, 1)
  assert.equal(same.upstream, 1)
  assert.deepEqual(same.issues, [])
  assert.deepEqual(same.notices, [{
    kind: 'shared_id', count: 1, positions: ['upstream[0].data[0] / upstream[1].data[0]'],
  }])
  const conflict = check([a, b, c], ['shared'], [])
  assert.deepEqual(conflict.issues, [{
    kind: 'owner_conflict', count: 1, positions: ['upstream[1].data[0] / upstream[2].data[0]'],
  }])
})

test('missing coverage and retired open and paused entries are reported independently', () => {
  const report = check([source('live', 'new'), source('hold', 'again')], ['live', 'retired'], ['hold', 'obsolete'])
  assert.deepEqual(report.issues, [
    { kind: 'unlisted_upstream', count: 2, positions: ['upstream[0].data[1]', 'upstream[1].data[1]'] },
    { kind: 'open_missing_upstream', count: 1, positions: ['open[1]'] },
    { kind: 'paused_missing_upstream', count: 1, positions: ['paused[1]'] },
  ])
  assert.deepEqual(kinds(check([source('a'), source()], ['a'], [])), ['empty_upstream'])
})

test('local duplicates are conflicts even when another provider also serves that ID', () => {
  const report = check([source('x'), source('x', 'x')], ['x', 'x'], ['x', 'x'])
  assert.deepEqual(report.issues, [
    { kind: 'duplicate_id', count: 3, positions: [
      'upstream[1].data[0] / upstream[1].data[1]', 'open[0] / open[1]', 'paused[0] / paused[1]',
    ] },
    { kind: 'open_and_paused', count: 1, positions: ['open[0] / paused[0]'] },
  ])
})

test('case and Unicode collisions never count as an exact match', () => {
  for (const [a, b] of [['Org/Model', 'org/model'], ['model', 'ｍｏｄｅｌ'], ['café', 'cafe\u0301']]) {
    const report = check([source(a)], [b], [])
    assert.deepEqual(kinds(report), ['name_collision', 'unlisted_upstream', 'open_missing_upstream'])
    assert.ok(kinds(check([source(a, b)], [a, b], [])).includes('name_collision'))
  }
})

test('bad or partial provider responses and invalid list or ID values cannot pass', () => {
  for (const bad of [null, [], { data: {} }, { data: ['a'] }, { data: [null] },
    { ...source('a'), error: { message: 'rejected' } }, { ...source('a'), has_more: true },
    { ...source('a'), links: { next: 'page 2' } }, { ...source('a'), next_cursor: 'more' },
    { ...source('a'), pagination: { has_more: true } }]) {
    assert.throws(() => check([bad], ['a'], []))
  }
  assert.throws(() => check([], [], []), /bad_source_count/)
  assert.throws(() => check(Array(65).fill(source('a')), [], []), /bad_source_count/)
  assert.throws(() => check([source('a')], {}, []), /bad_list/)
  assert.throws(() => check([source('a')], [], undefined), /bad_list/)
  assert.throws(() => check([source('a')], Array(100_001), []), /too_many_entries/)
  for (const id of [null, 3, {}, ['a'], '', ' a', 'a ', 'a\nb', 'a\u0000b', 'a\u202eb', 'a\ufe0f', '\ud800', 'x'.repeat(513)]) {
    assert.throws(() => check([source({ id })], [], []), /bad_id/)
    assert.throws(() => check([source('a')], [id], []), /bad_id/)
    assert.throws(() => check([source('a')], [], [id]), /bad_id/)
  }
  assert.throws(() => check([source({ id: 'x', owned_by: {} })], ['x'], []), /bad_owner/)
})

test('incomplete first or last page with nested or camel-case pagination never passes', () => {
  for (const partial of [
    { pagination: { next_cursor: 'more' } }, { hasMore: true }, { nextPageToken: 'more' },
    { next_page_token: 'more' }, { pageInfo: { hasNextPage: true } }, { total: 2 },
    { meta: { pagination: { totalCount: '2' } } }, { pagination: { links: { next: 'more' } } },
    { offset: 1 }, { links: { prev: 'prior' } }, { pagination: { current_page: 2 } },
  ]) {
    assert.throws(() => check([{ ...source('a'), ...partial }], ['a'], []), /incomplete_snapshot/)
  }
  const full = { ...source('a'), total: '1', pagination: { hasMore: false, next_cursor: null, total_pages: 1 } }
  assert.deepEqual(kinds(check([full], ['a'], [])), [])
})

test('ordered fallback sources, public aliases and media kinds are checked separately', () => {
  const docs = [source('a', 'b', 'e'), source('a', 'c', 'd')]
  const routes = [
    route('a', [1, 0], { alias: 'go-assistant' }), route('a', [0], { alias: 'go-pro' }),
    route('b', [0], { kind: 'image' }), route('c', [1], { kind: 'video' }),
    route('d', [1], { kind: 'speech' }), route('e', [], { enabled: false }),
  ]
  const original = JSON.stringify(routes)
  const report = check(docs, ['a', 'b', 'c', 'd'], ['e'], routes)
  assert.deepEqual(report.issues, [])
  assert.deepEqual(report.routes, { chat: 2, image: 1, video: 1, speech: 1 })
  assert.equal(JSON.stringify(routes), original)
})

test('the source union cannot mask swapped account mappings or a broken fallback', () => {
  const docs = [source('a'), source('b')]
  const swapped = check(docs, ['a', 'b'], [], [route('a', [1]), route('b', [0])])
  assert.deepEqual(swapped.issues, [
    { kind: 'route_missing_model', count: 2, positions: [
      'routes[0].sources[0] / upstream[1]', 'routes[1].sources[0] / upstream[0]',
    ] },
    { kind: 'open_missing_route', count: 2, positions: ['open[0]', 'open[1]'] },
  ])
  for (const [sources, issue] of [
    [[0, 1], 'route_missing_model'], [[1, 0], 'route_missing_model'],
    [[0, 2], 'route_missing_source'], [[0, 0], 'route_duplicate_source'],
  ]) {
    const report = check(docs, ['a'], ['b'], [route('a', sources)])
    assert.deepEqual(kinds(report), [issue, 'open_missing_route'])
    assert.equal(report.routes.chat, 0)
  }
})

test('missing, disabled, unavailable or misclassified media cannot count as open', () => {
  const docs = [source('a', 'b')]
  for (const routes of [[route('a', [0])], [route('a', [0]), route('b', [0], { enabled: false, kind: 'image' })]]) {
    assert.deepEqual(kinds(check(docs, ['a', 'b'], [], routes)), ['open_missing_route'])
  }
  const extra = [route('a', [0]), route('b', [0], { kind: 'video' })]
  assert.deepEqual(kinds(check(docs, ['a'], ['b'], extra)), ['route_not_open'])
  for (const flags of [{ available: false }, { enabled: false }, { hidden: true }, { disabled: true }]) {
    const bad = source({ id: 'a', ...flags })
    assert.deepEqual(kinds(check([bad, source('a')], ['a'], [], [route('a', [0, 1])])),
      ['route_unavailable', 'open_missing_route'])
  }
  assert.deepEqual(kinds(check([source({ id: 'a', kind: 'speech' })], ['a'], [], [route('a', [0])])),
    ['route_kind_conflict', 'open_missing_route'])
})

test('one public alias per kind, strict route fields and explicit enablement', () => {
  const docs = [source('a', 'b')]
  for (const alias of ['go-a', 'GO-A', 'go-ａ']) {
    const routes = [route('a', [0]), route('b', [0], { alias })]
    assert.deepEqual(kinds(check(docs, ['a', 'b'], [], routes)), ['route_alias_conflict'])
  }
  const shared = [route('a', [0]), route('b', [0], { alias: 'go-a', kind: 'image' })]
  assert.deepEqual(kinds(check(docs, ['a', 'b'], [], shared)), [])
  for (const bad of [null, {}, 'a', [null], [{ id: 'a' }], ...[
    { alias: '' }, { alias: 'a\u034f' }, { id: '' }, { enabled: 'true' }, { enabled: 1 }, { kind: 'other' },
    { sources: [] }, { sources: ['0'] }, { sources: [-1] }, { sources: [0.1] }, { sources: 0 }, { extra: true },
  ].map(change => [route('a', [0], change)])]) {
    assert.throws(() => check(docs, ['a'], ['b'], bad), /bad_route|bad_list/)
  }
})

test('the offline parser rejects invalid UTF-8, trailing input and duplicate JSON fields', () => {
  for (const raw of ['{"data":[],"\\u0064ata":[]}', '{"data":[{"id":"x","\\u0069d" : "y"}]}']) {
    assert.throws(() => parseInventory(raw), /duplicate_field/)
  }
  for (const raw of [Buffer.from([255]), '[] {}', '', '{"private log fragment"']) {
    assert.throws(() => parseInventory(raw), /^Error: bad_json$/)
  }
  const fixture = { ...source('a', 'b'), meta: { text: '}: "id": {\\' } }
  assert.deepEqual(parseInventory(Buffer.from(JSON.stringify(fixture))), fixture)
})

test('CLI accepts repeated --upstream and single explicit lists, with bounded position-only output', () => {
  const ok = run()
  assert.equal(ok.code, 0)
  assert.deepEqual(ok.reads, ['/one', '/two', '/open', '/paused'])
  assert.deepEqual(ok.err, [])
  assert.match(ok.out[0], /^NOTE shared_id 1 /)
  assert.equal(ok.out.at(-1), 'PASS sources=2 upstream=3 open=2 paused=1 shared=1 inventory_only')
  const one = ['--upstream=/one', '--open=/open', '--paused=/paused']
  assert.equal(run(one, { '/open': ['vendor/a', 'vendor/b'], '/paused': [] }).code, 0)
  const drift = run(one, {
    '/one': source(...Array.from({ length: 90 }, (_, i) => 'model-' + i)), '/open': [], '/paused': [],
  })
  assert.equal(drift.code, 1)
  assert.match(drift.err.at(-1), /^unlisted_upstream 90 .*data\[7\], \.\.\.$/)
  assert.doesNotMatch(drift.err.join('\n'), /model-|data\[8\]/)
})

test('CLI optionally checks routed models and reports enabled alias counts by kind', () => {
  const routes = [route('vendor/a', [1, 0]), route('vendor/c', [1], { kind: 'speech' })]
  const result = run(routedCli, { '/routes': routes })
  assert.equal(result.code, 0)
  assert.deepEqual(result.reads, ['/one', '/two', '/open', '/paused', '/routes'])
  assert.match(result.out.at(-1), / routes chat=1 image=0 video=0 speech=1$/)
  assert.equal(run(routedCli, { '/routes': [routes[0]] }).code, 1)
  assert.equal(run(routedCli, { '/routes': null }).code, 2)
  assert.equal(run(routedCli, { '/routes': '[{"enabled":false,"enabled":true}]' }).code, 2)
})

test('CLI rejects missing, duplicate, unexpected, relative or non-local paths before loading', () => {
  for (const args of [[], cli.slice(0, -2), cli.slice(4), [...cli, '--open', '/other'],
    [...cli, '--paused', '/other'], [...cli, '--upstream', '/one'], [...cli, '--help'],
    [...cli, '--'], [...cli, '--typo'], [...cli, 'extra'], [...cli, '--upstream', 'https://example.invalid/models'],
    [...cli, '--upstream', 'relative'], ['--help', '--help'], [...routedCli, '--routes', '/other'],
    [...cli, '--routes', 'relative'], [...cli, '--routes', '/one'], [...cli, '--routes=']]) {
    const result = run(args)
    assert.equal(result.code, 2)
    assert.deepEqual(result.reads, [])
  }
  const help = run(['-h'])
  assert.equal(help.code, 0)
  assert.deepEqual(help.reads, [])
  assert.match(help.out[0], /^Usage:/)
})

test('neither logs nor returned diagnostics contain raw input, paths, owners, IDs or parser exceptions', () => {
  const sensitive = 'SYNTHETIC-CANARY'
  const a = source({ id: sensitive, owned_by: sensitive, metadata: sensitive })
  const b = source({ id: sensitive, owned_by: 'other' })
  const result = check([a, b], [], [])
  assert.doesNotMatch(JSON.stringify(result), /CANARY/)
  for (const attempt of [
    run(cli, { '/one': a, '/two': b }), run(cli, { '/one': '{"data":[' + sensitive }),
    run(cli, { '/paused': new Error(sensitive) }), run(cli, { '/open': [sensitive + '\n'] }),
    run([...cli, '--' + sensitive]), run([...cli, '--upstream', '/' + sensitive]),
    run(routedCli, { '/routes': [route(sensitive, [0], { alias: sensitive })] }),
    run(routedCli, { '/routes': [route('vendor/a', [0], { [sensitive]: sensitive })] }),
    run(routedCli, { '/routes': [route('vendor/a', [sensitive])] }),
    run(routedCli, { '/routes': '[{"id":"' + sensitive }),
    run(routedCli, { '/one': { ...a, nextPageToken: sensitive } }),
    run(cli, { '/one': source(sensitive), '/two': source(sensitive), '/open': [sensitive], '/paused': [] }),
  ]) {
    assert.doesNotMatch(JSON.stringify([attempt.out, attempt.err]), /CANARY/)
  }
  const errors = []
  const ownFile = fileURLToPath(import.meta.url)
  assert.equal(main(['--upstream', ownFile, '--open', '/' + sensitive, '--paused', '/none'], {
    log: { error: line => errors.push(line) },
  }), 2)
  assert.deepEqual(errors, ['FAIL upstream inventory bad_json'])
})
