import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ref } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useRecruitmentCreateAccess } from './useRecruitmentCreateAccess'
import { RECRUITMENT_MANAGE_PERSONAS, RECRUITMENT_STALE_ADMIN } from '../../tests/fixtures/recruitmentManagePersonas'

/**
 * 募集作成権限の判定（CMP-261005-2105 ⑧）。AC-8 / AC-9 / AC-10 / AC-24。
 * useRoleAccess（実物）+ useApi（モック）で、取得中・取得失敗・スコープ遷移の合成結果を固定する。
 */
const { api } = vi.hoisted(() => ({ api: vi.fn() }))
mockNuxtImport('useApi', () => () => api)

type Perm = { roleName: string, permissions: string[] }
function deferred<T>() {
  let resolve: (v: T) => void = () => {}
  let reject: (e: unknown) => void = () => {}
  const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}
const ok = (p: Perm) => ({ data: p })
const ADMIN = { roleName: 'ADMIN', permissions: ['MANAGE_RECRUITMENTS'] }
const DEPUTY_WITH = { roleName: 'DEPUTY_ADMIN', permissions: ['MANAGE_RECRUITMENTS'] }
const DEPUTY_WITHOUT = { roleName: 'DEPUTY_ADMIN', permissions: ['MANAGE_CONTENT'] }
const MEMBER = { roleName: 'MEMBER', permissions: [] }

beforeEach(() => { api.mockReset() })

describe('useRecruitmentCreateAccess（CMP-261005-2105 ⑧）', () => {
  it('AC-8: MANAGE_RECRUITMENTS 保有（ADMIN・付与済み DEPUTY）だけ allowed、権限なし DEPUTY・MEMBER は denied', async () => {
    for (const [perm, expected] of [[ADMIN, 'allowed'], [DEPUTY_WITH, 'allowed'], [DEPUTY_WITHOUT, 'denied'], [MEMBER, 'denied']] as const) {
      api.mockResolvedValueOnce(ok(perm))
      const access = useRecruitmentCreateAccess('team', ref('a'))
      await access.reload()
      expect(access.state.value).toBe(expected)
    }
  })

  it('AC-24: 組織スコープでも同じ判定で /organizations の権限を引く', async () => {
    api.mockResolvedValueOnce(ok(DEPUTY_WITHOUT))
    const access = useRecruitmentCreateAccess('organization', ref('o'))
    await access.reload()
    expect(api).toHaveBeenCalledWith('/api/v1/organizations/o/me/permissions')
    expect(access.state.value).toBe('denied')
  })

  it('AC-9: 取得前・取得中は loading（許可にも権限不足にも倒さない）', async () => {
    const d = deferred<{ data: Perm }>()
    api.mockReturnValueOnce(d.promise)
    const access = useRecruitmentCreateAccess('team', ref('a'))
    expect(access.state.value).toBe('loading')
    const p = access.reload()
    expect(access.state.value).toBe('loading')
    d.resolve(ok(ADMIN))
    await p
    expect(access.state.value).toBe('allowed')
  })

  it('AC-9: 取得失敗は権限不足と区別した error になり、再取得で復旧する', async () => {
    api.mockRejectedValueOnce(new Error('boom'))
    const access = useRecruitmentCreateAccess('team', ref('a'))
    await access.reload()
    expect(access.state.value).toBe('error')
    api.mockResolvedValueOnce(ok(ADMIN))
    await access.reload()
    expect(access.state.value).toBe('allowed')
  })

  it('AC-9: 許可を得た後の再取得中は loading に戻り、完了後に再び判定される（両スコープ）', async () => {
    for (const scope of ['team', 'organization'] as const) {
      api.mockResolvedValueOnce(ok(ADMIN))
      const access = useRecruitmentCreateAccess(scope, ref('a'))
      await access.reload()
      expect(access.state.value).toBe('allowed')
      const d = deferred<{ data: Perm }>()
      api.mockReturnValueOnce(d.promise)
      const p = access.reload()
      expect(access.state.value).toBe('loading')
      d.resolve(ok(MEMBER))
      await p
      expect(access.state.value).toBe('denied')
    }
  })

  for (const scope of ['team', 'organization'] as const) {
    it(`AC-10/24: ${scope}: A（作成可）から B（権限なし）へ遷移した瞬間に A の権限を捨てる`, async () => {
      const slug = ref('a')
      api.mockResolvedValueOnce(ok(ADMIN))
      const access = useRecruitmentCreateAccess(scope, slug)
      await access.reload()
      expect(access.state.value).toBe('allowed')
      const b = deferred<{ data: Perm }>()
      api.mockReturnValueOnce(b.promise)
      slug.value = 'b'
      expect(access.state.value).toBe('loading')
      b.resolve(ok(MEMBER))
      await vi.waitFor(() => expect(access.state.value).toBe('denied'))
    })

    it(`AC-10/24: ${scope}: A の遅延応答が B の後に返っても B の判定を上書きしない`, async () => {
      const slug = ref('a')
      const a = deferred<{ data: Perm }>()
      api.mockReturnValueOnce(a.promise)
      const access = useRecruitmentCreateAccess(scope, slug)
      void access.reload()
      api.mockResolvedValueOnce(ok(MEMBER))
      slug.value = 'b'
      await vi.waitFor(() => expect(access.state.value).toBe('denied'))
      a.resolve(ok(ADMIN))
      await new Promise(r => setTimeout(r, 0))
      expect(access.state.value).toBe('denied')
    })
  }
})

/**
 * CMP-261217-1436: 判定は BE の募集管理の門と同じ値（me/permissions の canManageRecruitments）を使う。
 * 権限の一覧に MANAGE_RECRUITMENTS があっても、門が通さない人（在籍を失ってロールだけ残る ADMIN）は許可しない。
 * 返さない旧 BE だけ MANAGE_RECRUITMENTS の保有で代用する（上の AC-8 のとおり）。
 */
describe('useRecruitmentCreateAccess: BE の門の値（CMP-261217-1436）', () => {
  const cases = [...RECRUITMENT_MANAGE_PERSONAS, RECRUITMENT_STALE_ADMIN]
  for (const scope of ['team', 'organization'] as const) {
    for (const persona of cases) {
      it(`${scope}: ${persona.label} は ${persona.manage ? 'allowed' : 'denied'}`, async () => {
        api.mockResolvedValueOnce({ data: persona.permissions })
        const access = useRecruitmentCreateAccess(scope, ref('a'))
        await access.reload()
        expect(access.state.value).toBe(persona.manage ? 'allowed' : 'denied')
        expect(access.access.canManageRecruitments.value).toBe(persona.manage)
      })
    }
  }

  it('A（管理可）から B へ遷移した瞬間に A の値を捨て、B の取得前は不可', async () => {
    const slug = ref('a')
    api.mockResolvedValueOnce({ data: RECRUITMENT_MANAGE_PERSONAS[0]!.permissions })
    const access = useRecruitmentCreateAccess('team', slug)
    await access.reload()
    expect(access.access.canManageRecruitments.value).toBe(true)
    api.mockReturnValueOnce(new Promise(() => {}))
    slug.value = 'b'
    expect(access.access.canManageRecruitments.value).toBe(false)
  })

  it('取得失敗は不可（error）', async () => {
    api.mockRejectedValueOnce(new Error('boom'))
    const access = useRecruitmentCreateAccess('team', ref('a'))
    await access.reload()
    expect(access.state.value).toBe('error')
    expect(access.access.canManageRecruitments.value).toBe(false)
  })
})
