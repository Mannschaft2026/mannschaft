#!/usr/bin/env node
/*
 * CMP-260918-0508 の実機専用 TEAM fixture。
 * prepare は通常 API だけを使い、cleanup は出力 JSON と再読込した所有情報が一致した資産だけを消す。
 * 実行例（統合後のみ）:
 *   TEST_USER_PASSWORD=... node fixtures.mjs prepare result.json
 *   TEST_USER_PASSWORD=... node fixtures.mjs cleanup result.json
 */
import { readFile, writeFile } from 'node:fs/promises'
import { resolve } from 'node:path'

const baseUrl = (process.env.FIXTURE_API_BASE ?? 'http://127.0.0.1:18089').replace(/\/$/, '')
const parsedBase = new URL(baseUrl)
if (parsedBase.protocol !== 'http:' || !['127.0.0.1', 'localhost', '[::1]'].includes(parsedBase.hostname)
  || parsedBase.username || parsedBase.password || parsedBase.pathname !== '/' || parsedBase.search || parsedBase.hash) {
  throw new Error('FIXTURE_API_BASE must be an isolated loopback HTTP origin')
}
const password = process.env.TEST_USER_PASSWORD
const command = process.argv[2]
const outputFile = process.argv[3] && resolve(process.argv[3])
const required = ['prepare', 'cleanup']

if (!required.includes(command) || !outputFile) {
  throw new Error('usage: TEST_USER_PASSWORD=... node fixtures.mjs <prepare|cleanup> <result.json>')
}
if (!password) throw new Error('TEST_USER_PASSWORD is required (never written to result.json)')

const fixtureActors = {
  admin: { fixtureRef: 'e2e-user', email: 'e2e-user@test.mannschaft.local' },
  delegatedDeputy: { fixtureRef: 'e2e-dummy-6', email: 'e2e-dummy-6@test.mannschaft.local', delegated: true },
  plainDeputy: { fixtureRef: 'e2e-dummy-7', email: 'e2e-dummy-7@test.mannschaft.local', delegated: false },
  selfMember: { fixtureRef: 'e2e-dummy-8', email: 'e2e-dummy-8@test.mannschaft.local' },
  outsider: { fixtureRef: 'e2e-outsider', email: 'e2e-outsider@test.mannschaft.local' },
}

function assert(condition, message) {
  if (!condition) throw new Error(message)
}
function data(json) { return json?.data ?? json }
function runTag() { return `cmp2609180508-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 7)}` }
function safeSlug(value) { return value.slice(0, 30).replace(/-+$/, '') }

async function login(actor) {
  const response = await fetch(`${baseUrl}/api/v1/auth/login`, {
    method: 'POST', headers: { 'content-type': 'application/json' },
    body: JSON.stringify({ email: actor.email, password }),
  })
  assert(response.status === 200, `login failed for ${actor.fixtureRef}: HTTP ${response.status}`)
  const token = data(await response.json()).accessToken
  assert(typeof token === 'string' && token.length > 0, `missing access token for ${actor.fixtureRef}`)
  const call = async (method, path, body) => {
    const r = await fetch(`${baseUrl}${path}`, {
      method,
      headers: { authorization: `Bearer ${token}`, ...(body === undefined ? {} : { 'content-type': 'application/json' }) },
      body: body === undefined ? undefined : JSON.stringify(body),
    })
    const text = await r.text()
    let json
    try { json = text ? JSON.parse(text) : undefined } catch { json = undefined }
    return { status: r.status, json }
  }
  const me = await call('GET', '/api/v1/users/me')
  assert(me.status === 200, `identity failed for ${actor.fixtureRef}: HTTP ${me.status}`)
  const identity = data(me.json)
  assert(identity.email === actor.email && Number.isSafeInteger(identity.id), `identity mismatch for ${actor.fixtureRef}`)
  return { ...actor, accountId: identity.id, call }
}

