import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { ref } from 'vue'
import Page from '~/pages/organizations/[slug]/tournaments/[tId]/index.vue'

const allowed = ref(true)
const resolved = ref(true)
const canManage = ref(true)
const createDivision = vi.fn()
const error = vi.fn()
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'org', tId: '4' } }))
mockNuxtImport('useOrganizationApi', () => () => ({ getTeamsInOrg: vi.fn() }))
mockNuxtImport('useRoleAccess', () => () => ({ isAdminOrDeputy: allowed, canManageScope: canManage, roleResolved: resolved, loadPermissions: vi.fn() }))
mockNuxtImport('useTournamentApi', () => () => ({
  getTournament: vi.fn().mockResolvedValue({ data: { content: { name: '大会' }, structure: {} } }),
  getDivisions: vi.fn().mockResolvedValue({ data: [] }),
  getParticipants: vi.fn().mockResolvedValue({ data: [] }),
  getEntrySummary: vi.fn().mockResolvedValue({ data: { summary: [] } }),
  createDivision,
}))
mockNuxtImport('useNotification', () => () => ({ error, success: vi.fn() }))

async function mountPage() {
  const wrapper = await mountSuspended(Page)
  await flushPromises()
  return wrapper
}
async function open(wrapper: Awaited<ReturnType<typeof mountPage>>) {
  await wrapper.get('[data-testid="division-create-open"]').trigger('click')
  await flushPromises()
}
async function fill(value: string) {
  const input = document.querySelector<HTMLInputElement>('[data-testid="division-name"]')!
  input.value = value
  input.dispatchEvent(new Event('input', { bubbles: true }))
  await flushPromises()
}
async function submit() {
  ;(document.querySelector('[data-testid="division-create-submit"]') as HTMLElement).click()
  await flushPromises()
}

describe('大会詳細の部門追加', () => {
  beforeEach(() => {
    allowed.value = true
    resolved.value = true
    canManage.value = true
    createDivision.mockReset().mockResolvedValue({ data: { id: 7, name: '一般' } })
    error.mockReset()
  })
  it('権限未解決または拒否では入口を出さない', async () => {
    resolved.value = false
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="division-create-open"]').exists()).toBe(false)
    resolved.value = true
    canManage.value = false
    await flushPromises()
    expect(wrapper.find('[data-testid="division-create-open"]').exists()).toBe(false)
  })
  it('ダイアログ表示後に権限が未解決または拒否になれば送信しない', async () => {
    const wrapper = await mountPage()
    await open(wrapper)
    await fill('一般')
    const form = document.querySelector('form')!
    resolved.value = false
    form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }))
    resolved.value = true
    canManage.value = false
    form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }))
    expect(createDivision).not.toHaveBeenCalled()
  })
  it('取消後に開き直すと古い入力エラーを消す', async () => {
    const wrapper = await mountPage()
    await open(wrapper)
    await submit()
    expect(document.querySelector('[role="alert"]')?.textContent).toBe('This field is required')
    const form = document.querySelector('[data-testid="division-name"]')!.closest('form')!
    form.querySelector<HTMLButtonElement>('button[type="button"]')!.click()
    await flushPromises()
    await open(wrapper)
    expect(document.querySelector('[role="alert"]')).toBeNull()
  })
  it('空白と100文字超を送らず、100文字を送る', async () => {
    const wrapper = await mountPage()
    await open(wrapper)
    await fill('   ')
    await submit()
    expect(createDivision).not.toHaveBeenCalled()
    await fill('a'.repeat(101))
    await submit()
    expect(createDivision).not.toHaveBeenCalled()
    await fill('a'.repeat(100))
    await submit()
    expect(createDivision).toHaveBeenCalledWith('org', 4, { name: 'a'.repeat(100) })
  })
  it('失敗後は入力を保持して再試行し、成功後は新部門を選ぶ', async () => {
    createDivision.mockRejectedValueOnce(new Error('failed'))
    const wrapper = await mountPage()
    await open(wrapper)
    await fill('一般')
    await submit()
    expect(error).toHaveBeenCalled()
    expect(document.querySelector<HTMLInputElement>('[data-testid="division-name"]')?.value).toBe('一般')
    await submit()
    expect(createDivision).toHaveBeenCalledTimes(2)
    expect(wrapper.get('[data-testid="tournament-division-tab-7"]').text()).toContain('一般')
    expect(wrapper.get('[data-testid="tournament-division-tab-7"]').attributes('aria-selected')).toBe('true')
  })
  it('送信中の二重送信を防ぐ', async () => {
    let finish!: (value: unknown) => void
    createDivision.mockImplementation(() => new Promise(resolve => { finish = resolve }))
    const wrapper = await mountPage()
    await open(wrapper)
    await fill('一般')
    await submit()
    await submit()
    expect(createDivision).toHaveBeenCalledTimes(1)
    finish({ data: { id: 7, name: '一般' } })
    await flushPromises()
  })
})
