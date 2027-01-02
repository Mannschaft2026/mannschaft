/**
 * CMP-261227-2202（写真ギャラリーのキー保護・欠席連絡の添付停止）の実機E2E 共通土台。
 *
 * 前提: 検証専用の BE / FE / MySQL / Valkey / MinIO。ストレージはモックせず、署名 URL へ実際に PUT / GET する。
 * 実体の有無とバイト列は MinIO コンテナ内の mc で確かめる。
 */
import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import {
  API, RUN, apiAs, createActor, createTeam, createOrg, joinAsMember, must, refreshActorToken, sql,
  type Actor, type ApiBody, type Scope,
} from './n1p1-world'

export const LEDGER = 'tests/e2e/.auth/cmp261227-2202-assets.json'
const MINIO = process.env.CMP2202_MINIO_CONTAINER ?? ''
const BUCKET = process.env.CMP2202_BUCKET ?? 'mannschaft-storage'
export const EXTENDED_KEY = 'FEATURE_EXTENDED_SCOPE_ENABLED'

function mc(args: string): Buffer {
  if (!MINIO) throw new Error('CMP2202_MINIO_CONTAINER が未指定（専用 MinIO が前提）')
  const script = `export PATH="$PATH:/opt/bitnami/minio-client/bin"; mc alias set v http://localhost:9000 "$MINIO_ROOT_USER" "$MINIO_ROOT_PASSWORD" >/dev/null && mc ${args}`
  return execFileSync('docker', ['exec', MINIO, 'sh', '-c', script], { stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 64 * 1024 * 1024 })
}

/** キーは引用して渡す（検証で使うキーは英数字・ハイフン・スラッシュ・ドットのみ）。 */
const target = (key: string) => {
  if (!/^[A-Za-z0-9/_.-]+$/.test(key)) throw new Error(`想定外のキー: ${key}`)
  return `'v/${BUCKET}/${key}'`
}
export function exists(key: string): boolean {
  try {
    mc(`stat ${target(key)} >/dev/null 2>&1`)
    return true
  }
  catch {
    return false
  }
}
export const sha = (bytes: Buffer | Uint8Array) => createHash('sha256').update(bytes).digest('hex')
export const storedSha = (key: string) => sha(mc(`cat ${target(key)}`))

export async function put(url: string, bytes: Buffer, contentType: string): Promise<number> {
  const response = await fetch(url, { method: 'PUT', headers: { 'content-type': contentType }, body: new Uint8Array(bytes) })
  return response.status
}
export async function fetchBytes(url: string): Promise<Buffer> {
  const response = await fetch(url)
  if (!response.ok) throw new Error(`GET ${response.status}`)
  return Buffer.from(await response.arrayBuffer())
}

export function unzip(bytes: Buffer): Map<string, string> {
  const dir = mkdtempSync(path.join(tmpdir(), 'cmp2202-'))
  try {
    const file = path.join(dir, 'a.zip')
    writeFileSync(file, bytes)
    // 空の ZIP は unzip が非 0 で終わるので、終端レコードだけかを先に見る
    if (bytes.length <= 22) return new Map()
    const script = 'import sys,zipfile,hashlib\nz=zipfile.ZipFile(sys.argv[1])\n[print(hashlib.sha256(z.read(n)).hexdigest()+"\\t"+n) for n in z.namelist()]'
    const out = execFileSync('python3', ['-I', '-c', script, file], { encoding: 'utf8' }).trim()
    return new Map(out.split('\n').filter(Boolean).map((line) => {
      const [hash, name] = line.split('\t')
      return [name!, hash!]
    }))
  }
  finally {
    rmSync(dir, { recursive: true, force: true })
  }
}

export interface Album { id: number }
export async function createAlbum(
  admin: Actor,
  scope: { teamId?: number, organizationId?: number },
  title: string,
  options: { allowMemberUpload?: boolean, visibility?: string, allowDownload?: boolean } = {},
): Promise<Album> {
  const body = await must(admin, 'POST', '/api/v1/gallery/albums', {
    ...scope, title, allowMemberUpload: false, allowDownload: true, ...options,
  })
  return { id: body.data.id }
}

export type Media = 'PHOTO' | 'VIDEO' | 'THUMBNAIL'
export interface Issued { key: string, url: string, bytes: Buffer, contentType: string }

export const issueRaw = (actor: Actor | null, albumId: number, mediaType: string, contentType: string, fileSize: number) =>
  apiAs(actor, 'POST', `/api/v1/gallery/albums/${albumId}/media/upload-url`, { mediaType, contentType, fileSize })

export async function issue(actor: Actor, albumId: number, mediaType: Media, contentType: string, bytes: Buffer): Promise<Issued> {
  const result = await issueRaw(actor, albumId, mediaType, contentType, bytes.length)
  if (result.status !== 200) throw new Error(`発行失敗 ${result.status} ${JSON.stringify(result.body)}`)
  return { key: result.body.data.fileKey, url: result.body.data.uploadUrl, bytes, contentType }
}

/** 発行して実際に PUT まで行う。 */
export async function upload(actor: Actor, albumId: number, mediaType: Media, contentType: string, bytes: Buffer): Promise<Issued> {
  const issued = await issue(actor, albumId, mediaType, contentType, bytes)
  const status = await put(issued.url, bytes, contentType)
  if (status !== 200) throw new Error(`PUT 失敗 ${status}`)
  return issued
}

