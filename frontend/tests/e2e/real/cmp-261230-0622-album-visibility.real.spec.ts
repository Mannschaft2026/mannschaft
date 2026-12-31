/**
 * CMP-261230-0622 アルバムの公開範囲を写真の10入口に効かせる — 実機 E2E（実 BE・実 FE・実ストレージ。モックなし）
 *
 * 可否の表は docs/features/F06.2_member_gallery.md「アルバムの公開範囲と入口の応答」。
 * 写真の発行・登録・DL は画面が無いので API で確かめ、画面はギャラリーの一覧（チーム・組織、各ロール、URL 直打ち、スマホ幅）を開く。
 * サポーターの在籍を作る間だけ閉鎖キー FEATURE_EXTENDED_SCOPE_ENABLED を開けて元に戻すので、専用の環境でだけ実行する。
 *
 * 実行（frontend/ で。BE・FE・MySQL・Valkey・MinIO は検証専用のもの。SHOT_DIR を指定すると画面を保存する）:
 *   BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> CMP2202_MINIO_CONTAINER=<minio> \
 *   N1P1_MYSQL_CONTAINER=<mysql> N1P1_VALKEY_CONTAINER=<valkey> \
 *   npx playwright test -c playwright-real.config.ts --project chromium-real --no-deps tests/e2e/real/cmp-261230-0622-
 * 同梱と違う Chromium を使う環境では PLAYWRIGHT_CHROMIUM_EXECUTABLE に実行ファイルを指定する。
 */
import path from 'node:path'
import { expect, test, type Browser, type Page } from '@playwright/test'
import { ROLE_ID, createActor, createOrg, createTeam, joinAsMember, openAs, refreshActorToken, type Scope } from './helpers/n1p1-world'
import {
  LEDGER, RUN, acl, apiAs, cleanup, createAlbum, extendedScopeOpen, fetchBytes, issue, issueRaw, item, must, photoRow,
  register, setExtendedScope, sha, sql, unzip, upload, type Actor, type Issued,
} from './helpers/cmp-261227-2202-world'

const executablePath = process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE
test.use({
  storageState: { cookies: [], origins: [] }, actionTimeout: 30_000,
  ...(executablePath ? { launchOptions: { executablePath } } : {}),
})
test.setTimeout(900_000)

const ROLES = ['管理者', '副管理者', '一般メンバー', 'サポーター', '部外者', '他チームの管理者', 'SYSTEM_ADMIN', '未認証'] as const
type Role = (typeof ROLES)[number]
const LEVELS = ['ALL_MEMBERS', 'SUPPORTERS_AND_ABOVE', 'ADMIN_ONLY'] as const
type Level = (typeof LEVELS)[number]
/** 期待値は設計書の表を写したもの（実装や一覧 API の応答から導かない）。 */
const VIEWABLE: Record<Level, readonly Role[]> = {
  ALL_MEMBERS: ['管理者', '副管理者', '一般メンバー', 'サポーター'],
  SUPPORTERS_AND_ABOVE: ['管理者', '副管理者', '一般メンバー', 'サポーター'],
  ADMIN_ONLY: ['管理者', '副管理者'],
}
const MANAGERS: readonly Role[] = ['管理者', '副管理者']
const LABEL: Record<Level, string> = { ALL_MEMBERS: '全員', SUPPORTERS_AND_ABOVE: 'サポーター以上', ADMIN_ONLY: '管理者のみ' }
const title = (level: Level) => `M0622 ${LABEL[level]} ${RUN}`
const NOWHERE = 999_999_999

type Kind = 'teams' | 'organizations'
interface Fixture { albumId: number, photoId: number, pending: Issued }
let actors: Record<Role, Actor | null>
let scopes: Record<Kind, Scope>
let otherTeam: Scope
let otherOrg: Scope
let sysadmin: Actor
let jpg: Buffer
const reads = {} as Record<Kind, Record<Level, Fixture>>

const admin = () => actors['管理者']!
const scopeParam = (kind: Kind) => (kind === 'teams' ? { teamId: scopes[kind].numericId } : { organizationId: scopes[kind].numericId })
const scopeQuery = (kind: Kind) => (kind === 'teams' ? `teamId=${scopes[kind].numericId}` : `organizationId=${scopes[kind].numericId}`)

