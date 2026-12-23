import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ref } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useRecruitmentCreateAccess } from './useRecruitmentCreateAccess'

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
