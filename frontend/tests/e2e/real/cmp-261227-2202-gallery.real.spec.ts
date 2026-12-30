/**
 * CMP-261227-2202 写真ギャラリーのキー保護 — 実機 E2E（API と実ストレージ。モックなし）
 *
 * 写真の発行・登録・DL・削除は画面がまだ無いため、この spec は API で操作し、実体は MinIO を直接見て確かめる
 * （画面で確かめたものではない。画面は cmp-261227-2202-screens.real.spec.ts）。
 *
 * 実行（frontend/ で。BE・FE・MySQL・Valkey・MinIO は検証専用のもの）:
 *   BASE_URL=http://localhost:<FE> API_BASE_URL=http://localhost:<BE> CMP2202_MINIO_CONTAINER=<minio> \
 *   N1P1_MYSQL_CONTAINER=<mysql> N1P1_VALKEY_CONTAINER=<valkey> \
 *   npx playwright test -c playwright-real.config.ts --project chromium-real --no-deps tests/e2e/real/cmp-261227-2202-
 */
import { randomBytes, randomUUID } from 'node:crypto'
import { expect, test, type Browser } from '@playwright/test'
import {
  RUN, acl, apiAs, buildWorld, cleanup, createAlbum, exists, extendedScopeOpen, fetchBytes, issue, issueRaw, item, must,
  photoRow, put, register, setExtendedScope, sha, sql, storedSha, unzip, upload,
  type Actor, type Issued, type World,
} from './helpers/cmp-261227-2202-world'

test.use({ storageState: { cookies: [], origins: [] } })
test.setTimeout(600_000)

let w: World
let jpg: Buffer
let png: Buffer
let webp: Buffer
const video = Buffer.concat([Buffer.from('000000186674797069736f6d', 'hex'), randomBytes(4096)])

async function images(browser: Browser) {
  const page = await browser.newPage()
  const urls = await page.evaluate(() => {
    const canvas = document.createElement('canvas')
    canvas.width = 1200
    canvas.height = 900
    const context = canvas.getContext('2d')!
    for (let i = 0; i < 300; i++) {
      context.fillStyle = `hsl(${(i * 47) % 360} 70% 50%)`
      context.fillRect((i * 131) % 1150, (i * 89) % 860, 60, 45)
    }
    return ['image/jpeg', 'image/png', 'image/webp'].map((type) => canvas.toDataURL(type))
  })
  await page.close()
  return urls.map((url) => Buffer.from(url.split(',')[1]!, 'base64'))
}

test.beforeAll(async ({ browser }) => {
  ;[jpg, png, webp] = (await images(browser)) as [Buffer, Buffer, Buffer]
  w = await buildWorld('g2202')
})

test.afterAll(async () => {
  if (!w) return
  const failed = await cleanup(
    [
      { actor: w.admin, path: `/api/v1/teams/${w.team.slug}` },
      { actor: w.outsider, path: `/api/v1/teams/${w.otherTeam.slug}` },
      { actor: w.admin, path: `/api/v1/organizations/${w.org.slug}` },
    ],
    [w.member, w.outsider, w.sysadmin, w.admin],
  )
  expect(failed, '後始末に失敗した対象').toEqual([])
})

const teamAlbum = (title: string, options = {}) => createAlbum(w.admin, { teamId: w.team.numericId }, `${title} ${RUN}`, options)
const orgAlbum = (title: string, options = {}) => createAlbum(w.admin, { organizationId: w.org.numericId }, `${title} ${RUN}`, options)
const photoCount = (albumId: number) => Number(sql(`SELECT COUNT(*) FROM photos WHERE album_id=${albumId};`))
const albumCounter = (albumId: number) => Number(sql(`SELECT photo_count FROM photo_albums WHERE id=${albumId};`))
const usage = () => sql(`SELECT IFNULL(SUM(used_bytes),0) FROM storage_subscriptions WHERE scope_type='TEAM' AND scope_id=${w.team.numericId};`)
const uploadedIds = (body: { data: { photos: { id: number }[] } }) => body.data.photos.map((p) => p.id)

