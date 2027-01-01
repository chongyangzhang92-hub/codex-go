// SPDX-License-Identifier: Apache-2.0
// Read-only preflight for the managed chat catalogue on the Sub2 API backend.
import { execFileSync } from 'node:child_process'
import { closeSync, constants, existsSync, fstatSync, openSync, readSync, realpathSync } from 'node:fs'
import { isAbsolute } from 'node:path'
import { parseArgs } from 'node:util'

const alias = 'go-assistant'
const internal = 'go-flash-1214'
const snapshotLimit = 1024 * 1024
function fail(code) { throw new Error(code) }

function groupId(group) {
  if (!Number.isSafeInteger(group) && typeof group !== 'bigint' &&
      !(typeof group === 'string' && /^[0-9]{1,19}$/.test(group))) fail('bad_group_id')
  const id = BigInt(group)
  if (id <= 0n || id > 9223372036854775807n) fail('bad_group_id')
  return String(id)
}

export function snapshotSql(group) {
  const id = groupId(group)
  // Only mapping keys leave the database, never destinations or credentials.
  return `
BEGIN READ ONLY;
SET LOCAL statement_timeout = '5s';
WITH target AS (
  SELECT id, model_allowlist FROM groups
  WHERE id = ${id} AND deleted_at IS NULL AND status = 'active'
    AND platform = 'openai' AND rate_multiplier = 1
), active_channels AS (
  SELECT c.* FROM channels c JOIN channel_groups cg ON c.id = cg.channel_id
  JOIN target g ON g.id = cg.group_id
  WHERE c.status = 'active'
), ch AS (
  SELECT id FROM active_channels c
  WHERE c.restrict_models IS TRUE
    AND c.billing_model_source = 'requested'
    AND coalesce(c.model_mapping::jsonb, '{}'::jsonb) = '{}'::jsonb
), routes AS (
  SELECT DISTINCT m.key FROM target g JOIN account_groups ag ON ag.group_id = g.id
  JOIN accounts a ON ag.account_id = a.id
  CROSS JOIN LATERAL jsonb_each(a.credentials::jsonb -> 'model_mapping') m
  WHERE a.status = 'active' AND a.deleted_at IS NULL AND a.schedulable IS TRUE
    AND a.platform = 'openai' AND a.type = 'apikey'
    AND (a.expires_at IS NULL OR a.expires_at > now() OR NOT a.auto_pause_on_expired)
    AND jsonb_typeof(m.value) = 'string' AND length(trim(m.value #>> '{}')) > 0
    AND m.key LIKE 'go-%'
), prices AS (
  SELECT p.models, p.billing_mode AS mode, p.input_price::text AS input, p.output_price::text AS output,
         p.cache_read_price::text AS cached
  FROM channel_model_pricing p JOIN ch ON p.channel_id = ch.id
  WHERE p.platform = 'openai'
)
SELECT json_build_object(
  'group_id', (SELECT id::text FROM target),
  'allow', (SELECT model_allowlist FROM target),
  'channels', (SELECT count(*) FROM active_channels),
  'valid_channel', (SELECT count(*) = 1 FROM ch),
  'routes', (SELECT json_agg(key) FROM routes),
  'prices', (SELECT json_agg(p) FROM prices p)
);
COMMIT;
`
}

function boundedRead(fd, limit, read = readSync) {
  const bytes = Buffer.allocUnsafe(limit + 1)
  let length = 0
  while (length <= limit) {
    const count = read(fd, bytes, length, bytes.length - length, null)
    if (!count) return bytes.subarray(0, length)
    length += count
  }
  fail('input_too_large')
}

