import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { ref } from 'vue'
import ShiftPublishErrorDialog from './ShiftPublishErrorDialog.vue'

const mocks = vi.hoisted(() => ({
  getAllMembers: vi.fn(),
  loadPermissions: vi.fn(),
  handleApiError: vi.fn(),
  isAdmin: { value: true },
}))
mockNuxtImport('useTeamApi', () => () => ({ getAllMembers: mocks.getAllMembers }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.handleApiError }))
// 判定本体は useShiftPermission（別 spec で検証済み）。導線は管理操作の権限（canManageShift）を持つ人にだけ出す。
mockNuxtImport('useShiftPermission', () => () => ({
  canManageShift: mocks.isAdmin,
  loadPermissions: mocks.loadPermissions,
}))

const body = () => document.body.textContent ?? ''

describe('ShiftPublishErrorDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    mocks.isAdmin = ref(true) as unknown as { value: boolean }
    mocks.loadPermissions.mockResolvedValue({ ok: true })
    mocks.getAllMembers.mockResolvedValue({ data: [{ userId: 7, displayName: '山田太郎' }] })
  })

  it('時給未設定の対象者名と勤務日を一覧表示し、ADMIN には設定画面への導線を出す', async () => {
    await mountSuspended(ShiftPublishErrorDialog, {
      props: {
        info: {
          kind: 'hourlyRateMissing',
          missing: [
            { userId: 7, slotDate: '2026-11-20' },
            { userId: 8, slotDate: '2026-11-21' },
          ],
        },
        teamSlug: 'team-12',
      },
    })
    await flushPromises()
    expect(body()).toContain('山田太郎')
    expect(body()).toContain('2026/11/20')
    expect(body()).toContain('8')
    expect(document.querySelector('[data-testid="shift-publish-error-settings-link"]')).not.toBeNull()
  })

  it.each([
    ['ja', '2026/12/15, 2027/01/02'],
    ['en', '12/15/2026, 01/02/2027'],
    ['zh', '2026/12/15, 2027/01/02'],
    ['ko', '2026. 12. 15., 2027. 01. 02.'],
    ['es', '15/12/2026, 02/01/2027'],
    ['de', '15.12.2026, 02.01.2027'],
  ] as const)('%s の勤務日を重複なく暦日順に表示する', async (locale, expected) => {
    const i18n = useNuxtApp().$i18n
    const original = i18n.locale.value
    try {
      await i18n.setLocale(locale)
      await mountSuspended(ShiftPublishErrorDialog, {
        props: {
          info: {
            kind: 'hourlyRateMissing',
            missing: [
              { userId: 7, slotDate: '2027-01-02' },
              { userId: 7, slotDate: '2026-12-15' },
              { userId: 7, slotDate: '2027-01-02' },
            ],
          },
          teamSlug: 'team-12',
        },
      })
      await flushPromises()

      const rows = document.querySelectorAll('[data-testid="shift-publish-error-missing-list"] li')
      expect(rows).toHaveLength(1)
      expect(rows[0]?.textContent).toBe(`山田太郎: ${expected}`)
    } finally {
      await i18n.setLocale(original)
    }
  })

  it('シフト管理の権限（ADMIN / MANAGE_SHIFTS 付き副管理者）が無ければ設定画面への導線を出さない', async () => {
    mocks.isAdmin = ref(false) as unknown as { value: boolean }
    await mountSuspended(ShiftPublishErrorDialog, {
      props: {
        info: { kind: 'hourlyRateMissing', missing: [{ userId: 7, slotDate: '2026-11-20' }] },
        teamSlug: 'team-12',
      },
    })
    await flushPromises()
    expect(document.querySelector('[data-testid="shift-publish-error-settings-link"]')).toBeNull()
  })

  it('名簿の取得に失敗したらエラーを通知し、ID 表示で一覧は残す', async () => {
    const err = new Error('boom')
    mocks.getAllMembers.mockRejectedValue(err)
    await mountSuspended(ShiftPublishErrorDialog, {
      props: {
        info: { kind: 'hourlyRateMissing', missing: [{ userId: 7, slotDate: '2026-11-20' }] },
        teamSlug: 'team-12',
      },
    })
    await flushPromises()
    expect(mocks.handleApiError).toHaveBeenCalledWith(err)
    expect(document.querySelector('[data-testid="shift-publish-error-missing-list"]')).not.toBeNull()
  })

  it('409 は読み込み直しの案内を出し、名簿を取得しない', async () => {
    await mountSuspended(ShiftPublishErrorDialog, {
      props: { info: { kind: 'conflict' }, teamSlug: 'team-12' },
    })
    await flushPromises()
    expect(document.querySelector('[data-testid="shift-publish-error-conflict"]')).not.toBeNull()
    expect(mocks.getAllMembers).not.toHaveBeenCalled()
  })
})

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (error: Error) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}
const missing = { kind: 'hourlyRateMissing' as const, missing: [{ userId: 7, slotDate: '2026-11-20' }] }
const link = () => document.querySelector('[data-testid="shift-publish-error-settings-link"]')

