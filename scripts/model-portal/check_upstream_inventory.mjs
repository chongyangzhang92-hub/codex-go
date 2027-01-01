// SPDX-License-Identifier: Apache-2.0
// Compare local /v1/models snapshots with real upstream IDs and optional
// public routes. No environment, provider, billing or database access.
import { closeSync, constants, fstatSync, openSync, readSync } from 'node:fs'
import { isAbsolute } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'

const maxSources = 64
const maxFileBytes = 8 * 1024 * 1024
const maxTotalBytes = 32 * 1024 * 1024
const maxEntries = 100_000
const sampleLimit = 8
const routeKinds = ['chat', 'image', 'video', 'speech']
const routeFields = ['alias', 'id', 'kind', 'enabled', 'sources']

// Only literal reasons and generated array positions may reach diagnostics.
// In particular, JSON syntax errors can contain arbitrary response fragments.
class InputError extends Error {}
function invalid(reason) { throw new InputError(reason) }

export function parseInventory(bytes) {
  try {
    const text = typeof bytes === 'string' ? bytes :
      new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(bytes)
    const value = JSON.parse(text)
    // As in check_managed_catalog, reject last-key-wins data or id fields,
    // including escaped spellings. Ignore braces and colons in string values.
    const stack = []
    for (const [token] of text.matchAll(/"(?:\\.|[^"\\])*"(?:\s*:)?|[{}]/g)) {
      if (token === '{') stack.push(new Set())
      else if (token === '}') stack.pop()
      else if (token.endsWith(':')) {
        const key = JSON.parse(token.slice(0, -1))
        const keys = stack.at(-1)
        if (keys.has(key)) invalid('duplicate_field')
        keys.add(key)
      }
    }
    return value
  } catch (error) {
    if (error instanceof InputError) throw error
    invalid('bad_json')
  }
}

function readLocal(path, budget) {
  const fd = openSync(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK)
  try {
    const stat = fstatSync(fd)
    if (!stat.isFile() || stat.size > maxFileBytes || stat.size > budget.remaining) invalid('bad_file')
    budget.remaining -= stat.size
    const bytes = Buffer.allocUnsafe(stat.size + 1)
    let n = 0
    while (n < bytes.length) {
      const count = readSync(fd, bytes, n, bytes.length - n, null)
      if (!count) break
      n += count
    }
    if (n !== stat.size) invalid('changed_file')
    return parseInventory(bytes.subarray(0, n))
  } finally {
    closeSync(fd)
  }
}

// Some providers put cursors inside pagination or links, others return a
// total instead. Also reject the last page by itself if a prior page exists.
function incompletePage(page, count) {
  if (page == null) return false
  const pointers = [
    'has_more', 'hasMore', 'has_next', 'hasNext', 'has_next_page', 'hasNextPage',
    'next', 'next_cursor', 'nextCursor', 'next_page', 'nextPage', 'next_page_token', 'nextPageToken',
    'next_page_url', 'nextPageUrl', 'prev', 'previous', 'previous_cursor', 'previousCursor',
    'has_previous_page', 'hasPreviousPage',
  ]
  if (pointers.some(key => page[key]) || page.links?.next || page.links?.prev || page.links?.previous)
    return true
  for (const key of ['total', 'total_count', 'totalCount', 'total_items', 'totalItems']) {
    if (page[key] != null && page[key] !== count && page[key] !== String(count)) return true
  }
  return page.offset > 0 || page.page > 1 || page.current_page > 1 || page.currentPage > 1 ||
    page.total_pages > 1 || page.totalPages > 1
}

function upstreamRows(snapshot, source) {
  if (!Array.isArray(snapshot?.data) || snapshot.error != null) invalid('bad_snapshot ' + source)
  // Require a complete inventory. A first page alone can make live routes
  // appear retired, even when every row on that page is well formed.
  if ([snapshot, snapshot.pagination, snapshot.meta, snapshot.meta?.pagination, snapshot.pageInfo]
    .some(page => incompletePage(page, snapshot.data.length))) {
    invalid('incomplete_snapshot ' + source)
  }
  return snapshot.data
}

function validName(id) {
  return typeof id === 'string' && id.length > 0 && id.length <= 512 && id === id.trim() &&
    !/[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}\p{Default_Ignorable_Code_Point}]/u.test(id)
}

function record(table, kind, position) {
  if (!table.has(kind)) table.set(kind, { kind, count: 0, positions: [] })
  const item = table.get(kind)
  item.count++
  if (item.positions.length < sampleLimit) item.positions.push(position)
}

