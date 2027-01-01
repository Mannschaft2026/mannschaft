import type { SafetyCheck, SafetyCheckResults, SafetyResponder, SafetyUnrespondedUser } from '~/types/safety'

/**
 * 安否確認 API（F03.6）の擬似サーバー。CMP-261226-0027。
 *
 * 画面が期待する形ではなく、**BE が実際に受け付ける要求・返す応答の形**だけを再現する。
 *  - チーム・組織の詳細は numericId と正式名（basicInfo.name）を返し、見られない人には 404
 *  - `POST /safety-checks` の scopeId は数値（Long）。slug など数値でない値は 400
 *  - 一覧・詳細の `SafetyCheckResponse` に responseStats は無い（totalTargetCount / respondedCount / myResponse）
 *  - respondedCount は管理者にだけ返し、一般メンバーには null
 *  - 結果は safetyCheckId・各件数・responses。未回答者は別の `GET /{id}/unresponded`
 *  - 値の無い項目は省略せず null。日時は閲覧者の時間帯のオフセット付き（LocalDateTimeTimezoneSerializer）
 *  - 退会して氏名を消した回答者の displayName は空文字
 *  - 未回答者は「発動時点の在籍者」のうち未回答の人。発動後の加入者（targets に居ない回答者）は含めない
 *  - 前回のリマインドから5分以内の再送は 409 SAFETY_011。他スコープの一覧は 403
 *  - GUEST（在籍行が残っていても）は一覧 403 SAFETY_010・個別の安否確認への操作はすべて 404 SAFETY_001
 *  - 閲覧者が入っていないスコープの安否確認は、詳細・回答・results / unresponded / respond/bulk / remind / close のすべてが
 *    404 SAFETY_001（存在しない ID と同じ応答。CMP-261226-0028）
 *  - 同じスコープの一般メンバーの results / unresponded / respond/bulk / remind / close / 発動は 403
 *  - respond/bulk は items（1〜100件。userId・status 必須、message は200字まで）が要る。無い・空などの不備は、
 *    認可や ID の有無より先に 400 COMMON_001（BulkRespondRequest の検証）
 *  - respond/bulk は 201 で、登録できた回答だけの配列を返す（対象者でない人・回答済みの人は飛ばす）
 */
export type FakeStatus = 'SAFE' | 'NEED_SUPPORT' | 'OTHER'
export interface FakeAnswer { userId: number, status: FakeStatus, message: string | null }
export interface FakeCheck {
  id: number
  scopeType: string
  scopeId: number
  title: string
  message: string | null
  isDrill: boolean
  status: 'ACTIVE' | 'CLOSED'
  /** 発動時点の在籍者。 */
  targets: number[]
  answers: FakeAnswer[]
  /** 直前（5分以内）にリマインドを送ったか。 */
  recentlyReminded?: boolean
  /** 閲覧者が入っていないスコープ（他チームなど）の安否確認か。 */
  foreign?: boolean
}
interface BulkItem { userId: number, status: string, message?: string }
export interface FakeCall { method: string, path: string, body?: Record<string, unknown> }

export const NUMERIC_SCOPE_ID = 42
export const ME = 1
export const NAMES: Record<number, string> = { 1: '自分 太郎', 2: '山田 花子', 3: '田中 次郎', 4: '鈴木 一郎', 5: '後から 加入' }
const RESPONDED_AT = '2026-05-08T10:05:00+09:00'

export class FakeApiError extends Error {
  constructor(public statusCode: number, code: string) {
    super(`HTTP ${statusCode} ${code}`)
    this.name = 'FetchError'
    this.data = { error: { code, message: `BE の日本語の文言（${code}）` } }
  }

  data: { error: { code: string, message: string } }
}

