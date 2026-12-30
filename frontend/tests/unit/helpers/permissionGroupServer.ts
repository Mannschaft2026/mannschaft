/**
 * 陣 A4-7 T8a（CMP-261217-2355）の spec 用の偽の BE（権限グループ）。表示版の契約（応答ヘッダ・要求ヘッダの照合）と、
 * 閉鎖中の応答（`restrictedByExtendedScope`・`retainedByExtendedScope`、T3b＋T11 後の名前の絞り込み）だけを再現する。
 */
import { apiError, requireMatch, respond, type FakeRequest, type ServerView } from './extendedScopeApi'

const OUT_OF_SCOPE = 'MANAGE_FILES'
const ALL_CATALOG = [
  { id: 2, name: 'MANAGE_SCHEDULES' },
  { id: 4, name: 'MANAGE_POSTS' },
  { id: 5, name: OUT_OF_SCOPE },
  // 現行の BE カタログは、閉鎖中もファイル以外の範囲外の権限を返す。
  { id: 6, name: 'MANAGE_SHIFTS' },
  { id: 7, name: 'MANAGE_RESERVATIONS' },
].map(item => ({ ...item, displayName: item.name, scope: 'TEAM', adminOnlyGrantable: false, assignableTargetRoles: ['DEPUTY_ADMIN', 'MEMBER'] }))

function failure(status: number | string): Error {
  // 文字列は useApi などが投げる、HTTP 応答を持たない例外のメッセージ。
  if (typeof status === 'string') return new Error(status)
  return status === 0
    ? Object.assign(new Error('fetch failed'), { name: 'FetchError' })
    : apiError(status, 'COMMON_999')
}

interface StoredGroup {
  id: number
  name: string
  targetRole: string
  permissions: string[]
}

export interface GroupWrite {
  url: string
  method: string
  body: unknown
  headers?: Record<string, string>
}

/**
 * BE の Bean Validation（`role/dto/PermissionGroupRequest`）の再現。name・targetRole は `@NotBlank`、permissionIds は
 * `@NotEmpty List<Long>`。targetRole は `PermissionGroupEntity.TargetRole`（DEPUTY_ADMIN / MEMBER）以外を Service が 400 にする。
 * 本文の形は BE の結合テスト（`AdminScopeControllersAuthzContractIT` の JSON_GROUP、`AdminControllerTest` の作成）と同じ。
 * Bean Validation は表示版の照合より先に働くので、不正な本文は照合に届かず 400 になる。
 */
function validatePermissionGroupBody(body: unknown): void {
  const { name, targetRole, permissionIds } = (body ?? {}) as Record<string, unknown>
  const valid = typeof name === 'string' && name.trim().length > 0
    && (targetRole === 'DEPUTY_ADMIN' || targetRole === 'MEMBER')
    && Array.isArray(permissionIds) && permissionIds.length > 0 && permissionIds.every(id => Number.isInteger(id))
  if (!valid) throw apiError(400, 'COMMON_001')
}

/** 権限グループの作成（POST）・更新（PATCH／PUT）。本文が PermissionGroupRequest の要求。 */
function takesGroupBody(url: string, method: string): boolean {
  if (method === 'POST') return /\/permission-groups$/.test(url)
  return (method === 'PUT' || method === 'PATCH') && /\/permission-groups\/\d+$/.test(url) && !url.includes('/members/')
}