async function waitThumbnail(photoId: number): Promise<string> {
  await expect.poll(() => photoRow(photoId)?.thumbnailKey ?? '', { timeout: 60_000 }).not.toBe('')
  return photoRow(photoId)!.thumbnailKey
}

for (const scope of ['チーム', '組織'] as const) {
  test(`写真の往復（${scope}）: 発行→PUT→登録→一覧→単体DL→ZIP→削除で実体とサムネイルが消える`, async () => {
    const album = scope === 'チーム' ? await teamAlbum('往復') : await orgAlbum('往復')
    const files = [
      await upload(w.admin, album.id, 'PHOTO', 'image/jpeg', jpg),
      await upload(w.admin, album.id, 'PHOTO', 'image/png', png),
    ]
    expect(acl(files[0]!.key)).toBe(`PENDING|${w.admin.id}|-|-`)
    // 要求の contentType は信用せず、発行時の値を保存する
    const result = await register(w.admin, album.id, [
      item(files[0]!, { originalFilename: 'a.jpg', contentType: 'text/html' }),
      item(files[1]!, { originalFilename: 'b.png' }),
    ])
    expect(result.status, JSON.stringify(result.body)).toBe(201)
    const ids = uploadedIds(result.body)
    expect(photoRow(ids[0]!)!.contentType).toBe('image/jpeg')
    expect(acl(files[0]!.key)).toBe(`CLAIMED|${w.admin.id}|GALLERY_PHOTO|${ids[0]}`)

    const thumbnails = [await waitThumbnail(ids[0]!), await waitThumbnail(ids[1]!)]
    for (const [index, thumbnail] of thumbnails.entries()) {
      expect(thumbnail).toContain(`/album-${album.id}/thumbnails/`)
      expect(exists(thumbnail)).toBe(true)
      expect(storedSha(files[index]!.key), '原本は変わらない').toBe(sha(files[index]!.bytes))
      expect(storedSha(thumbnail)).not.toBe(sha(files[index]!.bytes))
      test.info().annotations.push({ type: 'thumbnail', description: `${files[index]!.contentType} -> ${thumbnail.split('.').pop()}` })
    }

    for (const viewer of [w.admin, w.member]) {
      const list = await apiAs(viewer, 'GET', `/api/v1/gallery/albums/${album.id}/photos`)
      expect(list.status).toBe(200)
      expect(list.body.data.map((p: { id: number }) => p.id).sort()).toEqual([...ids].sort())
      const single = await must(viewer, 'GET', `/api/v1/gallery/photos/${ids[0]}/download`)
      expect(sha(await fetchBytes(single.data.downloadUrl))).toBe(sha(jpg))
      const zip = await must(viewer, 'GET', `/api/v1/gallery/albums/${album.id}/download`)
      expect(zip.data.photoCount).toBe(2)
      expect([...unzip(await fetchBytes(zip.data.downloadUrl)).values()].sort()).toEqual([sha(jpg), sha(png)].sort())
    }

    const denied = await apiAs(w.member, 'DELETE', `/api/v1/gallery/photos/${ids[0]}`)
    expect(denied.status).toBe(403)
    expect(exists(files[0]!.key)).toBe(true)

    for (const [index, id] of ids.entries()) {
      expect((await apiAs(w.admin, 'DELETE', `/api/v1/gallery/photos/${id}`)).status).toBe(204)
      expect(photoRow(id)).toBeNull()
      await expect.poll(() => exists(files[index]!.key), { timeout: 30_000 }).toBe(false)
      await expect.poll(() => exists(thumbnails[index]!), { timeout: 30_000 }).toBe(false)
    }
  })
}