// One entry per public (kind, alias). Sources are zero-based --upstream
// positions in priority order. Never allow a working fallback to mask a
// broken primary, or a model on an unrelated account to satisfy a route.
function checkRoutes(routes, upstreams, active, issues, entries) {
  if (!Array.isArray(routes)) invalid('bad_list routes')
  entries += routes.length
  if (entries > maxEntries) invalid('too_many_entries')
  const models = upstreams.map(({ data }) => new Map(data.map(row => [row.id, row])))
  const aliases = new Map(), routed = new Map()
  const counts = Object.fromEntries(routeKinds.map(kind => [kind, 0]))
  for (let i = 0; i < routes.length; i++) {
    const route = routes[i], pos = 'routes[' + i + ']'
    if (!route || typeof route !== 'object' || Array.isArray(route) ||
        Object.keys(route).length !== routeFields.length || !routeFields.every(key => Object.hasOwn(route, key)))
      invalid('bad_route_fields ' + pos)
    const { alias, id, kind, enabled, sources } = route
    if (!validName(alias) || !validName(id) || !routeKinds.includes(kind) || typeof enabled !== 'boolean' ||
        !Array.isArray(sources) || sources.length > maxSources || (enabled && !sources.length))
      invalid('bad_route ' + pos)
    entries += sources.length
    if (entries > maxEntries) invalid('too_many_entries')
    const key = kind + '/' + alias.normalize('NFKC').toLowerCase()
    if (aliases.has(key)) record(issues, 'route_alias_conflict', aliases.get(key) + ' / ' + pos)
    else aliases.set(key, pos)

    let valid = true
    const seen = new Set()
    for (let j = 0; j < sources.length; j++) {
      const source = sources[j], at = pos + '.sources[' + j + ']'
      if (!Number.isSafeInteger(source) || source < 0 || source >= maxSources) invalid('bad_route_source ' + at)
      if (seen.has(source)) {
        record(issues, 'route_duplicate_source', at)
        valid = false
        continue
      }
      seen.add(source)
      const row = models[source]?.get(id)
      if (!row) {
        record(issues, models[source] ? 'route_missing_model' : 'route_missing_source', at + ' / upstream[' + source + ']')
        valid = false
      } else if (enabled && (row.available === false || row.enabled === false ||
          row.disabled === true || row.hidden === true)) {
        record(issues, 'route_unavailable', at + ' / upstream[' + source + ']')
        valid = false
      } else if (enabled && routeKinds.includes(row.kind) && row.kind !== kind) {
        record(issues, 'route_kind_conflict', at + ' / upstream[' + source + ']')
        valid = false
      }
    }
    if (enabled && valid) {
      counts[kind]++
      if (!routed.has(id)) routed.set(id, pos)
    }
  }
  for (const [id, pos] of active) if (!routed.has(id)) record(issues, 'open_missing_route', pos)
  for (const [id, pos] of routed) if (!active.has(id)) record(issues, 'route_not_open', pos)
  return counts
}