export const item = (file: Pick<Issued, 'key' | 'bytes' | 'contentType'>, extra: Record<string, unknown> = {}) => ({
  r2Key: file.key, originalFilename: 'photo.jpg', fileSize: file.bytes.length, contentType: file.contentType, ...extra,
})
export const register = (actor: Actor | null, albumId: number, photos: unknown[]) =>
  apiAs(actor, 'POST', `/api/v1/gallery/albums/${albumId}/photos`, { photos })

export interface PhotoRow { r2Key: string, thumbnailKey: string, contentType: string }
export function photoRow(id: number): PhotoRow | null {
  const out = sql(`SELECT r2_key, IFNULL(thumbnail_r2_key,''), content_type FROM photos WHERE id=${Number(id)};`)
  if (!out) return null
  const [r2Key, thumbnailKey, contentType] = out.split('\t')
  return { r2Key: r2Key!, thumbnailKey: thumbnailKey ?? '', contentType: contentType ?? '' }
}
/** 台帳の行（状態と束縛先）。無ければ空文字。 */
export const acl = (key: string) =>
  sql(`SELECT CONCAT_WS('|', status, owner_id, IFNULL(attachment_binding_type,'-'), IFNULL(attachment_binding_key,'-')) FROM storage_acls WHERE BINARY file_key='${key.replace(/'/g, '')}';`)

export interface World {
  admin: Actor
  member: Actor
  outsider: Actor
  sysadmin: Actor
  team: Scope
  otherTeam: Scope
  org: Scope
}

/** 管理者・一般メンバー・部外者（他チームの管理者）・SYSTEM_ADMIN を毎回作る。 */
export async function buildWorld(prefix: string): Promise<World> {
  const admin = await createActor(`${prefix}admin`)
  const member = await createActor(`${prefix}member`)
  const outsider = await createActor(`${prefix}outsider`)
  const sysadmin = await createActor(`${prefix}sys`)
  sql(`INSERT INTO user_roles (user_id, role_id, created_at, updated_at) VALUES (${sysadmin.id}, 1, NOW(), NOW());`)
  await refreshActorToken(sysadmin)
  const team = await createTeam(admin, `${prefix} team ${RUN}`, 'MEMBERS_AND_ABOVE', LEDGER)
  const otherTeam = await createTeam(outsider, `${prefix} other ${RUN}`, 'MEMBERS_AND_ABOVE', LEDGER)
  const org = await createOrg(admin, `${prefix} org ${RUN}`, 'PRIVATE', LEDGER)
  await joinAsMember('teams', admin, team.slug, member)
  await joinAsMember('organizations', admin, org.slug, member)
  return { admin, member, outsider, sysadmin, team, otherTeam, org }
}

export async function setExtendedScope(sysadmin: Actor, open: boolean): Promise<void> {
  await must(sysadmin, 'PUT', `/api/v1/system-admin/feature-flags/${EXTENDED_KEY}`, { isEnabled: open })
}
export const extendedScopeOpen = () => sql(`SELECT is_enabled FROM feature_flags WHERE flag_key='${EXTENDED_KEY}';`) === '1'

export interface FamilyWorld { guardian: Actor, student: Actor, teacher: Actor, team: Scope }
/** 保護者（チームに所属しない）とケア対象の児童（学級チームの MEMBER）、担任（学級の ADMIN）。 */
export async function buildFamily(prefix: string): Promise<FamilyWorld> {
  const teacher = await createActor(`${prefix}teacher`)
  const guardian = await createActor(`${prefix}guardian`)
  const student = await createActor(`${prefix}student`)
  const team = await createTeam(teacher, `${prefix} class ${RUN}`, 'MEMBERS_AND_ABOVE', LEDGER)
  sql(`UPDATE teams SET template='CLASS' WHERE id=${team.numericId};`)
  await joinAsMember('teams', teacher, team.slug, student)
  sql(`INSERT INTO user_care_links (care_recipient_user_id, watcher_user_id, care_category, relationship, status, invited_by, created_by, confirmed_at)
       VALUES (${student.id}, ${guardian.id}, 'MINOR', 'PARENT', 'ACTIVE', 'ADMIN', ${teacher.id}, NOW());`)
  return { guardian, student, teacher, team }
}

export const today = () => new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Tokyo' }).format(new Date())
export const noticeCount = (teamId: number) => Number(sql(`SELECT COUNT(*) FROM family_attendance_notices WHERE team_id=${teamId};`))

/** 作成したスコープと利用者を API で後始末する（論理削除）。失敗はまとめて返す。 */
export async function cleanup(owners: { actor: Actor, path: string }[], actors: Actor[]): Promise<string[]> {
  const failed: string[] = []
  for (const { actor, path: target_ } of owners) {
    const { status } = await apiAs(actor, 'DELETE', target_)
    if (status !== 204) failed.push(`${target_} -> ${status}`)
  }
  for (const actor of actors) {
    const { status } = await apiAs(actor, 'DELETE', '/api/v1/users/me', { currentPassword: actor.password })
    if (status !== 200) failed.push(`${actor.label} -> ${status}`)
  }
  return failed
}

export { API, RUN, apiAs, must, sql, type Actor, type ApiBody }