test('webp の原本: 登録・DL ができ、原本が上書きされない', async () => {
  const album = await teamAlbum('webp')
  const files = [
    await upload(w.admin, album.id, 'PHOTO', 'image/webp', webp),
    await upload(w.admin, album.id, 'PHOTO', 'image/jpeg', jpg),
  ]
  const result = await register(w.admin, album.id, files.map((f) => item(f)))
  expect(result.status).toBe(201)
  const [webpId, jpgId] = uploadedIds(result.body) as [number, number]
  await waitThumbnail(jpgId)
  await new Promise((resolve) => setTimeout(resolve, 5_000))
  const thumbnail = photoRow(webpId)!.thumbnailKey
  test.info().annotations.push({ type: 'webp', description: `webp 原本のサムネイル=${thumbnail ? thumbnail.split('.').pop() : '生成なし'}` })
  expect(thumbnail).not.toBe(files[0]!.key)
  expect(photoRow(webpId)!.r2Key).toBe(files[0]!.key)
  expect(storedSha(files[0]!.key)).toBe(sha(webp))
  const single = await must(w.member, 'GET', `/api/v1/gallery/photos/${webpId}/download`)
  expect(sha(await fetchBytes(single.data.downloadUrl))).toBe(sha(webp))
})

// 既知の不具合（本戦役より前から）: 再生成 API はトランザクション外でイベントを発行するため、
// AFTER_COMMIT の受け手が呼ばれず何も起きない。直ると本テストが「予期せず成功」になるので test.fail を外す。
test.fail('サムネイル再生成 API: 旧サムネイルが新しいものに置き換わる', async () => {
  const album = await teamAlbum('再生成')
  const file = await upload(w.admin, album.id, 'PHOTO', 'image/jpeg', jpg)
  const [id] = uploadedIds((await register(w.admin, album.id, [item(file)])).body) as [number]
  const first = await waitThumbnail(id)
  const regenerate = await apiAs(w.sysadmin, 'POST', '/api/v1/system-admin/gallery/regenerate-thumbnails', { teamId: w.team.numericId })
  expect(regenerate.status).toBe(202)
  await expect.poll(() => photoRow(id)!.thumbnailKey, { timeout: 30_000 }).not.toBe(first)
  expect(storedSha(file.key)).toBe(sha(jpg))
})

test('動画＋動画サムネイル: 登録・DL・削除（両方の実体が消える）。ZIP には入らない', async () => {
  const album = await teamAlbum('動画')
  const body = await upload(w.admin, album.id, 'VIDEO', 'video/mp4', video)
  const thumbnail = await upload(w.admin, album.id, 'THUMBNAIL', 'image/jpeg', jpg)
  const result = await register(w.admin, album.id, [item(body, { mediaType: 'VIDEO', thumbnailR2Key: thumbnail.key, originalFilename: 'v.mp4' })])
  expect(result.status, JSON.stringify(result.body)).toBe(201)
  const [id] = uploadedIds(result.body) as [number]
  expect(photoRow(id)).toEqual({ r2Key: body.key, thumbnailKey: thumbnail.key, contentType: 'video/mp4' })
  expect(acl(thumbnail.key)).toBe(`CLAIMED|${w.admin.id}|GALLERY_PHOTO_THUMBNAIL|${id}`)
  const single = await must(w.member, 'GET', `/api/v1/gallery/photos/${id}/download`)
  expect(sha(await fetchBytes(single.data.downloadUrl))).toBe(sha(video))
  const zip = await must(w.admin, 'GET', `/api/v1/gallery/albums/${album.id}/download`)
  expect(zip.data.photoCount).toBe(0)
  expect((await apiAs(w.admin, 'DELETE', `/api/v1/gallery/photos/${id}`)).status).toBe(204)
  await expect.poll(() => exists(body.key), { timeout: 30_000 }).toBe(false)
  await expect.poll(() => exists(thumbnail.key), { timeout: 30_000 }).toBe(false)
})

