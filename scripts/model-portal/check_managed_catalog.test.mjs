// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict'
import test from 'node:test'
import { check, main, parseCatalog, readSnapshot, snapshotSql } from './check_managed_catalog.mjs'

const flash = 'go-flash-1214'
function fixture() {
  const catalog = ['go-assistant', 'go-astra', 'go-glm', 'go-hold'].map(id => ({
    id, display_name: id, available: id !== 'go-hold', recommended: false,
    input_usd_per_million: '0.123456', output_usd_per_million: '0.3', cached_usd_per_million: '0.05',
  }))
  const routes = [flash, 'go-astra', 'go-glm']
  const live = {
    group_id: '21',
    allow: { enabled: true, models: [...routes].reverse() }, channels: 1, valid_channel: true, routes,
    prices: routes.map(id => ({
      models: [id], mode: 'token', input: '0.000000123456', output: '0.0000003', cached: '0.00000005',
    })),
  }
  return { catalog, live, issues: () => check(catalog, live)[1] }
}

test('only active offers are required, including the assistant alias', () => {
  const { catalog, live } = fixture()
  assert.deepEqual(check(catalog, live), [3, []])
  catalog[0].available = false
  assert.throws(() => check(catalog, live), /missing_assistant/)
})

test('a Flash-only allowlist fails even when routes and prices are complete', () => {
  const { live, issues } = fixture()
  live.allow.models = [flash]
  assert.deepEqual(issues(), ['allowlist missing 2 go-astra, go-glm'])
})

test('reject disabled, duplicate and missing allowlists', () => {
  const { live, issues } = fixture()
  live.allow.enabled = false
  assert.throws(issues, /bad_allowlist/)
  live.allow = { enabled: true, models: [flash, flash] }
  assert.throws(issues, /bad_allowlist/)
  live.allow = null
  assert.throws(issues, /missing_group_or_channel/)
})

test('route and price coverage are independent', () => {
  const { live, issues } = fixture()
  live.routes.splice(1, 1)
  live.prices.pop()
  assert.deepEqual(issues(), ['route missing 1 go-astra', 'pricing missing 1 go-glm'])
})

test('unexpected models are counted without disclosing their names', () => {
  const { live, issues } = fixture()
  live.allow.models.push('non-catalog-hidden')
  live.routes.push('go-old')
  assert.deepEqual(issues(), ['allowlist unexpected 1', 'route unexpected 1'])
})

test('all three prices are compared exactly, even past decimal precision limits', () => {
  for (const field of ['input', 'output', 'cached']) {
    const { live, issues } = fixture()
    live.prices[0][field] += '0'.repeat(35)
    assert.deepEqual(issues(), [])
    live.prices[0][field] += '1'
    assert.deepEqual(issues(), ['rate mismatch ' + flash + ' ' + field])
  }
})

test('per-million scaling covers integer and fractional extremes without floating point', () => {
  const { catalog, live, issues } = fixture()
  for (const [quote, price] of [
    ['0.000000000001', '0.000000000000000001'], ['1', '0.000001000'],
    ['1000000.0', '1'], ['999999999.123456789012', '999.999999123456789012'],
  ]) {
    catalog[0].input_usd_per_million = quote
    live.prices[0].input = price
    assert.deepEqual(issues(), [])
  }
  catalog[0].input_usd_per_million = '0'
  live.prices[0].input = '0.0'
  assert.deepEqual(issues(), ['rate mismatch ' + flash + ' input'])
})

test('cache requires either two matching rates or two absent rates', () => {
  const { catalog, live, issues } = fixture()
  delete catalog[1].cached_usd_per_million
  assert.deepEqual(issues(), ['unquoted cache rate go-astra'])
  live.prices[1].cached = null
  assert.deepEqual(issues(), [])
  catalog[1].cached_usd_per_million = '0'
  assert.throws(issues, /bad_price/)
  live.prices[1].cached = '0'
  assert.deepEqual(issues(), [])
})

test('multiple, inactive and invalid channels fail closed', () => {
  for (const change of [{ channels: 0 }, { channels: 2 }, { valid_channel: false }]) {
    const { live, issues } = fixture()
    Object.assign(live, change)
    assert.throws(issues, /missing_group_or_channel/)
  }
})