function parseJson(bytes) {
  const text = typeof bytes === 'string' ? bytes : new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(bytes)
  const rows = JSON.parse(text)
  // JSON.parse keeps the last duplicate. Check decoded keys, including escaped names,
  // against their own object after the JSON grammar has been validated.
  const stack = []
  for (const [token] of text.matchAll(/"(?:\\.|[^"\\])*"(?:\s*:)?|[{}]/g)) {
    if (token === '{') stack.push(new Set())
    else if (token === '}') stack.pop()
    else if (token.endsWith(':')) {
      const key = JSON.parse(token.slice(0, -1))
      const fields = stack.at(-1)
      if (fields.has(key)) fail('duplicate_field')
      fields.add(key)
    }
  }
  return rows
}

export { parseJson as parseCatalog }

function parseSnapshot(group, bytes) {
  const snapshot = parseJson(bytes)
  if (snapshot?.group_id !== groupId(group)) fail('wrong_snapshot_group')
  return snapshot
}

export function readSnapshot(group, run = execFileSync) {
  const output = run('psql', ['-XqAtw', '-v', 'ON_ERROR_STOP=1', '-f', '-'], {
    input: snapshotSql(group), timeout: 10_000, stdio: 'pipe', maxBuffer: snapshotLimit,
  })
  return parseSnapshot(group, output)
}

function loadCatalog(path) {
  if (!isAbsolute(path)) fail('bad_path')
  const fd = openSync(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK)
  try {
    const meta = fstatSync(fd)
    if (!meta.isFile() || meta.size > 65536) fail('bad_path')
    return parseJson(boundedRead(fd, 65536))
  } finally {
    closeSync(fd)
  }
}

const required = ['id', 'display_name', 'available', 'recommended', 'input_usd_per_million', 'output_usd_per_million']
const optional = ['cached_usd_per_million', 'official_input_usd_per_million', 'official_output_usd_per_million']
const fields = new Set([...required, ...optional])
const object = value => value !== null && typeof value === 'object' && !Array.isArray(value)
function validateOffer(row) {
  if (!object(row)) fail('bad_offer_type')
  if (!required.every(key => Object.hasOwn(row, key)) || Object.keys(row).some(key => !fields.has(key)))
    fail('bad_catalog_fields')
  if (typeof row.display_name !== 'string' || !/^[A-Za-z0-9][A-Za-z0-9 ._()+-]{0,63}$/.test(row.display_name) ||
      row.display_name.endsWith(' ')) fail('bad_display_name')
  if (typeof row.available !== 'boolean' || typeof row.recommended !== 'boolean' ||
      (row.recommended && !row.available) ||
      (row.official_input_usd_per_million == null) !== (row.official_output_usd_per_million == null))
    fail('bad_offer_flags')
  for (const key of ['input_usd_per_million', 'output_usd_per_million', ...optional]) {
    const value = row[key]
    if (value == null && optional.includes(key)) continue
    if (typeof value !== 'string' || !/^(0|[1-9][0-9]{0,8})(?:\.[0-9]{1,12})?$/.test(value)) fail('bad_quote')
  }
}

// Prices are decimal strings on both sides (SQL ::text). Shift the decimal point
// by six places for a per-million quote, then discard only trailing fractional zeros.
function price(value, perMillion = false) {
  if (typeof value !== 'string' || !/^(?:0|[1-9][0-9]*)(?:\.[0-9]+)?$/.test(value)) fail('bad_price')
  let [whole, fraction = ''] = value.split('.')
  if (perMillion) {
    whole = whole.padStart(7, '0')
    fraction = whole.slice(-6) + fraction
    whole = whole.slice(0, -6)
  }
  let end = fraction.length
  while (end && fraction[end - 1] === '0') end--
  return end ? whole + '.' + fraction.slice(0, end) : whole
}