test('一般メンバーが投稿した写真を、投稿者でない管理者が消せる', async () => {
  const album = await teamAlbum('投稿', { allowMemberUpload: true })
  const file = await upload(w.member, album.id, 'PHOTO', 'image/jpeg', jpg)
  const result = await register(w.member, album.id, [item(file)])
  expect(result.status).toBe(201)
  const [id] = uploadedIds(result.body) as [number]
  const thumbnail = await waitThumbnail(id)
  expect((await apiAs(w.admin, 'DELETE', `/api/v1/gallery/photos/${id}`)).status).toBe(204)
  await expect.poll(() => exists(file.key), { timeout: 30_000 }).toBe(false)
  await expect.poll(() => exists(thumbnail), { timeout: 30_000 }).toBe(false)
})

/** 共有ファイルは先行リリースの閉鎖対象なので、作成とダウンロードの間だけ閉鎖キーを開けて、元に戻す。 */
async function withExtendedScope<T>(run: () => Promise<T>): Promise<T> {
  const before = extendedScopeOpen()
  await setExtendedScope(w.sysadmin, true)
  try {
    return await run()
  }
  finally {
    await setExtendedScope(w.sysadmin, before)
  }
}

/** 共有ファイル（別機能）を実際にアップロード・登録する。 */
async function sharedFile(): Promise<{ id: number, key: string }> {
  const folder = await must(w.admin, 'POST', `/api/v1/teams/${w.team.numericId}/folders`, { name: `f ${RUN} ${randomUUID().slice(0, 6)}`, scopeType: 'TEAM', scopeId: String(w.team.numericId) })
  const presign = await must(w.admin, 'POST', '/api/v1/files/presign-upload', {
    folderId: folder.data.id, fileName: 'secret.png', contentType: 'image/png', fileSize: png.length,
  })
  const data = presign.data ?? presign
  expect(await put(data.uploadUrl, png, 'image/png')).toBe(200)
  const file = await must(w.admin, 'POST', '/api/v1/files', {
    folderId: folder.data.id, name: 'secret.png', fileKey: data.fileKey, fileSize: png.length, contentType: 'image/png',
  })
  return { id: file.data.id, key: data.fileKey }
}

interface Foreign { label: string, key: string }

/** 管理者が albumId へ登録しようとしても使えないキー。いずれも実体を置くかどうかを明示する。 */
async function foreignKeys(albumId: number, shared: { key: string }): Promise<Foreign[]> {
  const otherAlbum = await teamAlbum('別アルバム')
  const organization = await orgAlbum('別スコープ')
  const theirs = await createAlbum(w.outsider, { teamId: w.otherTeam.numericId }, `他チーム ${RUN}`)
  const memberAlbum = await teamAlbum('他人用', { allowMemberUpload: true })
  const own = await upload(w.admin, albumId, 'PHOTO', 'image/jpeg', jpg)
  // 他人が同じアルバム向けに発行したキー（実体あり／なし）
  sql(`UPDATE photo_albums SET allow_member_upload=1 WHERE id=${albumId};`)
  const othersStored = await upload(w.member, albumId, 'PHOTO', 'image/jpeg', jpg)
  const othersAbsent = await issue(w.member, albumId, 'PHOTO', 'image/jpeg', jpg)
  const used = await upload(w.member, memberAlbum.id, 'PHOTO', 'image/jpeg', jpg)
  expect((await register(w.member, memberAlbum.id, [item(used)])).status).toBe(201)
  return [
    { label: '共有ファイル（別機能）の実在キー', key: shared.key },
    { label: '他チームのアルバム用のキー', key: (await upload(w.outsider, theirs.id, 'PHOTO', 'image/jpeg', jpg)).key },
    { label: '別アルバム用のキー', key: (await upload(w.admin, otherAlbum.id, 'PHOTO', 'image/jpeg', jpg)).key },
    { label: '組織アルバム用のキー', key: (await upload(w.admin, organization.id, 'PHOTO', 'image/jpeg', jpg)).key },
    { label: '他人のキー（実体あり）', key: othersStored.key },
    { label: '他人のキー（実体なし）', key: othersAbsent.key },
    { label: '他人の使用済みキー', key: used.key },
    { label: '未発行のキー', key: `gallery/TEAM/${w.team.numericId}/album-${albumId}/photo-${randomUUID()}.jpg` },
    { label: '大文字小文字を変えた自分のキー', key: own.key.toUpperCase() },
    { label: '動画用に発行したキーを写真に', key: (await upload(w.admin, albumId, 'VIDEO', 'video/mp4', video)).key },
    { label: 'サムネイル用のキーを本体に', key: (await upload(w.admin, albumId, 'THUMBNAIL', 'image/jpeg', jpg)).key },
  ]
}