async function registerOne(actor: Actor, albumId: number): Promise<number> {
  const file = await upload(actor, albumId, 'PHOTO', 'image/jpeg', jpg)
  const result = await register(actor, albumId, [item(file)])
  expect(result.status, JSON.stringify(result.body)).toBe(201)
  return result.body.data.photos[0].id
}

test.beforeAll(async ({ browser }) => {
  const page = await browser.newPage()
  const url = await page.evaluate(() => {
    const canvas = document.createElement('canvas')
    canvas.width = 640
    canvas.height = 480
    const context = canvas.getContext('2d')!
    for (let i = 0; i < 200; i++) {
      context.fillStyle = `hsl(${(i * 47) % 360} 70% 50%)`
      context.fillRect((i * 131) % 600, (i * 89) % 440, 50, 40)
    }
    return canvas.toDataURL('image/jpeg')
  })
  await page.close()
  jpg = Buffer.from(url.split(',')[1]!, 'base64')

  const make = (label: string) => createActor(`v0622${label}`)
  actors = {
    管理者: await make('admin'), 副管理者: await make('deputy'), 一般メンバー: await make('member'), サポーター: await make('supporter'),
    部外者: await make('stranger'), 他チームの管理者: await make('otheradmin'), SYSTEM_ADMIN: await make('sys'), 未認証: null,
  }
  sysadmin = actors.SYSTEM_ADMIN!
  sql(`INSERT INTO user_roles (user_id, role_id, created_at, updated_at) VALUES (${sysadmin.id}, 1, NOW(), NOW());`)
  await refreshActorToken(sysadmin)
  scopes = {
    teams: await createTeam(admin(), `v0622 team ${RUN}`, 'PUBLIC', LEDGER),
    organizations: await createOrg(admin(), `v0622 org ${RUN}`, 'PUBLIC', LEDGER),
  }
  otherTeam = await createTeam(actors['他チームの管理者']!, `v0622 other ${RUN}`, 'PUBLIC', LEDGER)
  otherOrg = await createOrg(actors['他チームの管理者']!, `v0622 other org ${RUN}`, 'PUBLIC', LEDGER)

  const before = extendedScopeOpen()
  await setExtendedScope(sysadmin, true)
  try {
    for (const kind of ['teams', 'organizations'] as const) {
      const slug = scopes[kind].slug
      await joinAsMember(kind, admin(), slug, actors['副管理者']!)
      await must(admin(), 'PATCH', `/api/v1/${kind}/${slug}/members/${actors['副管理者']!.id}/role`, { roleId: ROLE_ID.DEPUTY_ADMIN })
      await joinAsMember(kind, admin(), slug, actors['一般メンバー']!)
      sql(`UPDATE ${kind} SET supporter_enabled=1 WHERE id=${scopes[kind].numericId};`)
      await must(actors['サポーター']!, 'POST', `/api/v1/${kind}/${slug}/follow`)
      const column = kind === 'teams' ? 'TEAM' : 'ORGANIZATION'
      expect(sql(`SELECT role_kind FROM memberships WHERE user_id=${actors['サポーター']!.id} AND scope_type='${column}' AND scope_id=${scopes[kind].numericId} AND left_at IS NULL;`)).toBe('SUPPORTER')
    }
  }
  finally {
    await setExtendedScope(sysadmin, before)
  }
  for (const actor of Object.values(actors)) if (actor) await refreshActorToken(actor)

  for (const kind of ['teams', 'organizations'] as const) {
    reads[kind] = {} as Record<Level, Fixture>
    for (const level of LEVELS) {
      const album = await createAlbum(admin(), scopeParam(kind), title(level), { visibility: level })
      const photoId = await registerOne(admin(), album.id)
      const pending = await upload(admin(), album.id, 'PHOTO', 'image/jpeg', jpg)
      reads[kind][level] = { albumId: album.id, photoId, pending }
    }
  }
})

test.afterAll(async () => {
  if (!otherOrg) return
  const failed = await cleanup(
    [
      { actor: admin(), path: `/api/v1/teams/${scopes.teams.slug}` },
      { actor: admin(), path: `/api/v1/organizations/${scopes.organizations.slug}` },
      { actor: actors['他チームの管理者']!, path: `/api/v1/teams/${otherTeam.slug}` },
      { actor: actors['他チームの管理者']!, path: `/api/v1/organizations/${otherOrg.slug}` },
    ],
    [...ROLES].reverse().map((role) => actors[role]).filter((a): a is Actor => a !== null),
  )
  expect(failed, '後始末に失敗した対象').toEqual([])
})