describe('表示の切り替え', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    mocks.isAdmin = ref(true) as unknown as { value: boolean }
    mocks.loadPermissions.mockResolvedValue({ ok: true })
    mocks.getAllMembers.mockResolvedValue({ data: [{ userId: 7, displayName: '旧名簿' }] })
  })

  it.each([null, { kind: 'conflict' as const }])('閉鎖・競合後の遅延エラーを通知しない', async (next) => {
    const old = deferred<{ data: { userId: number; displayName: string }[] }>()
    mocks.getAllMembers.mockReturnValueOnce(old.promise)
    const wrapper = await mountSuspended(ShiftPublishErrorDialog, { props: { info: missing, teamSlug: 'a' } })
    await wrapper.setProps({ info: next })
    old.reject(new Error('古いエラー'))
    await flushPromises()
    expect(mocks.handleApiError).not.toHaveBeenCalled()
    expect(mocks.loadPermissions).not.toHaveBeenCalled()
  })

  it('チーム切り替え後に古い名簿が遅れて届いても新しい名簿を保つ', async () => {
    const old = deferred<{ data: { userId: number; displayName: string }[] }>()
    mocks.getAllMembers.mockReturnValueOnce(old.promise).mockResolvedValueOnce({ data: [{ userId: 7, displayName: '新名簿' }] })
    const wrapper = await mountSuspended(ShiftPublishErrorDialog, { props: { info: missing, teamSlug: 'a' } })
    await wrapper.setProps({ teamSlug: 'b' })
    await flushPromises()
    old.resolve({ data: [{ userId: 7, displayName: '遅延名簿' }] })
    await flushPromises()
    expect(body()).toContain('新名簿')
    expect(body()).not.toContain('遅延名簿')
  })

  it('再表示の取得失敗では旧名と旧権限のリンクを使わない', async () => {
    const permission = deferred<{ ok: boolean; error?: Error }>()
    const wrapper = await mountSuspended(ShiftPublishErrorDialog, { props: { info: missing, teamSlug: 'a' } })
    await flushPromises()
    expect(body()).toContain('旧名簿')
    expect(link()).not.toBeNull()
    await wrapper.setProps({ info: null })
    const rosterError = new Error('名簿失敗')
    const permissionError = new Error('権限失敗')
    mocks.getAllMembers.mockRejectedValueOnce(rosterError)
    mocks.loadPermissions.mockReturnValueOnce(permission.promise)
    await wrapper.setProps({ info: missing })
    await flushPromises()
    expect(body()).not.toContain('旧名簿')
    expect(document.querySelector('[data-testid="shift-publish-error-missing-list"] li span')?.textContent).toContain('7')
    expect(link()).toBeNull()
    expect(mocks.handleApiError).toHaveBeenCalledTimes(1)
    expect(mocks.handleApiError).toHaveBeenCalledWith(rosterError)
    permission.resolve({ ok: false, error: permissionError })
    await flushPromises()
    expect(link()).toBeNull()
    expect(mocks.handleApiError).toHaveBeenCalledTimes(2)
    expect(mocks.handleApiError).toHaveBeenCalledWith(permissionError)
  })

  it('情報とチームを同時に切り替えると新しい組み合わせだけを取得する', async () => {
    const wrapper = await mountSuspended(ShiftPublishErrorDialog, { props: { info: null, teamSlug: 'a' } })
    await wrapper.setProps({ info: missing, teamSlug: 'b' })
    await flushPromises()
    expect(mocks.getAllMembers).toHaveBeenCalledTimes(1)
    expect(mocks.getAllMembers).toHaveBeenCalledWith('b')
  })

  it('古い権限取得の失敗は表示切り替え後に通知しない', async () => {
    const permission = deferred<{ ok: boolean; error?: Error }>()
    mocks.loadPermissions.mockReturnValueOnce(permission.promise)
    const wrapper = await mountSuspended(ShiftPublishErrorDialog, { props: { info: missing, teamSlug: 'a' } })
    await flushPromises()
    await wrapper.setProps({ info: null })
    permission.resolve({ ok: false, error: new Error('古い権限エラー') })
    await flushPromises()
    expect(mocks.handleApiError).not.toHaveBeenCalled()
  })
})