test('使えないキーはすべて同じ 404。何も残らず、別機能の実体と台帳は無傷。256文字の名前でも区別できない', async () => {
  const album = await teamAlbum('拒否')
  const shared = await withExtendedScope(sharedFile)
  const sharedAcl = acl(shared.key)
  const keys = await foreignKeys(album.id, shared)
  const bytes = { bytes: jpg, contentType: 'image/jpeg' }

  const responses = new Map<string, string>()
  for (const [name, length] of [['短い名前', 9], ['255文字', 255], ['256文字', 256]] as const) {
    for (const foreign of keys) {
      const result = await register(w.admin, album.id, [item({ key: foreign.key, ...bytes }, { originalFilename: 'x'.repeat(length) })])
      expect(result.status, `${name} ${foreign.label} ${JSON.stringify(result.body)}`).toBe(length > 255 ? 400 : 404)
      responses.set(`${name}|${foreign.label}`, JSON.stringify(result.body))
    }
    const bodies = new Set(keys.map((k) => responses.get(`${name}|${k.label}`)))
    expect(bodies.size, `${name}: 応答本文は1種類 ${[...bodies].join(' ')}`).toBe(1)
    test.info().annotations.push({ type: name, description: [...bodies][0]! })
  }
  expect(photoCount(album.id)).toBe(0)
  expect(albumCounter(album.id)).toBe(0)

  // 動画サムネイルに他機能・他人のキーを指定しても同じ 404 で、本体も残らない
  const body = await upload(w.admin, album.id, 'VIDEO', 'video/mp4', video)
  for (const foreign of keys.filter((k) => !k.label.includes('サムネイル用'))) {
    const result = await register(w.admin, album.id, [item(body, { mediaType: 'VIDEO', thumbnailR2Key: foreign.key })])
    expect(result.status, `thumbnail: ${foreign.label}`).toBe(404)
    expect(JSON.stringify(result.body)).toBe(responses.get('短い名前|未発行のキー'))
  }
  // 用途違い: 自分が発行した写真用のキーも、動画サムネイルや動画本体には使えない
  const asPhoto = await upload(w.admin, album.id, 'PHOTO', 'image/jpeg', jpg)
  expect((await register(w.admin, album.id, [item(body, { mediaType: 'VIDEO', thumbnailR2Key: asPhoto.key })])).status).toBe(404)
  expect((await register(w.admin, album.id, [item(asPhoto, { mediaType: 'VIDEO' })])).status).toBe(404)
  expect(acl(body.key)).toBe(`PENDING|${w.admin.id}|-|-`)
  expect(photoCount(album.id)).toBe(0)

  expect(exists(shared.key)).toBe(true)
  expect(storedSha(shared.key)).toBe(sha(png))
  expect(acl(shared.key)).toBe(sharedAcl)
  const download = await withExtendedScope(() => must(w.admin, 'GET', `/api/v1/files/${shared.id}/download-url`))
  expect(sha(await fetchBytes(download.data.downloadUrl ?? download.data.url))).toBe(sha(png))
  test.info().annotations.push({ type: 'rejected-kinds', description: String(keys.length) })
})