async function must(session, method, path, body, expected = [200]) {
  const response = await session.call(method, path, body)
  // 招待 token は経路に載るので、失敗ログにも残さない。
  const pathForLog = path.replace(/(\/api\/v1\/invite\/)[^/]+/g, '$1[redacted]')
  assert(expected.includes(response.status), `${method} ${pathForLog}: expected ${expected.join('/')} got ${response.status}`)
  return data(response.json)
}

async function createTeam(owner, name, slug, visibility = 'MEMBERS_AND_ABOVE') {
  const created = await must(owner, 'POST', '/api/v1/teams', { name, slug, visibility }, [201])
  assert(created.slug === slug && Number.isSafeInteger(created.numericId), 'created team ownership response mismatch')
  const reread = await must(owner, 'GET', `/api/v1/teams/${encodeURIComponent(slug)}`)
  assert(reread.numericId === created.numericId && reread.slug === slug, 'created team reconciliation mismatch')
  return { slug, numericId: created.numericId }
}

async function inviteMember(admin, teamSlug, actor) {
  const invite = await must(admin, 'POST', `/api/v1/teams/${teamSlug}/invite-tokens`, { roleId: 4, expiresIn: '1d', maxUses: 1 }, [201])
  assert(Number.isSafeInteger(invite.id) && typeof invite.token === 'string', `bad invite for ${actor.fixtureRef}`)
  await must(actor, 'POST', `/api/v1/invite/${encodeURIComponent(invite.token)}/join`, undefined, [200])
  return invite.id
}

async function createPage(admin, team, kind, tag, visibility, year) {
  const slug = safeSlug(`${tag}-${kind}`)
  const page = await must(admin, 'POST', '/api/v1/team/pages', {
    teamId: team.numericId, title: `${kind === 'main' ? '紹介MAIN' : kind === 'yearly' ? '年度紹介' : '非公開紹介'} ${tag}`,
    slug, pageType: kind === 'main' ? 'MAIN' : 'YEARLY', year, visibility,
  }, [201])
  assert(Number.isSafeInteger(page.id) && page.teamId === team.numericId && page.slug === slug, `page create mismatch: ${kind}`)
  const updated = await must(admin, 'PUT', `/api/v1/team/pages/${page.id}`, {
    title: page.title, slug: page.slug, description: null, coverImageS3Key: null,
    visibility: page.visibility, allowSelfEdit: false, sortOrder: page.sortOrder ?? 0,
  })
  assert(updated.allowSelfEdit === false, `allowSelfEdit must be false: ${kind}`)
  const published = await must(admin, 'PATCH', `/api/v1/team/pages/${page.id}/publish`, { status: 'PUBLISHED' })
  return { id: published.id, slug: published.slug, title: published.title, year: published.year,
    visibility: published.visibility, status: published.status, allowSelfEdit: published.allowSelfEdit }
}

async function createProfile(admin, page, owner, displayName, bio, isVisible = true) {
  const profile = await must(admin, 'POST', '/api/v1/team/members', {
    teamPageId: page.id, userId: owner.accountId, displayName, bio, photoS3Key: null,
  }, [201])
  assert(Number.isSafeInteger(profile.id) && profile.teamPageId === page.id && profile.userId === owner.accountId,
    `profile ownership mismatch: ${displayName}`)
  if (!isVisible) {
    const updated = await must(admin, 'PUT', `/api/v1/team/members/${profile.id}`, {
      displayName, memberNumber: null, photoS3Key: null, bio: bio ?? null, position: null,
      customFieldValues: null, sortOrder: profile.sortOrder ?? 0, isVisible: false,
    })
    assert(updated.isVisible === false, `hidden profile visibility mismatch: ${profile.id}`)
  }
  return { id: profile.id, teamPageId: profile.teamPageId, ownerAccountId: profile.userId,
    isVisible, ...(bio ? { bioTag: bio } : {}) }
}