export function createSafetyCheckServer() {
  const state = {
    role: 'ADMIN' as 'ADMIN' | 'DEPUTY_ADMIN' | 'MEMBER' | 'SUPPORTER' | 'GUEST',
    checks: [] as FakeCheck[],
    calls: [] as FakeCall[],
    /** 明示の GUEST ロールを持つか。在籍行も残っていれば role（権限 API の表示上のロール）は MEMBER になる。 */
    guest: false,
    /** チーム・組織の正式名。 */
    scopeNames: { teams: '青空FC', organizations: '青空協会' } as Record<'teams' | 'organizations', string>,
    /** 閲覧者がチーム・組織の詳細を見られるか。 */
    scopeVisible: true,
    /** 応答の前に割り込む。例外を投げれば失敗、Promise を返せば遅延になる。 */
    before: undefined as undefined | ((call: FakeCall) => void | Promise<void>),
  }
  const isAdmin = () => state.role === 'ADMIN' || state.role === 'DEPUTY_ADMIN'
  const requireAdmin = () => {
    if (!isAdmin()) throw new FakeApiError(403, 'COMMON_002')
  }
  /** BulkRespondRequest の検証（Controller の認可より先に働く）。 */
  const requireBulkItems = (items: unknown): BulkItem[] => {
    const valid = Array.isArray(items) && items.length >= 1 && items.length <= 100
      && items.every((i: Partial<BulkItem>) => typeof i.userId === 'number' && !!i.status?.trim() && (i.message?.length ?? 0) <= 200)
    if (!valid) throw new FakeApiError(400, 'COMMON_001')
    return items as BulkItem[]
  }
  const find = (id: number) => {
    const check = state.checks.find(c => c.id === id)
    if (!check) throw new FakeApiError(404, 'SAFETY_001')
    return check
  }

  function toResponse(check: FakeCheck) {
    const mine = check.answers.find(a => a.userId === ME)
    return {
      id: check.id,
      scopeType: check.scopeType,
      scopeId: check.scopeId,
      title: check.title,
      message: check.message || null,
      isDrill: check.isDrill,
      status: check.status,
      totalTargetCount: check.targets.length,
      createdBy: 9,
      createdAt: '2026-05-08T10:00:00+09:00',
      reminderIntervalMinutes: null,
      closedAt: check.status === 'CLOSED' ? '2026-05-08T12:00:00+09:00' : null,
      closedBy: check.status === 'CLOSED' ? 9 : null,
      respondedCount: isAdmin() ? check.answers.length : null,
      myResponse: mine ? { status: mine.status, message: mine.message, respondedAt: RESPONDED_AT } : null,
    } satisfies SafetyCheck
  }

  const waiting = (check: FakeCheck) => check.targets.filter(id => !check.answers.some(a => a.userId === id))

  function toResults(check: FakeCheck) {
    const count = (status: FakeStatus) => check.answers.filter(a => a.status === status).length
    return {
      safetyCheckId: check.id,
      totalTargetCount: check.targets.length,
      respondedCount: check.answers.length,
      safeCount: count('SAFE'),
      needSupportCount: count('NEED_SUPPORT'),
      otherCount: count('OTHER'),
      unrespondedCount: waiting(check).length,
      responses: check.answers.map((a, index) => ({
        id: check.id * 100 + index,
        safetyCheckId: check.id,
        userId: a.userId,
        displayName: NAMES[a.userId] ?? '',
        avatarUrl: null,
        status: a.status,
        message: a.message,
        messageSource: null,
        gpsShared: false,
        gpsLatitude: null,
        gpsLongitude: null,
        respondedAt: RESPONDED_AT,
      } satisfies SafetyResponder)),
    } satisfies SafetyCheckResults
  }

  function respondTo(method: string, path: string, query: URLSearchParams, body: Record<string, unknown> = {}): unknown {
    if (/\/(teams|organizations)\/[^/]+\/me\/permissions$/.test(path)) return { data: { roleName: state.role, permissions: [] } }
    const scope = path.match(/\/(teams|organizations)\/[^/]+$/)
    if (scope) {
      if (!state.scopeVisible) throw new FakeApiError(404, 'COMMON_003')
      return { data: { id: 'x', numericId: NUMERIC_SCOPE_ID, basicInfo: { name: state.scopeNames[scope[1] as 'teams' | 'organizations'] } } }
    }

    if (path === '/api/v1/safety-checks' && method === 'POST') {
      requireAdmin()
      if (typeof body.scopeId !== 'number' || !body.title || !body.scopeType) throw new FakeApiError(400, 'COMMON_001')
      const check: FakeCheck = {
        id: 900 + state.checks.length, scopeType: String(body.scopeType), scopeId: body.scopeId, title: String(body.title),
        message: (body.message as string | undefined) ?? null, isDrill: body.isDrill === true, status: 'ACTIVE', targets: [1, 2, 3], answers: [],
      }
      state.checks.unshift(check)
      return { data: toResponse(check) }
    }
    if (path === '/api/v1/safety-checks') {
      if (!/^\d+$/.test(query.get('scopeId') ?? '')) throw new FakeApiError(400, 'COMMON_001')
      if (query.get('scopeId') !== String(NUMERIC_SCOPE_ID) || state.guest) throw new FakeApiError(403, 'SAFETY_010')
      const data = state.checks.filter(c => c.scopeType === query.get('scopeType')).map(toResponse)
      return { data, meta: { page: 0, size: 20, total: data.length, totalPages: 1 } }
    }

    const matched = path.match(/^\/api\/v1\/safety-checks\/(\d+)(?:\/([\w/]+))?$/)
    if (!matched) throw new Error(`想定外の API: ${method} ${path}`)
    const bulkItems = matched[2] === 'respond/bulk' ? requireBulkItems(body.items) : []
    const check = find(Number(matched[1]))
    if (state.guest || check.foreign) throw new FakeApiError(404, 'SAFETY_001')
    switch (matched[2]) {
      case undefined: return { data: toResponse(check) }
      case 'results': requireAdmin(); return { data: toResults(check) }
      case 'unresponded':
        requireAdmin()
        return {
          data: waiting(check).map(userId => ({ userId, displayName: NAMES[userId] ?? '', avatarUrl: null } satisfies SafetyUnrespondedUser)),
        }
      case 'remind':
        requireAdmin()
        if (check.status === 'CLOSED') throw new FakeApiError(409, 'SAFETY_002')
        if (check.recentlyReminded) throw new FakeApiError(409, 'SAFETY_011')
        check.recentlyReminded = true
        return undefined
      case 'close':
        requireAdmin()
        if (check.status === 'CLOSED') throw new FakeApiError(409, 'SAFETY_002')
        check.status = 'CLOSED'
        return { data: toResponse(check) }
      case 'respond/bulk': {
        requireAdmin()
        if (check.status === 'CLOSED') throw new FakeApiError(409, 'SAFETY_002')
        const added: FakeAnswer[] = []
        for (const item of bulkItems) {
          if (!check.targets.includes(item.userId) || [...check.answers, ...added].some(a => a.userId === item.userId)) continue
          if (!['SAFE', 'NEED_SUPPORT', 'OTHER'].includes(item.status)) throw new FakeApiError(400, 'SAFETY_004')
          added.push({ userId: item.userId, status: item.status as FakeStatus, message: item.message ?? null })
        }
        check.answers.push(...added)
        return {
          data: added.map((a, index) => ({ id: index + 1, safetyCheckId: check.id, ...a, messageSource: null, gpsShared: false, gpsLatitude: null, gpsLongitude: null, respondedAt: RESPONDED_AT })),
        }
      }
      case 'respond': {
        if (check.status === 'CLOSED') throw new FakeApiError(409, 'SAFETY_002')
        if (check.answers.some(a => a.userId === ME)) throw new FakeApiError(409, 'SAFETY_003')
        if (!['SAFE', 'NEED_SUPPORT', 'OTHER'].includes(String(body.status))) throw new FakeApiError(400, 'SAFETY_004')
        const answer: FakeAnswer = { userId: ME, status: body.status as FakeStatus, message: (body.message as string | undefined) ?? null }
        check.answers.push(answer)
        return { data: { id: 1, safetyCheckId: check.id, ...answer, messageSource: null, gpsShared: false, gpsLatitude: null, gpsLongitude: null, respondedAt: RESPONDED_AT } }
      }
      default: throw new Error(`想定外の API: ${method} ${path}`)
    }
  }

  async function api(rawUrl: string, options: { method?: string, body?: Record<string, unknown> } = {}) {
    const url = new URL(rawUrl, 'http://localhost')
    const call: FakeCall = { method: options.method ?? 'GET', path: url.pathname, body: options.body }
    state.calls.push(call)
    await state.before?.(call)
    return respondTo(call.method, url.pathname, url.searchParams, options.body)
  }

  return { state, api }
}