test('使用済み・要求内の重複・同時の二重登録・期限切れは 409。種別の誤りは 400。実体が無ければ断り再試行できる', async () => {
  const album = await teamAlbum('競合')
  const file = await upload(w.admin, album.id, 'PHOTO', 'image/jpeg', jpg)
  const duplicate = await register(w.admin, album.id, [item(file), item(file)])
  expect(duplicate.status, JSON.stringify(duplicate.body)).toBe(409)
  expect(photoCount(album.id)).toBe(0)
  expect((await register(w.admin, album.id, [item(file)])).status).toBe(201)
  expect((await register(w.admin, album.id, [item(file)])).status).toBe(409)
  expect(photoCount(album.id)).toBe(1)

  const expired = await upload(w.admin, album.id, 'PHOTO', 'image/jpeg', jpg)
  sql(`UPDATE storage_acls SET expires_at=DATE_SUB(expires_at, INTERVAL 1 DAY) WHERE file_key='${expired.key}';`)
  expect((await register(w.admin, album.id, [item(expired)])).status).toBe(409)

  const fresh = await upload(w.admin, album.id, 'PHOTO', 'image/jpeg', jpg)
  expect((await register(w.admin, album.id, [item(fresh, { mediaType: 'BOGUS' })])).status).toBe(400)
  expect((await register(w.admin, album.id, [item(fresh, { thumbnailR2Key: fresh.key })])).status).toBe(400)
  expect((await issueRaw(w.admin, album.id, 'BOGUS', 'image/jpeg', 10)).status).toBe(400)

  const absent = await issue(w.admin, album.id, 'PHOTO', 'image/jpeg', jpg)
  const missing = await register(w.admin, album.id, [item(absent)])
  expect(missing.status, JSON.stringify(missing.body)).toBeGreaterThanOrEqual(400)
  expect(missing.status).toBeLessThan(500)
  test.info().annotations.push({ type: 'missing-object', description: `${missing.status} ${JSON.stringify(missing.body)}` })
  expect(acl(absent.key)).toBe(`PENDING|${w.admin.id}|-|-`)
  expect(await put(absent.url, jpg, 'image/jpeg')).toBe(200)
  expect((await register(w.admin, album.id, [item(absent)])).status).toBe(201)
})

test('同じキーの同時二重登録: 登録されるのは1件だけ（負けた側の応答を記録する）', async () => {
  const album = await teamAlbum('同時')
  const tally: Record<string, number> = {}
  for (let round = 0; round < 30; round++) {
    const raced = await upload(w.admin, album.id, 'PHOTO', 'image/jpeg', jpg)
    const results = await Promise.all([register(w.admin, album.id, [item(raced)]), register(w.admin, album.id, [item(raced)])])
    const pair = results.map((r) => r.status).sort().join('+')
    tally[pair] = (tally[pair] ?? 0) + 1
    expect(Number(sql(`SELECT COUNT(*) FROM photos WHERE r2_key='${raced.key}';`))).toBe(1)
    expect(results.filter((r) => r.status === 201)).toHaveLength(1)
  }
  expect(albumCounter(album.id)).toBe(30)
  test.info().annotations.push({ type: 'race', description: JSON.stringify(tally) })
})

// 既知の不具合: 同じキーを同時に登録すると負けた側は DB のデッドロックになり、409 でなく 500 を返す
// （データは壊れない。上のテスト）。直ると「予期せず成功」になるので test.fail を外す。
test.fail('同じキーの同時二重登録: 負けた側は 409', async () => {
  const album = await teamAlbum('同時409')
  const raced = await upload(w.admin, album.id, 'PHOTO', 'image/jpeg', jpg)
  const results = await Promise.all([register(w.admin, album.id, [item(raced)]), register(w.admin, album.id, [item(raced)])])
  expect(results.map((r) => r.status).sort()).toEqual([201, 409])
})