export function createPermissionGroupServer() {
  const server = {
    view: 'CLOSED' as ServerView,
    /** T3b＋T11 後（閉鎖中は範囲外の名前を GET・カタログから消す）か。 */
    namesHidden: false,
    /** 閉鎖の対象にする範囲外の権限（試練ごとに増やせる）。 */
    closedPermissions: [OUT_OF_SCOPE] as string[],
    stored: [] as StoredGroup[],
    writes: [] as GroupWrite[],
    gets: { groups: 0, catalog: 0, members: 0 },
    /** 次の書き込みだけ失敗させる。 */
    rejectOnce: null as null | [number, string],
    /** GET の失敗（取り直しの失敗の再現）。 */
    failGroups: false,
    failCatalog: false,
    /** `failCatalog` のときの HTTP ステータス。 */
    catalogFailure: 500,
    /** 一覧の応答からグループの権限を欠く（未取得の再現）。 */
    omitPermissions: false,
    /** メンバー一覧が割当を返さない（null）利用者。 */
    unknownAssignments: [] as number[],
    /** カタログが正常応答で 0 件を返す（異常の再現）。 */
    emptyCatalog: false,
    /** 対象ロールが限られる権限など、試練ごとに足すカタログの項目。 */
    extraCatalog: [] as typeof ALL_CATALOG,
    /** 書き込みが届いた後の一覧 GET を失敗させる（送る直前の照合は成功させる）。 */
    failGroupsAfterWrite: false,
    /** `/me/permissions` が返す操作可否。 */
    canGrant: true,
    /** `/me/permissions` の失敗。 */
    failGrant: false,
    /** 公開フラグの取得の失敗。 */
    failFlags: false,
    /** カタログだけが返し続ける表示版（食い違いの再現）。 */
    catalogView: null as ServerView | null,
    /** 次の一覧 GET の応答を、この Promise が解決するまで保留する（表示版は要求時点）。 */
    holdGroups: null as null | Promise<void>,
    /** 次の書き込みの応答を、この Promise が解決するまで保留する（照合・拒否は解決後）。 */
    holdWrite: null as null | Promise<void>,
    /** メンバーの割当（userId → グループ ID）。割当の PUT が書き換え、メンバー一覧が返す。 */
    assignments: {} as Record<number, number[]>,
    /** 次のメンバー一覧 GET の応答を、この Promise が解決するまで保留する（内容は要求時点）。 */
    holdMembers: null as null | Promise<void>,
    /** メンバーのロール（userId → ロール。無ければ MEMBER）。 */
    roles: {} as Record<number, string>,
    /** メンバー一覧 GET の失敗。 */
    failMembers: false,
    /** `failGroups`・`failMembers` のときの HTTP ステータス（0 は応答の無い通信エラー）。 */
    groupsFailure: 500,
    membersFailure: 500 as number | string,
    /** 次の書き込みを反映してから失敗させる（結果が利用者に分からない）。 */
    applyThenFail: null as null | number | string,
    /** 書き込みが届いた後のメンバー一覧 GET を失敗させる。 */
    failMembersAfterWrite: false,
    /** メンバー一覧の総件数（null は返す行の数）。 */
    memberTotal: null as null | number,
    /** 削除の要求を保存内容と割当に反映する（既定は反映しない）。 */
    applyDeletes: false,
    /** 複製の要求を保存内容に反映する（既定は反映しない）。 */
    duplicateApplies: false,
    /** メンバー一覧の総ページ数（1 ページ分だけを返す偽の BE）。 */
    memberTotalPages: 1,
    reset() {
      server.view = 'CLOSED'
      server.namesHidden = false
      server.closedPermissions = [OUT_OF_SCOPE]
      server.stored = [
        { id: 1, name: '混在', targetRole: 'MEMBER', permissions: ['MANAGE_SCHEDULES', OUT_OF_SCOPE] },
        { id: 2, name: '範囲外だけ', targetRole: 'MEMBER', permissions: [OUT_OF_SCOPE] },
        { id: 3, name: '予定', targetRole: 'MEMBER', permissions: ['MANAGE_SCHEDULES'] },
      ]
      server.writes = []
      server.gets = { groups: 0, catalog: 0, members: 0 }
      server.rejectOnce = null
      server.failGroups = false
      server.failCatalog = false
      server.catalogFailure = 500
      server.omitPermissions = false
      server.unknownAssignments = []
      server.emptyCatalog = false
      server.extraCatalog = []
      server.failGroupsAfterWrite = false
      server.failFlags = false
      server.canGrant = true
      server.failGrant = false
      server.catalogView = null
      server.holdGroups = null
      server.holdWrite = null
      server.assignments = {}
      server.holdMembers = null
      server.failMembers = false
      server.groupsFailure = 500
      server.membersFailure = 500
      server.failMembersAfterWrite = false
      server.applyThenFail = null
      server.memberTotal = null
      server.roles = {}
      server.applyDeletes = false
      server.memberTotalPages = 1
      server.duplicateApplies = false
    },
    flags() {
      if (server.failFlags) throw new Error('flags unavailable')
      return [{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: server.view === 'OPEN' }]
    },
    async api(url: string, options?: FakeRequest) {
      const method = options?.method ?? 'GET'
      if (method !== 'GET') {
        if (server.failGroupsAfterWrite) server.failGroups = true
        if (server.failMembersAfterWrite) server.failMembers = true
        if (takesGroupBody(url, method)) validatePermissionGroupBody(options?.body)
        if (server.holdWrite) {
          const hold = server.holdWrite
          server.holdWrite = null
          await hold
        }
        if (server.rejectOnce) {
          const [status, code] = server.rejectOnce
          server.rejectOnce = null
          throw apiError(status, code)
        }
        requireMatch(server.view, options)
        server.writes.push({ url, method, body: options?.body, headers: options?.headers })
        // 更新と割当は保存内容に反映する（取り直した最新値で初期化することを確かめるため）。
        const assigned = url.match(/\/members\/(\d+)\/permission-groups$/)
        if (assigned) server.assignments[Number(assigned[1])] = (options?.body as { groupIds: number[] }).groupIds
        // 管理画面の割当追加は、ほかの割当を残して 1 件足す（BE の addUserPermissionGroup と同じ）。
        const added = url.match(/\/permission-groups\/(\d+)\/assign\/(\d+)$/)
        if (added) {
          const [, groupId, userId] = added.map(Number)
          server.assignments[userId!] = [...new Set([...(server.assignments[userId!] ?? []), groupId!])].sort((a, b) => a - b)
        }
        /** 作成・複製で追加したグループ（応答で ID を返す）。 */
        let created: { id: number } | null = null
        if (method === 'POST' && /\/permission-groups$/.test(url)) {
          created = { id: server.stored.length + 1 }
          const body = options?.body as { name: string, targetRole: string, permissionIds: number[] }
          server.stored.push({
            id: server.stored.length + 1,
            name: body.name,
            targetRole: body.targetRole,
            permissions: [...ALL_CATALOG, ...server.extraCatalog].filter(c => body.permissionIds.includes(c.id)).map(c => c.name),
          })
        }
        const copied = server.duplicateApplies && url.match(/\/permission-groups\/(\d+)\/duplicate$/)
        if (copied) {
          const source = server.stored.find(g => g.id === Number(copied[1]))!
          created = { id: server.stored.length + 1 }
          server.stored.push({ ...source, id: server.stored.length + 1, name: `${source.name} (コピー)` })
        }
        // 削除は保存内容と割当から外す。
        const removed = server.applyDeletes && method === 'DELETE' && url.match(/\/permission-groups\/(\d+)$/)
        if (removed) {
          const id = Number(removed[1])
          server.stored = server.stored.filter(g => g.id !== id)
          for (const [userId, ids] of Object.entries(server.assignments)) server.assignments[Number(userId)] = ids.filter(g => g !== id)
        }
        const updated = !assigned && server.stored.find(g => url.endsWith(`/permission-groups/${g.id}`))
        if (updated && (method === 'PATCH' || method === 'PUT')) {
          const body = options?.body as { name: string, targetRole: string, permissionIds: number[] }
          updated.name = body.name
          updated.targetRole = body.targetRole
          const sent = [...ALL_CATALOG, ...server.extraCatalog].filter(c => body.permissionIds.includes(c.id)).map(c => c.name)
          // T3b＋T11 後の BE（PermissionGroupService#updatePermissionGroup）と同じく、閉鎖の版で一致した更新は
          // 保存済みの範囲外の権限（名前が隠れて送れないもの）を合成して残す。
          const retained = server.namesHidden && server.view === 'CLOSED'
            ? updated.permissions.filter(name => server.closedPermissions.includes(name) && !sent.includes(name))
            : []
          updated.permissions = [...sent, ...retained]
        }
        if (server.applyThenFail !== null) {
          const status = server.applyThenFail
          server.applyThenFail = null
          throw failure(status)
        }
        return { data: created }
      }
      // 管理画面の操作可否の確認（CMP-261211-1354）。一覧の GET には数えない。
      if (url.endsWith('/me/permissions')) {
        if (server.failGrant) throw apiError(500, 'COMMON_999')
        return { data: { canGrantAdminOnlyPermissions: server.canGrant } }
      }
      if (url.startsWith('/api/v1/permissions')) {
        server.gets.catalog++
        if (server.failCatalog) throw failure(server.catalogFailure)
        const view = server.catalogView ?? server.view
        const hidden = server.namesHidden && view === 'CLOSED'
        return respond(view, options, { data: (server.emptyCatalog ? [] : [...ALL_CATALOG, ...server.extraCatalog]).filter(c => !hidden || !server.closedPermissions.includes(c.name)) })
      }
      if (/\/members(\/all)?(\?|$)/.test(url)) {
        server.gets.members++
        if (server.failMembers) throw failure(server.membersFailure)
        const data = Object.entries(server.assignments).map(([userId, ids]) => ({
          userId: Number(userId), displayName: `利用者${userId}`, roleName: server.roles[Number(userId)] ?? 'MEMBER', joinedAt: '2026-01-01T00:00:00Z', avatarUrl: null, permissionGroups: server.unknownAssignments.includes(Number(userId)) ? null : ids.map(id => ({ id, name: String(id) })),
        }))
        if (server.holdMembers) {
          const hold = server.holdMembers
          server.holdMembers = null
          await hold
        }
        return { data, meta: { page: 0, size: 20, total: server.memberTotal ?? data.length, totalPages: server.memberTotalPages } }
      }
      server.gets.groups++
      if (server.failGroups) throw failure(server.groupsFailure)
      const view = server.view
      const closed = view === 'CLOSED'
      const hidden = closed && server.namesHidden
      const data = server.stored.map(group => ({
        ...group,
        createdAt: '2026-01-01T00:00:00',
        memberCount: 0,
        permissions: server.omitPermissions ? undefined : group.permissions.filter(name => !hidden || !server.closedPermissions.includes(name)),
        restrictedByExtendedScope: closed && group.permissions.some(name => server.closedPermissions.includes(name)),
        retainedByExtendedScope: closed && !hidden ? group.permissions.filter(name => server.closedPermissions.includes(name)) : [],
      }))
      if (server.holdGroups) {
        const hold = server.holdGroups
        server.holdGroups = null
        await hold
      }
      return respond(view, options, { data })
    },
  }
  server.reset()
  return server
}
