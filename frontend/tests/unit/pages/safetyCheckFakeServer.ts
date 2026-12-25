import type { components } from '~/types/generated'

/**
 * 安否確認 API（F03.6）の擬似サーバー。CMP-261225-1334。
 *
 * 画面が期待する形ではなく、**BE が実際に受け付ける要求・返す応答の形**だけを再現する。
 *  - `POST /safety-checks` の scopeId は数値（Long）。slug など数値でない値は 400
 *  - 一覧・詳細の `SafetyCheckResponse` に responseStats は無い（totalTargetCount / respondedCount / myResponse）
 *  - respondedCount は管理者にだけ返し、一般メンバーには null
 *  - 結果は safetyCheckId・各件数・responses。未回答者は別の `GET /{id}/unresponded`
 *  - 一般メンバーの results / unresponded / remind / close / 発動は 403
 */
type Schemas = components['schemas']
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
  targets: number[]
  answers: FakeAnswer[]
}
export interface FakeCall { method: string, path: string, body?: Record<string, unknown> }

export const NUMERIC_SCOPE_ID = 42
export const ME = 1
export const NAMES: Record<number, string> = { 1: '自分 太郎', 2: '山田 花子', 3: '田中 次郎', 4: '鈴木 一郎' }

export class FakeApiError extends Error {
  constructor(public statusCode: number, code: string) {
    super(`HTTP ${statusCode} ${code}`)
    this.name = 'FetchError'
    this.data = { error: { code, message: code } }
  }

  data: { error: { code: string, message: string } }
}

export function createSafetyCheckServer() {
  const state = {
    role: 'ADMIN' as 'ADMIN' | 'DEPUTY_ADMIN' | 'MEMBER' | 'GUEST',
    checks: [] as FakeCheck[],
    calls: [] as FakeCall[],
    /** 応答の前に割り込む。例外を投げれば失敗、Promise を返せば遅延になる。 */
    before: undefined as undefined | ((call: FakeCall) => void | Promise<void>),
  }
  const isAdmin = () => state.role === 'ADMIN' || state.role === 'DEPUTY_ADMIN'
  const requireAdmin = () => {
    if (!isAdmin()) throw new FakeApiError(403, 'COMMON_002')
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
      message: check.message ?? undefined,
      isDrill: check.isDrill,
      status: check.status,
      totalTargetCount: check.targets.length,
      createdBy: 9,
      createdAt: '2026-05-08T10:00:00',
      closedAt: check.status === 'CLOSED' ? '2026-05-08T12:00:00' : undefined,
      respondedCount: isAdmin() ? check.answers.length : null,
      myResponse: mine ? { status: mine.status, message: mine.message, respondedAt: '2026-05-08T10:05:00' } : null,
    } satisfies Schemas['SafetyCheckResponse'] & Record<string, unknown>
  }

  function toResults(check: FakeCheck) {
    const count = (status: FakeStatus) => check.answers.filter(a => a.status === status).length
    return {
      safetyCheckId: check.id,
      totalTargetCount: check.targets.length,
      respondedCount: check.answers.length,
      safeCount: count('SAFE'),
      needSupportCount: count('NEED_SUPPORT'),
      otherCount: count('OTHER'),
      unrespondedCount: check.targets.length - check.answers.length,
      responses: check.answers.map((a, index) => ({
        id: check.id * 100 + index,
        safetyCheckId: check.id,
        userId: a.userId,
        displayName: NAMES[a.userId]!,
        avatarUrl: null,
        status: a.status,
        message: a.message ?? undefined,
        respondedAt: '2026-05-08T10:05:00',
      })),
    } satisfies Schemas['SafetyCheckResultsResponse']
  }

  function respondTo(method: string, path: string, query: URLSearchParams, body: Record<string, unknown> = {}): unknown {
    if (/\/(teams|organizations)\/[^/]+\/me\/permissions$/.test(path)) return { data: { roleName: state.role, permissions: [] } }
    if (/\/(teams|organizations)\/[^/]+$/.test(path)) return { data: { id: 'x', numericId: NUMERIC_SCOPE_ID } }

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
      if (query.get('scopeId') !== String(NUMERIC_SCOPE_ID)) throw new FakeApiError(400, 'COMMON_001')
      const data = state.checks.filter(c => c.scopeType === query.get('scopeType')).map(toResponse)
      return { data, meta: { page: 0, size: 20, total: data.length, totalPages: 1 } }
    }

    const matched = path.match(/^\/api\/v1\/safety-checks\/(\d+)(?:\/(\w+))?$/)
    if (!matched) throw new Error(`想定外の API: ${method} ${path}`)
    const check = find(Number(matched[1]))
    switch (matched[2]) {
      case undefined: return { data: toResponse(check) }
      case 'results': requireAdmin(); return { data: toResults(check) }
      case 'unresponded':
        requireAdmin()
        return {
          data: check.targets.filter(id => !check.answers.some(a => a.userId === id))
            .map(userId => ({ userId, displayName: NAMES[userId]!, avatarUrl: null } satisfies Schemas['UnrespondedUserResponse'] & Record<string, unknown>)),
        }
      case 'remind':
        requireAdmin()
        if (check.status === 'CLOSED') throw new FakeApiError(409, 'SAFETY_002')
        return undefined
      case 'close':
        requireAdmin()
        if (check.status === 'CLOSED') throw new FakeApiError(409, 'SAFETY_002')
        check.status = 'CLOSED'
        return { data: toResponse(check) }
      case 'respond': {
        if (check.status === 'CLOSED') throw new FakeApiError(409, 'SAFETY_002')
        if (check.answers.some(a => a.userId === ME)) throw new FakeApiError(409, 'SAFETY_003')
        if (!['SAFE', 'NEED_SUPPORT', 'OTHER'].includes(String(body.status))) throw new FakeApiError(400, 'SAFETY_004')
        const answer: FakeAnswer = { userId: ME, status: body.status as FakeStatus, message: (body.message as string | undefined) ?? null }
        check.answers.push(answer)
        return { data: { id: 1, safetyCheckId: check.id, ...answer, message: answer.message ?? undefined } satisfies Schemas['SafetyResponseResponse'] }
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