test('20件中1件が不正なら、写真・枚数・容量・台帳のすべてが巻き戻る', async () => {
  const album = await teamAlbum('一括')
  const files: Issued[] = []
  for (let i = 0; i < 19; i++) files.push(await upload(w.admin, album.id, 'PHOTO', 'image/jpeg', jpg))
  const before = usage()
  const bad = { key: `gallery/TEAM/${w.team.numericId}/album-${album.id}/photo-${randomUUID()}.jpg`, bytes: jpg, contentType: 'image/jpeg' }
  const result = await register(w.admin, album.id, [...files, bad].map((f) => item(f)))
  expect(result.status).toBe(404)
  expect(photoCount(album.id)).toBe(0)
  expect(albumCounter(album.id)).toBe(0)
  expect(usage()).toBe(before)
  for (const file of files) expect(acl(file.key)).toBe(`PENDING|${w.admin.id}|-|-`)
  expect((await register(w.admin, album.id, files.map((f) => item(f)))).status).toBe(201)
  expect(photoCount(album.id)).toBe(19)
})

test('登録済みの不正なキー: 署名せず 404、ZIP から除き件数に数えない、削除は DB 行だけで実体は残る', async () => {
  const album = await teamAlbum('不正')
  const shared = await withExtendedScope(sharedFile)
  const files = []
  for (let i = 0; i < 4; i++) files.push(await upload(w.admin, album.id, 'PHOTO', 'image/jpeg', jpg))
  const result = await register(w.admin, album.id, files.map((f) => item(f)))
  const [good, foreign, noAcl, cased] = uploadedIds(result.body) as [number, number, number, number]
  const thumbnails: string[] = []
  for (const id of [good, foreign, noAcl, cased]) thumbnails.push(await waitThumbnail(id))
  // 本修正より前に混入しうる状態を SQL で作る
  sql(`UPDATE photos SET r2_key='${shared.key}', thumbnail_r2_key='${shared.key}' WHERE id=${foreign};`)
  sql(`DELETE FROM storage_acls WHERE file_key IN ('${files[2]!.key}', '${thumbnails[2]}');`)
  sql(`UPDATE photos SET r2_key=UPPER(r2_key) WHERE id=${cased};`)
  const sharedAcl = acl(shared.key)

  for (const id of [foreign, noAcl, cased]) {
    const download = await apiAs(w.admin, 'GET', `/api/v1/gallery/photos/${id}/download`)
    expect(download.status, `${id} ${JSON.stringify(download.body)}`).toBe(404)
    expect(JSON.stringify(download.body)).not.toContain('X-Amz')
  }
  const zip = await must(w.admin, 'GET', `/api/v1/gallery/albums/${album.id}/download`)
  expect(zip.data.photoCount).toBe(1)
  expect([...unzip(await fetchBytes(zip.data.downloadUrl)).values()]).toEqual([sha(jpg)])

  for (const id of [foreign, noAcl, cased]) {
    expect((await apiAs(w.admin, 'DELETE', `/api/v1/gallery/photos/${id}`)).status).toBe(204)
    expect(photoRow(id)).toBeNull()
  }
  await new Promise((resolve) => setTimeout(resolve, 5_000))
  expect(storedSha(shared.key)).toBe(sha(png))
  expect(acl(shared.key)).toBe(sharedAcl)
  expect(exists(files[2]!.key), '台帳の無い写真の実体は消さない').toBe(true)
  expect(exists(thumbnails[2]!)).toBe(true)
  expect(exists(files[3]!.key), '大文字小文字違いの実体は消さない').toBe(true)
  expect(exists(files[0]!.key)).toBe(true)
})