test('duplicate, shared and non-token price rows fail closed', () => {
  const { live, issues } = fixture()
  live.prices.push(live.prices[0])
  assert.throws(issues, /ambiguous_price/)
  live.prices.pop()
  live.prices[0].mode = 'request'
  assert.throws(issues, /ambiguous_price/)
  live.prices[0].mode = 'token'
  live.prices[0].models.push('go-other')
  assert.throws(issues, /ambiguous_price/)
})

test('inactive offers are validated and only one active offer may be recommended', () => {
  const { catalog, issues } = fixture()
  catalog[0].recommended = catalog[1].recommended = true
  assert.throws(issues, /bad_catalog_entry/)
  catalog[0].recommended = false
  catalog.at(-1).recommended = true
  assert.throws(issues, /bad_offer_flags/)
  catalog.at(-1).recommended = false
  catalog.at(-1).display_name = 'Bad title '
  assert.throws(issues, /bad_display_name/)
})

test('catalogue shape, quote limits and duplicate aliases match the Rust reader', () => {
  for (const change of [
    { id: flash }, { extra: 1 }, { id: 'go-X' }, { id: 'go-assistant' }, { display_name: '' },
    { recommended: 1 }, { official_input_usd_per_million: '0.5' }, { output_usd_per_million: '01' },
    { cached_usd_per_million: '0.1234567890123' }, { input_usd_per_million: '1e2' },
    { input_usd_per_million: 1 }, { id: ['go-astra'] }, { output_usd_per_million: '1000000000' },
  ]) {
    const { catalog, issues } = fixture()
    Object.assign(catalog[1], change)
    assert.throws(issues)
  }
  const { catalog, issues } = fixture()
  delete catalog[0].recommended
  assert.throws(issues, /bad_catalog_fields/)
})

test('duplicate JSON keys are rejected even if escaped, with per-object scope', () => {
  for (const input of ['{"id":"go-x","id":"go-y"}', '[{"id":0,"\\u0069d" :1}]']) {
    assert.throws(() => parseCatalog(input), /duplicate_field/)
  }
  const rows = [{ id: 'a "key": { }' }, { id: 'b' }]
  assert.deepEqual(parseCatalog(JSON.stringify(rows)), rows)
})

test('group is a positive signed 64-bit integer without rounding or SQL syntax', () => {
  for (const value of [0, -1, true, 1.1, '2;select', '1e3', 2 ** 63, 9223372036854775808n]) {
    assert.throws(() => snapshotSql(value), /bad_group_id/)
  }
  assert.match(snapshotSql('9223372036854775807'), /WHERE id = 9223372036854775807 AND/)
})

test('psql receives one bounded, read-only, non-interactive snapshot on stdin', () => {
  const { live } = fixture()
  const snapshot = readSnapshot(21, (command, args, options) => {
    assert.equal(command, 'psql')
    assert.deepEqual(args, ['-XqAtw', '-v', 'ON_ERROR_STOP=1', '-f', '-'])
    assert.equal(options.stdio, 'pipe')
    assert.equal(options.timeout, 10_000)
    assert.equal(options.maxBuffer, 1024 * 1024)
    assert.match(options.input, /^\s*BEGIN READ ONLY;/)
    assert.match(options.input, /COMMIT;\s*$/)
    assert.match(options.input, /WHERE id = 21 AND/)
    assert.match(options.input, /'group_id', \(SELECT id::text FROM target\)/)
    assert.match(options.input, /statement_timeout = '5s'/)
    assert.match(options.input, /count\(\*\) FROM active_channels/)
    for (const price of ['input_price', 'output_price', 'cache_read_price']) {
      assert.ok(options.input.includes(price + '::text'))
    }
    assert.doesNotMatch(options.input, /api_keys|\b(?:UPDATE|DELETE|INSERT)\b/i)
    return Buffer.from(JSON.stringify(live))
  })
  assert.deepEqual(snapshot, live)
})