/** ID を受ける10入口。album / photo は呼び先の ID、key は登録要求に載せるキー。 */
function entries(actor: Actor | null, albumId: number, photoId: number, pending: Issued, contentType = 'image/jpeg') {
  return {
    詳細: () => apiAs(actor, 'GET', `/api/v1/gallery/albums/${albumId}`),
    写真一覧: () => apiAs(actor, 'GET', `/api/v1/gallery/albums/${albumId}/photos`),
    個別DL: () => apiAs(actor, 'GET', `/api/v1/gallery/photos/${photoId}/download`),
    一括DL: () => apiAs(actor, 'GET', `/api/v1/gallery/albums/${albumId}/download`),
    URL発行: () => issueRaw(actor, albumId, 'PHOTO', contentType, 10),
    登録: () => register(actor, albumId, [item(pending)]),
    写真更新: () => apiAs(actor, 'PUT', `/api/v1/gallery/photos/${photoId}`, { caption: '変更' }),
    写真削除: () => apiAs(actor, 'DELETE', `/api/v1/gallery/photos/${photoId}`),
    アルバム更新: () => apiAs(actor, 'PUT', `/api/v1/gallery/albums/${albumId}`, { title: '書き換え', visibility: 'ALL_MEMBERS' }),
    アルバム削除: () => apiAs(actor, 'DELETE', `/api/v1/gallery/albums/${albumId}`),
  }
}
type Entry = keyof ReturnType<typeof entries>
const READS: readonly Entry[] = ['詳細', '写真一覧', '個別DL', '一括DL']
const PHOTO_ENTRIES: readonly Entry[] = ['個別DL', '写真更新', '写真削除']
const notFoundCode = (name: Entry) => (PHOTO_ENTRIES.includes(name) ? 'GALLERY_002' : 'GALLERY_001')

/** 応答が「無い」で、同じ利用者が存在しない ID に同じ要求を出したときと本文まで同じことを確かめる。 */
async function expectHidden(actor: Actor | null, name: Entry, call: () => Promise<{ status: number, body: unknown }>, pending: Issued, label: string, contentType?: string) {
  const got = await call()
  const absent = await entries(actor, NOWHERE, NOWHERE, pending, contentType)[name]()
  expect(got.status, `${label} ${JSON.stringify(got.body)}`).toBe(404)
  expect((got.body as { error: { code: string } }).error.code, label).toBe(notFoundCode(name))
  expect(absent.status, `${label}（存在しない ID）`).toBe(404)
  expect(JSON.stringify(got.body), `${label}: 存在しない ID と本文が違う`).toBe(JSON.stringify(absent.body))
}

/** 見られる人の読み取り。原本のバイトまで取る。 */
async function expectReadable(actor: Actor, f: Fixture, label: string) {
  const calls = entries(actor, f.albumId, f.photoId, f.pending)
  const detail = await calls.詳細()
  expect(detail.status, `${label} 詳細 ${JSON.stringify(detail.body)}`).toBe(200)
  const list = await calls.写真一覧()
  expect(list.status, `${label} 写真一覧 ${JSON.stringify(list.body)}`).toBe(200)
  expect(list.body.data.map((p: { id: number }) => p.id)).toContain(f.photoId)
  const single = await calls.個別DL()
  expect(single.status, `${label} 個別DL ${JSON.stringify(single.body)}`).toBe(200)
  expect(sha(await fetchBytes(single.body.data.downloadUrl)), `${label} 原本`).toBe(sha(jpg))
  const zip = await calls.一括DL()
  expect(zip.status, `${label} 一括DL ${JSON.stringify(zip.body)}`).toBe(200)
  const files = [...unzip(await fetchBytes(zip.body.data.downloadUrl)).values()]
  expect(files.length, label).toBeGreaterThan(0)
  expect(files.every((hash) => hash === sha(jpg)), `${label} ZIP の中身`).toBe(true)
}