// The union of the snapshots must be partitioned by the two explicit lists.
// Matching is exact. A normalized name is only a collision detector.
export function check(upstreams, open, paused, routes) {
  if (!Array.isArray(upstreams) || !upstreams.length || upstreams.length > maxSources) invalid('bad_source_count')
  const upstream = new Map(), shared = new Set(), folded = new Map()
  const issues = new Map(), notices = new Map()
  let entries = 0
  function index(rows, source, isUpstream = false) {
    if (!Array.isArray(rows)) invalid('bad_list ' + source)
    entries += rows.length
    if (entries > maxEntries) invalid('too_many_entries')
    const local = new Map()
    for (let i = 0; i < rows.length; i++) {
      const pos = source + '[' + i + ']'
      const id = isUpstream ? rows[i]?.id : rows[i]
      if (!validName(id)) invalid('bad_id ' + pos)
      if (local.has(id)) {
        record(issues, 'duplicate_id', local.get(id) + ' / ' + pos)
        continue
      }
      local.set(id, pos)
      const normalized = id.normalize('NFKC').toLowerCase()
      const prior = folded.get(normalized)
      if (!prior) folded.set(normalized, { id, pos })
      else if (prior.id !== id) record(issues, 'name_collision', prior.pos + ' / ' + pos)
      if (!isUpstream) continue

      const owner = rows[i].owned_by
      if (owner != null && owner !== '' && !validName(owner)) invalid('bad_owner ' + pos)
      const first = upstream.get(id)
      if (!first) {
        upstream.set(id, { pos, owner, ownerPos: pos })
        continue
      }
      if (!shared.has(id)) {
        shared.add(id)
        record(notices, 'shared_id', first.pos + ' / ' + pos)
      }
      if (owner && first.owner && owner !== first.owner) {
        record(issues, 'owner_conflict', first.ownerPos + ' / ' + pos)
      } else if (owner && !first.owner) {
        first.owner = owner
        first.ownerPos = pos
      }
    }
    return local
  }
  for (let i = 0; i < upstreams.length; i++) {
    const source = 'upstream[' + i + ']'
    const rows = upstreamRows(upstreams[i], source)
    if (!rows.length) record(issues, 'empty_upstream', source)
    index(rows, source + '.data', true)
  }
  const active = index(open, 'open'), held = index(paused, 'paused')
  for (const [id, item] of upstream) {
    if (!active.has(id) && !held.has(id)) record(issues, 'unlisted_upstream', item.pos)
  }
  for (const [id, pos] of active) {
    if (held.has(id)) record(issues, 'open_and_paused', pos + ' / ' + held.get(id))
    if (!upstream.has(id)) record(issues, 'open_missing_upstream', pos)
  }
  for (const [id, pos] of held) {
    if (!upstream.has(id)) record(issues, 'paused_missing_upstream', pos)
  }
  const counts = routes === undefined ? null : checkRoutes(routes, upstreams, active, issues, entries)
  return {
    sources: upstreams.length, upstream: upstream.size, open: active.size, paused: held.size,
    shared: shared.size, notices: [...notices.values()], issues: [...issues.values()],
    ...(counts && { routes: counts }),
  }
}

function diagnostic({ kind, count, positions }) {
  return kind + ' ' + count + ' ' + positions.join(', ') + (count > positions.length ? ', ...' : '')
}

export function main(args, { load = readLocal, log = console } = {}) {
  try {
    const { values, tokens } = parseArgs({ args, tokens: true, options: {
      upstream: { type: 'string', multiple: true }, open: { type: 'string' },
      paused: { type: 'string' }, routes: { type: 'string' }, help: { type: 'boolean', short: 'h' },
    } })
    if (values.help && tokens.length === 1) {
      log.log('Usage: node check_upstream_inventory.mjs --upstream /a.json [--upstream /b.json ...] --open /open.json --paused /paused.json [--routes /routes.json]')
      log.log('Each upstream is a complete /v1/models object. Both lists are arrays of exact upstream ID strings.')
      log.log('Without --routes only the ID inventory is checked. Routes example: [{"alias":"go-assistant","id":"a","kind":"chat","enabled":true,"sources":[0,1]}]')
      log.log('Kinds: chat, image, video, speech. Sources are zero-based --upstream positions in priority order.')
      log.log('Use [] for no pauses. Positions are zero-based. Exit 0 matches, 1 drift or conflict, 2 invalid input.')
      return 0
    }
    const sources = values.upstream ?? []
    const withRoutes = values.routes !== undefined
    if (values.help || !sources.length || sources.length > maxSources || !values.open || !values.paused ||
        tokens.length !== sources.length + (withRoutes ? 3 : 2)) invalid('bad_options')
    const paths = [...sources, values.open, values.paused]
    if (withRoutes) paths.push(values.routes)
    if (!paths.every(path => isAbsolute(path)) || new Set(paths).size !== paths.length) invalid('bad_paths')
    const budget = { remaining: maxTotalBytes }
    const report = check(sources.map(path => load(path, budget)), load(values.open, budget), load(values.paused, budget),
      withRoutes ? load(values.routes, budget) : undefined)
    const scope = report.routes ? 'routes ' + routeKinds.map(k => k + '=' + report.routes[k]).join(' ') : 'inventory_only'
    const summary = ['sources', 'upstream', 'open', 'paused', 'shared'].map(k => k + '=' + report[k]).join(' ') + ' ' + scope
    for (const item of report.notices) log.log('NOTE ' + diagnostic(item))
    if (report.issues.length) {
      log.error('FAIL ' + summary)
      for (const item of report.issues) log.error(diagnostic(item))
      return 1
    }
    log.log('PASS ' + summary)
    return 0
  } catch (error) {
    log.error('FAIL upstream inventory ' + (error instanceof InputError ? error.message : 'invalid_input'))
    return 2
  }
}

if (import.meta.main ?? (process.argv[1] === fileURLToPath(import.meta.url))) {
  process.exitCode = main(process.argv.slice(2))
}