test('local psql output must identify the actual requested group as exact text', () => {
  const { live } = fixture()
  for (const group_id of [undefined, null, '', '22', 21, '021']) {
    const output = JSON.stringify({ ...live, group_id })
    assert.throws(() => readSnapshot(21, () => output), /wrong_snapshot_group/)
  }
  assert.throws(() => readSnapshot(21, () => ''))
  const group_id = '9223372036854775807'
  const output = JSON.stringify({ ...live, group_id })
  assert.equal(readSnapshot(group_id, () => output).group_id, group_id)
  assert.throws(() => readSnapshot('9223372036854775806', () => output), /wrong_snapshot_group/)
})

test('print-sql only emits the bounded query and rejects conflicting or repeated options', () => {
  const lines = []
  const deps = { env: {}, log: { log: line => lines.push(line), error() {} } }
  const args = ['--print-sql', '--group', '2']
  assert.equal(main(args, deps), 0)
  assert.deepEqual(lines.splice(0), [snapshotSql(2).trim()])
  for (const extra of [
    ['--catalog', '/fixture'], ['--snapshot-stdin'], ['--group', '3'], ['--print-sql'], ['--help'],
    ['--unknown'], ['--'], ['extra'],
  ]) assert.equal(main([...args, ...extra], deps), 2)
  for (const group of ['', '2;SELECT', '-2', '0']) assert.equal(main(['--print-sql', '--group', group], deps), 2)
  assert.equal(main(['--print-sql'], deps), 2)
  assert.deepEqual(lines, [])
})

test('snapshot-stdin binds the group, checks the catalogue and reads at most one MiB plus one byte', () => {
  const { catalog, live } = fixture()
  const lines = []
  let length, localCalls = 0
  function run(input) {
    const bytes = Buffer.from(input)
    length = 0
    return main(['--snapshot-stdin', '--catalog', '/fixture', '--group', '21'], {
      env: {}, load: () => catalog, read() { localCalls++ },
      log: { log: line => lines.push(line), error: line => lines.push(line) },
      stdin(fd, buffer, offset, size) {
        assert.equal(fd, 0)
        const count = bytes.copy(buffer, offset, length, length + Math.min(size, 4096))
        length += count
        return count
      },
    })
  }
  const good = JSON.stringify(live)
  assert.equal(run(good + '\n'), 0)
  assert.match(lines.pop(), /^PASS 3 chat models/)
  for (const group_id of [undefined, null, '', '22', 21]) {
    assert.equal(run(JSON.stringify({ ...live, group_id })), 2)
  }
  for (const input of ['', 'null', good + good, '{"group_id":"22",' + good.slice(1), Buffer.from([255])]) {
    assert.equal(run(input), 2)
  }
  assert.equal(run(good.padEnd(1024 * 1024, ' ')), 0)
  assert.equal(run(good.padEnd(2 * 1024 * 1024, ' ')), 2)
  assert.equal(length, 1024 * 1024 + 1)
  live.allow.models = [flash]
  assert.equal(run(JSON.stringify(live)), 1)
  assert.equal(lines.pop(), 'allowlist missing 2 go-astra, go-glm')
  assert.equal(localCalls, 0)
})

test('CLI honours defaults and overrides, returns 0/1/2 and keeps failures private', () => {
  const { catalog, live } = fixture()
  const lines = [], calls = []
  const deps = {
    env: { SOL_SUB2_GROUP_ID: '21', SOL_MODELS_CATALOG_FILE: '/fixture' },
    load(path) { calls.push(path); return catalog },
    read(group) { calls.push(group); return { ...live, group_id: group } },
    log: { log: line => lines.push(line), error: line => lines.push(line) },
  }
  assert.equal(main([], deps), 0)
  assert.deepEqual(calls, ['/fixture', '21'])
  assert.match(lines.pop(), /^PASS 3 chat models/)
  live.allow.models = [flash]
  assert.equal(main(['--group', '22', '--catalog=/other'], deps), 1)
  assert.deepEqual(calls.slice(-2), ['/other', '22'])
  assert.equal(lines.pop(), 'allowlist missing 2 go-astra, go-glm')
  assert.equal(main([], { ...deps, read() { throw new Error('private error') } }), 2)
  assert.equal(main([], { ...deps, env: {} }), 2)
  assert.equal(main(['--private'], deps), 2)
  assert.equal(main(['--help'], deps), 0)
  assert.doesNotMatch(lines.join('\n'), /private/)
})