for (const kind of ['teams', 'organizations'] as const) {
  test(`一覧（${kind}）: 公開範囲3種×8者。出るアルバムと総件数が表どおり`, async () => {
    const table: string[] = []
    for (const role of ROLES) {
      const result = await apiAs(actors[role], 'GET', `/api/v1/gallery/albums?${scopeQuery(kind)}&q=M0622&size=100`)
      if (role === '未認証') {
        expect(result.status).toBe(401)
        table.push(`${role}=401`)
        continue
      }
      const expected = LEVELS.filter((level) => VIEWABLE[level].includes(role)).map((level) => reads[kind][level].albumId).sort()
      expect(result.status, `${role} ${JSON.stringify(result.body)}`).toBe(200)
      expect(result.body.data.map((a: { id: number }) => a.id).sort(), role).toEqual(expected)
      expect(result.body.meta.total, `${role} 総件数`).toBe(expected.length)
      table.push(`${role}=${expected.length}件`)
    }
    test.info().annotations.push({ type: `list-${kind}`, description: table.join(' ') })
  })

  test(`読み取り4入口と書き込み6入口の拒否（${kind}）: 公開範囲3種×8者。管理系以外は何も変えられない`, async () => {
    const table: string[] = []
    for (const level of LEVELS) {
      const f = reads[kind][level]
      for (const role of ROLES) {
        const actor = actors[role]
        const viewable = VIEWABLE[level].includes(role)
        const manager = MANAGERS.includes(role)
        const calls = entries(actor, f.albumId, f.photoId, f.pending)
        const got: string[] = []
        if (viewable) await expectReadable(actor!, f, `${kind} ${level} ${role}`)
        for (const name of Object.keys(calls) as Entry[]) {
          const label = `${kind} ${level} ${role} ${name}`
          if (manager) continue // 管理系の書き込みは、壊してよい別のアルバムで確かめる
          if (READS.includes(name) && viewable) {
            got.push(`${name}=200`)
            continue
          }
          if (!actor) {
            const result = await calls[name]()
            expect(result.status, `${label} ${JSON.stringify(result.body)}`).toBe(401)
            got.push(`${name}=401`)
          }
          else if (!viewable) {
            await expectHidden(actor, name, calls[name], f.pending, label)
            got.push(`${name}=404`)
          }
          else {
            const result = await calls[name]()
            expect(result.status, `${label} ${JSON.stringify(result.body)}`).toBe(403)
            got.push(`${name}=403 ${result.body.error.code}`)
          }
        }
        // 見られない人には、不正な contentType を付けても「無い」と同じ
        if (actor && !viewable) {
          await expectHidden(actor, 'URL発行', entries(actor, f.albumId, f.photoId, f.pending, 'text/html').URL発行, f.pending, `${kind} ${level} ${role} 不正な型`, 'text/html')
        }
        if (!manager) table.push(`${level} ${role}: ${got.join(' ')}`)
      }
      expect(photoRow(f.photoId), `${level} の写真は残る`).not.toBeNull()
      expect(sql(`SELECT CONCAT(title,'|',visibility,'|',photo_count,'|',IFNULL(deleted_at,'-')) FROM photo_albums WHERE id=${f.albumId};`))
        .toBe(`${title(level)}|${level}|1|-`)
      expect(acl(f.pending.key)).toBe(`PENDING|${admin().id}|-|-`)
    }
    test.info().annotations.push({ type: `matrix-${kind}`, description: table.join(' / ') })
  })

  test(`管理者・副管理者の書き込み6入口（${kind}）と、削除した後は存在しない ID と同じ`, async () => {
    for (const level of LEVELS) {
      for (const role of MANAGERS) {
        const actor = actors[role]!
        const label = `${kind} ${level} ${role}`
        const album = await createAlbum(admin(), scopeParam(kind), `W0622 ${level} ${role} ${RUN}`, { visibility: level })
        const issued = await upload(actor, album.id, 'PHOTO', 'image/jpeg', jpg)
        const registered = await register(actor, album.id, [item(issued)])
        expect(registered.status, `${label} 登録 ${JSON.stringify(registered.body)}`).toBe(201)
        const photoId: number = registered.body.data.photos[0].id
        const kept = await registerOne(actor, album.id)
        await expectReadable(actor, { albumId: album.id, photoId, pending: issued }, label)
        const calls = entries(actor, album.id, photoId, issued)
        const updated = await calls.写真更新()
        expect(updated.status, `${label} 写真更新`).toBe(200)
        expect(updated.body.data.caption).toBe('変更')
        expect((await calls.写真削除()).status, `${label} 写真削除`).toBe(204)
        expect(photoRow(photoId)).toBeNull()
        const renamed = await apiAs(actor, 'PUT', `/api/v1/gallery/albums/${album.id}`, { title: `W0622 改名 ${RUN}` })
        expect(renamed.status, `${label} アルバム更新`).toBe(200)
        expect((await calls.アルバム削除()).status, `${label} アルバム削除`).toBe(204)
        // アルバムだけが論理削除され、写真の行は残っている
        expect(photoRow(kept)).not.toBeNull()
        const gone = entries(actor, album.id, kept, issued)
        for (const name of Object.keys(gone) as Entry[]) await expectHidden(actor, name, gone[name], issued, `${label} 削除済み ${name}`)
      }
    }
  })
}