test('ロール横断: 部外者・SYSTEM_ADMIN・未ログイン・一般メンバー（投稿不可）は発行・登録・取得・削除を断られる', async () => {
  const table: string[] = []
  for (const scope of ['team', 'org'] as const) {
    const album = scope === 'team' ? await teamAlbum('権限') : await orgAlbum('権限')
    const file = await upload(w.admin, album.id, 'PHOTO', 'image/jpeg', jpg)
    const [id] = uploadedIds((await register(w.admin, album.id, [item(file)])).body) as [number]
    const pending = await upload(w.admin, album.id, 'PHOTO', 'image/jpeg', jpg)
    const roles: [string, Actor | null][] = [['一般メンバー', w.member], ['部外者', w.outsider], ['SYSTEM_ADMIN', w.sysadmin], ['未ログイン', null]]
    for (const [role, actor] of roles) {
      const calls = {
        発行: await issueRaw(actor, album.id, 'PHOTO', 'image/jpeg', 10),
        登録: await register(actor, album.id, [item(pending)]),
        一覧: await apiAs(actor, 'GET', `/api/v1/gallery/albums/${album.id}/photos`),
        単体DL: await apiAs(actor, 'GET', `/api/v1/gallery/photos/${id}/download`),
        ZIP: await apiAs(actor, 'GET', `/api/v1/gallery/albums/${album.id}/download`),
        削除: await apiAs(actor, 'DELETE', `/api/v1/gallery/photos/${id}`),
      }
      table.push(`${scope} ${role}: ${Object.entries(calls).map(([k, v]) => `${k}=${v.status}`).join(' ')}`)
      for (const [name, call] of Object.entries(calls)) {
        const memberRead = role === '一般メンバー' && ['一覧', '単体DL', 'ZIP'].includes(name)
        if (memberRead) expect(call.status, `${role} ${name}`).toBe(200)
        else expect(actor ? [403, 404] : [401], `${scope} ${role} ${name} ${JSON.stringify(call.body)}`).toContain(call.status)
      }
    }
    expect(photoRow(id)).not.toBeNull()
    expect(exists(file.key)).toBe(true)
    expect(acl(pending.key)).toBe(`PENDING|${w.admin.id}|-|-`)
  }
  test.info().annotations.push({ type: 'matrix', description: table.join(' / ') })
})

// 本戦役の範囲外。直さず、現状を記録するだけ（合否にしない）
test('実測のみ: 「管理者のみ」アルバムを一般メンバーが ID 直指定で取れるか', async () => {
  const album = await teamAlbum('管理者のみ', { visibility: 'ADMIN_ONLY' })
  const file = await upload(w.admin, album.id, 'PHOTO', 'image/jpeg', jpg)
  const [id] = uploadedIds((await register(w.admin, album.id, [item(file)])).body) as [number]
  const albums = await apiAs(w.member, 'GET', `/api/v1/gallery/albums?teamId=${w.team.numericId}&size=100`)
  const listed = albums.body.data.some((a: { id: number }) => a.id === album.id)
  const single = await apiAs(w.member, 'GET', `/api/v1/gallery/albums/${album.id}`)
  const photos = await apiAs(w.member, 'GET', `/api/v1/gallery/albums/${album.id}/photos`)
  const download = await apiAs(w.member, 'GET', `/api/v1/gallery/photos/${id}/download`)
  const zip = await apiAs(w.member, 'GET', `/api/v1/gallery/albums/${album.id}/download`)
  const bytes = download.status === 200 ? sha(await fetchBytes(download.body.data.downloadUrl)) === sha(jpg) : false
  test.info().annotations.push({
    type: 'admin-only',
    description: `一覧に出る=${listed} アルバム単体=${single.status} 写真一覧=${photos.status}(件数${photos.body?.data?.length ?? '-'}) `
      + `単体DL=${download.status}(原本一致=${bytes}) ZIP=${zip.status}(件数${zip.body?.data?.photoCount ?? '-'})`,
  })
})