export function check(catalog, snapshot) {
  if (!Array.isArray(catalog) || !catalog.length || catalog.length > 128) fail('bad_catalog_size')
  const active = new Map(), seen = new Set()
  let recommended = 0
  for (const row of catalog) {
    validateOffer(row)
    const key = row.id
    if (row.recommended) recommended++
    if (typeof key !== 'string' || !/^go-[a-z0-9.-]{1,93}$/.test(key) ||
        key === internal || seen.has(key) || recommended > 1) fail('bad_catalog_entry')
    seen.add(key)
    if (row.available) active.set(key === alias ? internal : key, row)
  }
  if (!active.has(internal)) fail('missing_assistant')
  if (snapshot.channels !== 1 || snapshot.valid_channel !== true || !object(snapshot.allow))
    fail('missing_group_or_channel')
  const { enabled, models } = snapshot.allow
  if (enabled !== true || !Array.isArray(models) || new Set(models).size !== models.length) fail('bad_allowlist')
  const rates = new Map()
  for (const row of snapshot.prices ?? []) {
    const names = row.models
    if (row.mode !== 'token' || !Array.isArray(names) || names.length !== 1 || rates.has(names[0]))
      fail('ambiguous_price')
    rates.set(names[0], row)
  }
  const issues = [], keys = [...active.keys()].sort()
  for (const [category, entries] of [['allowlist', models], ['route', snapshot.routes ?? []], ['pricing', rates.keys()]]) {
    const names = new Set(entries)
    const missing = keys.filter(key => !names.has(key))
    const extra = [...names].filter(key => !active.has(key)).length
    if (missing.length) issues.push(category + ' missing ' + missing.length + ' ' + missing.join(', '))
    if (extra) issues.push(category + ' unexpected ' + extra)
  }
  for (const key of keys) {
    if (!rates.has(key)) continue
    for (const field of ['input', 'output', 'cached']) {
      const expected = active.get(key)[field + '_usd_per_million']
      const actual = rates.get(key)[field]
      if (field === 'cached' && expected == null) {
        if (actual !== null) issues.push('unquoted cache rate ' + key)
        continue
      }
      const quoted = price(expected, true)
      if ((field !== 'cached' && quoted === '0') || price(actual) !== quoted)
        issues.push('rate mismatch ' + key + ' ' + field)
    }
  }
  return [active.size, issues]
}

export function main(args, { env = process.env, load = loadCatalog, read = readSnapshot, stdin = readSync, log = console } = {}) {
  try {
    const { values, tokens } = parseArgs({ args, tokens: true, options: {
      group: { type: 'string' }, catalog: { type: 'string' }, help: { type: 'boolean', short: 'h' },
      'print-sql': { type: 'boolean' }, 'snapshot-stdin': { type: 'boolean' },
    } })
    if (tokens.length !== Object.keys(values).length) fail('unexpected_option')
    if (values.help) {
      if (tokens.length !== 1) fail('unexpected_option')
      log.log('Usage: node check_managed_catalog.mjs [--group ID] [--catalog /absolute/path] [--snapshot-stdin]')
      log.log('       node check_managed_catalog.mjs --print-sql [--group ID]')
      log.log('Defaults: SOL_SUB2_GROUP_ID and SOL_MODELS_CATALOG_FILE')
      return 0
    }
    const group = groupId(values.group ?? env.SOL_SUB2_GROUP_ID)
    if (values['print-sql']) {
      if (values['snapshot-stdin'] || values.catalog !== undefined) fail('unexpected_option')
      log.log(snapshotSql(group).trim())
      return 0
    }
    const path = values.catalog ?? env.SOL_MODELS_CATALOG_FILE
    if (!path) fail('missing_settings')
    const catalog = load(path)
    const live = values['snapshot-stdin'] ? parseSnapshot(group, boundedRead(0, snapshotLimit, stdin)) : read(group)
    const [count, issues] = check(catalog, live)
    if (issues.length) {
      log.error(issues.join('\n'))
      return 1
    }
    log.log('PASS ' + count + ' chat models, exact allowlist, active mappings and retail prices')
    return 0
  } catch {
    // Never echo database stderr, command arguments, credentials or file contents.
    log.error('FAIL managed catalogue preflight')
    return 2
  }
}

if (import.meta.main ?? (existsSync(process.argv[1]) && realpathSync(process.argv[1]) === import.meta.filename)) {
  process.exitCode = main(process.argv.slice(2))
}