test('表紙: 自分のアルバムの写真は設定・解除できる。他アルバム・他チーム・存在しない写真は同じ 404 で何も変わらない', async () => {
  for (const kind of ['teams', 'organizations'] as const) {
    const album = await createAlbum(admin(), scopeParam(kind), `C0622 ${RUN}`)
    const other = await createAlbum(admin(), scopeParam(kind), `C0622 別 ${RUN}`)
    const theirs = await createAlbum(actors['他チームの管理者']!, { teamId: otherTeam.numericId }, `C0622 他 ${RUN}`)
    const own = await registerOne(admin(), album.id)
    const elsewhere = await registerOne(admin(), other.id)
    const foreign = await registerOne(actors['他チームの管理者']!, theirs.id)
    const state = () => sql(`SELECT CONCAT(title,'|',visibility,'|',IFNULL(cover_photo_id,'-')) FROM photo_albums WHERE id=${album.id};`)
    for (const role of MANAGERS) {
      const set = await apiAs(actors[role], 'PUT', `/api/v1/gallery/albums/${album.id}`, { title: `C0622 ${RUN}`, coverPhotoId: own })
      expect(set.status, `${role} ${JSON.stringify(set.body)}`).toBe(200)
      expect(set.body.data.coverPhotoId).toBe(own)
      const before = state()
      const bodies = []
      for (const [name, coverPhotoId] of [['他アルバム', elsewhere], ['他チーム', foreign], ['存在しない', NOWHERE]] as const) {
        const result = await apiAs(actors[role], 'PUT', `/api/v1/gallery/albums/${album.id}`, { title: '書き換え', visibility: 'ADMIN_ONLY', coverPhotoId })
        expect(result.status, `${role} ${name} ${JSON.stringify(result.body)}`).toBe(404)
        expect(result.body.error.code).toBe('GALLERY_002')
        bodies.push(JSON.stringify(result.body))
      }
      expect(new Set(bodies).size, '3つの本文が同じ').toBe(1)
      expect(state()).toBe(before)
      const cleared = await apiAs(actors[role], 'PUT', `/api/v1/gallery/albums/${album.id}`, { title: `C0622 ${RUN}`, coverPhotoId: null })
      expect(cleared.status).toBe(200)
      expect(cleared.body.data.coverPhotoId ?? null).toBeNull()
      expect(state()).toBe(`C0622 ${RUN}|ALL_MEMBERS|-`)
    }
  }
})