async function prepare() {
  const sessions = {}
  for (const [name, actor] of Object.entries(fixtureActors)) sessions[name] = await login(actor)
  const tag = runTag()
  const actors = Object.fromEntries(Object.entries(sessions).map(([name, value]) => [name, {
    fixtureRef: value.fixtureRef, email: value.email, accountId: value.accountId, ...(value.delegated === undefined ? {} : { delegated: value.delegated }),
  }]))
  const partial = { runId: tag, state: 'PREPARING', actors, pages: {}, profiles: {},
    resources: { otherTeam: null, permissionGroupId: null, inviteTokenIds: [] },
    ownership: { exactSlugPrefix: tag, createdAt: new Date().toISOString() } }
  try {
    partial.team = await createTeam(sessions.admin, `CMP0508 A ${tag}`, safeSlug(`${tag}-a`))
    partial.resources.otherTeam = await createTeam(sessions.outsider, `CMP0508 B ${tag}`, safeSlug(`${tag}-b`))
    for (const name of ['delegatedDeputy', 'plainDeputy', 'selfMember']) {
      partial.resources.inviteTokenIds.push(await inviteMember(sessions.admin, partial.team.slug, sessions[name]))
    }
    for (const name of ['delegatedDeputy', 'plainDeputy']) {
      await must(sessions.admin, 'PATCH', `/api/v1/teams/${partial.team.slug}/members/${sessions[name].accountId}/role`, { roleId: 3 })
    }
    const permissions = await must(sessions.admin, 'GET', `/api/v1/permissions?scopeType=TEAM&scopeId=${partial.team.numericId}`)
    const manageContent = permissions.find((permission) => permission.name === 'MANAGE_CONTENT')
    assert(manageContent && Number.isSafeInteger(manageContent.id), 'TEAM MANAGE_CONTENT permission missing')
    const group = await must(sessions.admin, 'POST', `/api/v1/teams/${partial.team.slug}/permission-groups`, {
      name: `cmp0508-content-${tag}`, targetRole: 'DEPUTY_ADMIN', permissionIds: [manageContent.id],
    }, [201])
    assert(Number.isSafeInteger(group.id), 'permission group id missing')
    partial.resources.permissionGroupId = group.id
    await must(sessions.admin, 'PUT', `/api/v1/teams/${partial.team.slug}/members/${sessions.delegatedDeputy.accountId}/permission-groups`, { groupIds: [group.id] })
    partial.pages.main = await createPage(sessions.admin, partial.team, 'main', tag, 'MEMBERS_ONLY')
    partial.pages.yearly = await createPage(sessions.admin, partial.team, 'yearly', tag, 'MEMBERS_ONLY', new Date().getUTCFullYear())
    partial.pages.hidden = await createPage(sessions.admin, partial.team, 'hidden', tag, 'MEMBERS_ONLY', new Date().getUTCFullYear() - 1)
    const yearlyBio = `yearly-bio-${tag}`
    partial.profiles.main = await createProfile(sessions.admin, partial.pages.main, sessions.selfMember, `本人MAIN ${tag}`)
    partial.profiles.yearly = await createProfile(sessions.admin, partial.pages.yearly, sessions.selfMember, `本人年度 ${tag}`, yearlyBio)
    partial.profiles.hidden = await createProfile(sessions.admin, partial.pages.hidden, sessions.selfMember, `本人非公開 ${tag}`, undefined, false)
    partial.profiles.deleteTarget = await createProfile(sessions.admin, partial.pages.yearly, sessions.plainDeputy, `削除対象 ${tag}`)
    partial.pages.yearly.bioTag = yearlyBio
    partial.preparedTags = { mainTitle: partial.pages.main.title, yearlyTitle: partial.pages.yearly.title, yearlyBio, hiddenTitle: partial.pages.hidden.title }
    partial.state = 'PREPARED'
    return partial
  } catch (error) {
    partial.state = 'PREPARE_FAILED'
    partial.prepareFailure = String(error instanceof Error ? error.message : error)
    throw Object.assign(error instanceof Error ? error : new Error(String(error)), { fixturePartial: partial })
  }
}