test('公開範囲を狭めた直後から取れず、発行済みの登録用キーでも登録できない。拒否は監査に残る', async () => {
  const member = actors['一般メンバー']!
  const denied = (albumId: number) => Number(sql(
    `SELECT COUNT(*) FROM audit_logs WHERE event_type='VISIBILITY_DENIED' AND user_id=${member.id}
     AND JSON_UNQUOTE(JSON_EXTRACT(metadata,'$.referenceType'))='PHOTO_ALBUM' AND JSON_EXTRACT(metadata,'$.contentId')=${albumId};`,
  ))
  for (const kind of ['teams', 'organizations'] as const) {
    const album = await createAlbum(admin(), scopeParam(kind), `N0622 ${RUN}`, { allowMemberUpload: true })
    const photoId = await registerOne(member, album.id)
    const pending = await upload(member, album.id, 'PHOTO', 'image/jpeg', jpg)
    await expectReadable(member, { albumId: album.id, photoId, pending }, `${kind} 狭める前`)
    expect(denied(album.id)).toBe(0)

    await must(admin(), 'PUT', `/api/v1/gallery/albums/${album.id}`, { title: `N0622 ${RUN}`, visibility: 'ADMIN_ONLY' })
    const calls = entries(member, album.id, photoId, pending)
    for (const name of Object.keys(calls) as Entry[]) await expectHidden(member, name, calls[name], pending, `${kind} 狭めた後 ${name}`)
    expect(acl(pending.key)).toBe(`PENDING|${member.id}|-|-`)
    expect(sql(`SELECT COUNT(*) FROM photos WHERE album_id=${album.id};`)).toBe('1')
    expect(sql(`SELECT photo_count FROM photo_albums WHERE id=${album.id};`)).toBe('1')
    await expect.poll(() => denied(album.id), { timeout: 30_000 }).toBeGreaterThan(0)
    test.info().annotations.push({ type: `audit-${kind}`, description: `VISIBILITY_DENIED ${denied(album.id)} 件` })

    // 管理者のみ＋投稿可でも、一般メンバーは台帳に何も作れない
    const rows = () => sql(`SELECT COUNT(*) FROM storage_acls WHERE owner_id=${member.id};`)
    const before = rows()
    await expectHidden(member, 'URL発行', calls.URL発行, pending, `${kind} 管理者のみ＋投稿可の発行`)
    expect(rows()).toBe(before)

    // 戻すと、同じキーでそのまま登録できる（断ったのは公開範囲だけ）
    await must(admin(), 'PUT', `/api/v1/gallery/albums/${album.id}`, { title: `N0622 ${RUN}`, visibility: 'ALL_MEMBERS' })
    const again = await register(member, album.id, [item(pending)])
    expect(again.status, JSON.stringify(again.body)).toBe(201)
    await issue(member, album.id, 'PHOTO', 'image/jpeg', jpg)
  }
})

async function shot(page: Page, name: string): Promise<void> {
  if (process.env.SHOT_DIR) await page.screenshot({ path: path.join(process.env.SHOT_DIR, `${name}.png`), fullPage: true })
}

async function screen(browser: Browser, kind: Kind, role: Role, mobile: boolean) {
  const actor = actors[role]
  const url = `/${kind}/${scopes[kind].slug}/gallery`
  const size = mobile ? { width: 390, height: 844 } : { width: 1280, height: 900 }
  const name = `gallery-${kind}-${ROLES.indexOf(role)}-${mobile ? 'mobile' : 'pc'}`
  if (!actor) {
    const context = await browser.newContext({ baseURL: process.env.BASE_URL, locale: 'ja-JP', viewport: size })
    const page = await context.newPage()
    await page.goto(url)
    await expect(page).toHaveURL(/\/login/)
    await expect(page.getByText(`M0622`)).toHaveCount(0)
    await shot(page, name)
    await context.close()
    return 'ログイン画面'
  }
  const { context, page } = await openAs(browser, actor)
  await page.setViewportSize(size)
  await page.goto(`${process.env.BASE_URL}${url}`)
  const expected = LEVELS.filter((level) => VIEWABLE[level].includes(role))
  let shown: string
  if (expected.length > 0) {
    for (const level of expected) await expect(page.getByRole('heading', { name: title(level) }), `${kind} ${role}`).toBeVisible({ timeout: 60_000 })
    await expect(page.locator('h3', { hasText: 'M0622' }), `${kind} ${role}`).toHaveCount(expected.length)
    await expect(page.getByTestId('gallery-load-error')).toHaveCount(0)
    shown = `${expected.map((level) => LABEL[level]).join('・')}`
  }
  else {
    const hidden = page.getByTestId('scope-not-found')
    const empty = page.getByText('アルバムがありません')
    await expect(hidden.or(empty).first(), `${kind} ${role}`).toBeVisible({ timeout: 60_000 })
    await expect(page.getByText('M0622')).toHaveCount(0)
    shown = (await hidden.count()) > 0 ? '見つからない表示' : '空の一覧'
  }
  if (mobile) expect(await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth), '横にはみ出さない').toBeLessThanOrEqual(0)
  await shot(page, name)
  await context.close()
  return shown
}

for (const kind of ['teams', 'organizations'] as const) {
  for (const mobile of [false, true]) {
    test(`画面（${kind}・${mobile ? 'スマホ幅' : 'PC幅'}）: 8者が URL 直打ちで開き、出るアルバムが表どおり`, async ({ browser }) => {
      const table: string[] = []
      for (const role of ROLES) table.push(`${role}=${await screen(browser, kind, role, mobile)}`)
      test.info().annotations.push({ type: `screen-${kind}`, description: table.join(' ') })
    })
  }
}