function assertOwned(result) {
  assert(result?.runId?.startsWith('cmp2609180508-'), 'unsupported fixture result')
  assert(result.ownership?.exactSlugPrefix === result.runId, 'ownership runId mismatch')
  for (const scope of [result.team, result.resources?.otherTeam].filter(Boolean)) {
    assert(scope?.slug?.startsWith(result.runId) && Number.isSafeInteger(scope.numericId), 'untrusted team ownership')
  }
}

async function cleanup(result) {
  assertOwned(result)
  const admin = await login(fixtureActors.admin)
  const outsider = await login(fixtureActors.outsider)
  const reconcileTeam = async (session, team) => {
    const reread = await must(session, 'GET', `/api/v1/teams/${team.slug}`)
    assert(reread.slug === team.slug && reread.numericId === team.numericId, `team reconciliation failed: ${team.slug}`)
  }
  if (result.team) await reconcileTeam(admin, result.team)
  if (result.resources.otherTeam) await reconcileTeam(outsider, result.resources.otherTeam)
  for (const [profileName, profile] of Object.entries(result.profiles ?? {})) {
    const detail = await admin.call('GET', `/api/v1/team/members/${profile.id}`)
    if (detail.status === 404 && profileName === 'deleteTarget') continue
    assert(detail.status === 200, `profile reconciliation read failed: ${profile.id}`)
    const reread = data(detail.json)
    assert(reread.teamPageId === profile.teamPageId && reread.userId === profile.ownerAccountId, `profile reconciliation failed: ${profile.id}`)
    await must(admin, 'DELETE', `/api/v1/team/members/${profile.id}`, undefined, [204])
  }
  for (const page of Object.values(result.pages ?? {})) {
    const reread = await must(admin, 'GET', `/api/v1/team/pages/${page.id}`)
    assert(reread.id === page.id && reread.teamId === result.team.numericId && reread.slug === page.slug, `page reconciliation failed: ${page.id}`)
    await must(admin, 'DELETE', `/api/v1/team/pages/${page.id}`, undefined, [204])
  }
  if (result.team) {
    for (const id of result.resources.inviteTokenIds ?? []) await must(admin, 'DELETE', `/api/v1/teams/${result.team.slug}/invite-tokens/${id}`, undefined, [204, 404])
    if (result.resources.permissionGroupId) await must(admin, 'DELETE', `/api/v1/teams/${result.team.slug}/permission-groups/${result.resources.permissionGroupId}`, undefined, [204, 404])
    await must(admin, 'DELETE', `/api/v1/teams/${result.team.slug}`, undefined, [204])
  }
  if (result.resources.otherTeam) await must(outsider, 'DELETE', `/api/v1/teams/${result.resources.otherTeam.slug}`, undefined, [204])
  return { runId: result.runId, cleaned: true, failures: [] }
}

if (command === 'prepare') {
  try {
    const result = await prepare()
    await writeFile(outputFile, `${JSON.stringify(result, null, 2)}\n`, { mode: 0o600 })
    console.log(JSON.stringify({ runId: result.runId, outputFile, prepared: true }))
  } catch (error) {
    const partial = error?.fixturePartial
    if (partial) await writeFile(outputFile, `${JSON.stringify(partial, null, 2)}\n`, { mode: 0o600 })
    throw error
  }
} else {
  const result = JSON.parse(await readFile(outputFile, 'utf8'))
  const cleaned = await cleanup(result)
  await writeFile(outputFile, `${JSON.stringify({ ...result, cleanup: cleaned }, null, 2)}\n`, { mode: 0o600 })
  console.log(JSON.stringify(cleaned))
}
