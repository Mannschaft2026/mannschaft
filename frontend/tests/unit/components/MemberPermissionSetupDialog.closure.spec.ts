/**
 * S8（陣 A4-7 T8b。CMP-261217-2355）: 初期設定ダイアログは GET の表示版を保持して PUT に添え、
 * 開閉が変わった・画面が古い・閉鎖（409／400／403）を受けたら取り直す。
 */
import { defineComponent } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import MemberPermissionSetupDialog from '~/components/MemberPermissionSetupDialog.vue'
import { apiError, requireMatch, respond, type FakeRequest, type ServerView } from '../helpers/extendedScopeApi'

const boundary = vi.hoisted(() => ({
  api: vi.fn(),
  success: vi.fn(),
  error: vi.fn(),
  warn: vi.fn(),
  getAnonymousFlags: vi.fn(),
}))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({
  getAnonymousFlags: boundary.getAnonymousFlags,
  getPublicFlags: vi.fn(),
}))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useNotification', () => () => ({
  success: boundary.success,
  error: boundary.error,
  warn: boundary.warn,
  info: vi.fn(),
}))

const DialogStub = defineComponent({
  props: { visible: { type: Boolean, default: false } },
  template: '<section v-if="visible" data-testid="member-permission-setup"><slot /><slot name="footer" /></section>',
})

const server = { view: 'CLOSED' as ServerView, saved: [] as unknown[], rejectOnce: null as null | [number, string] }
const names = () => server.view === 'CLOSED'
  ? ['MANAGE_SCHEDULES', 'MANAGE_POSTS']
  : ['MANAGE_SCHEDULES', 'MANAGE_FILES', 'MANAGE_POSTS']

function install() {
  boundary.api.mockImplementation(async (_url: string, options?: FakeRequest) => {
    if (options?.method === 'PUT') {
      if (server.rejectOnce) {
        const [status, code] = server.rejectOnce
        server.rejectOnce = null
        throw apiError(status, code)
      }
      requireMatch(server.view, options)
      server.saved.push(options.body)
      return {}
    }
    return respond(server.view, options, {
      data: { permissions: names().map(name => ({ name, enabled: false, inherited: true })) },
    })
  })
  boundary.getAnonymousFlags.mockImplementation(async () => [
    { flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: server.view === 'OPEN' },
  ])
}

async function mountDialog() {
  const wrapper = await mountSuspended(MemberPermissionSetupDialog, {
    props: { scopeType: 'TEAM', scopeId: 10, slug: 'team-a', roleName: 'ADMIN' },
    global: { stubs: { Dialog: DialogStub, NuxtLink: true } },
  })
  await flushPromises()
  return wrapper
}

const switches = (w: Awaited<ReturnType<typeof mountDialog>>) => w.findAllComponents({ name: 'ToggleSwitch' })
async function clickSave(w: Awaited<ReturnType<typeof mountDialog>>) {
  await w.findAllComponents({ name: 'Button' })
    .find(button => button.props('label') === 'scopeGuide.setup.save')!.trigger('click')
  await flushPromises()
}
const puts = () => boundary.api.mock.calls.filter(([, o]) => (o as FakeRequest | undefined)?.method === 'PUT')

describe('MemberPermissionSetupDialog の表示版（S8）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    sessionStorage.clear()
    server.saved = []
    server.rejectOnce = null
    install()
    useFeatureFlagStore().closureState = 'unknown'
  })

  it.each([['CLOSED', 2], ['OPEN', 3]] as const)('%s は %i 件で、取得時の表示版を添えて保存できる', async (view, count) => {
    server.view = view
    const wrapper = await mountDialog()
    expect(switches(wrapper)).toHaveLength(count)
    await clickSave(wrapper)
    expect((puts()[0]![1] as FakeRequest).headers).toEqual({ 'X-Extended-Scope-View': view })
    expect(server.saved).toHaveLength(1)
    expect(boundary.success).toHaveBeenCalledWith('scopeGuide.setup.saved')
  })

  it.each([['CLOSED', 'OPEN', 3], ['OPEN', 'CLOSED', 2]] as const)(
    '取得 %s → 保存時 %s は 409 で保存されず、%i 件に取り直す', async (from, to, count) => {
      server.view = from
      const wrapper = await mountDialog()
      server.view = to
      await clickSave(wrapper)
      expect(server.saved).toHaveLength(0)
      expect(switches(wrapper)).toHaveLength(count)
      expect(boundary.warn).toHaveBeenCalledWith('extended_scope.reloaded')
      expect(boundary.error).not.toHaveBeenCalled()
      expect(useFeatureFlagStore().closureState).toBe(to === 'OPEN' ? 'open' : 'closed')
    })

  it.each([[409, 'FEATURE_GATE_002'], [400, 'FEATURE_GATE_003'], [403, 'FEATURE_GATE_001']] as const)(
    '%i %s を受けたら取り直す', async (status, code) => {
      server.view = 'CLOSED'
      const wrapper = await mountDialog()
      const before = boundary.api.mock.calls.length
      server.rejectOnce = [status, code]
      await clickSave(wrapper)
      expect(boundary.api.mock.calls.length).toBe(before + 2)
      expect(boundary.warn).toHaveBeenCalledWith('extended_scope.reloaded')
      expect(server.saved).toHaveLength(0)
      expect(wrapper.find('[data-testid="member-permission-setup"]').exists()).toBe(true)
    })

  it('スコープ切替の後は、古い応答の表示版を使わない', async () => {
    let finishOld!: () => void
    server.view = 'CLOSED'
    boundary.api.mockImplementationOnce((_url: string, options?: FakeRequest) => new Promise((resolve) => {
      finishOld = () => resolve(respond('OPEN', options, {
        data: { permissions: [{ name: 'MANAGE_FILES', enabled: false, inherited: true }] },
      }))
    }))
    const wrapper = await mountDialog()
    await wrapper.setProps({ scopeId: 11, slug: 'team-b' })
    await flushPromises()
    finishOld()
    await flushPromises()
    expect(switches(wrapper)).toHaveLength(2)
    await clickSave(wrapper)
    expect((puts()[0]![1] as FakeRequest).headers).toEqual({ 'X-Extended-Scope-View': 'CLOSED' })
    expect((puts()[0]![1] as FakeRequest).query).toEqual({ scopeType: 'TEAM', scopeId: 11 })
  })
})

/**
 * 陣 A4-7 T12（CMP-261217-2355）: 注記は開放中だけ「料金」に触れる従来の文言（scopeGuide.setup.note）を出し、
 * 閉鎖中・未取得・取得失敗（と BE の表示版が CLOSED のとき）は範囲外の語を含まない閉鎖用の文言にする。
 */
describe('MemberPermissionSetupDialog の注記（範囲外の語）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    sessionStorage.clear()
    server.saved = []
    server.rejectOnce = null
    install()
  })

  const noteText = (w: Awaited<ReturnType<typeof mountDialog>>) => w.get('[data-testid="member-permission-setup-note"]').text()

  it('開放中（公開フラグが open・表示版 OPEN）は従来の注記を出す', async () => {
    server.view = 'OPEN'
    useFeatureFlagStore().closureState = 'open'
    const wrapper = await mountDialog()
    expect(noteText(wrapper)).toContain('scopeGuide.setup.note')
    expect(noteText(wrapper)).not.toContain('scopeGuide.setup.note_closed')
  })

  it.each(['closed', 'unknown'] as const)('公開フラグが %s なら閉鎖用の注記を出す', async (state) => {
    server.view = 'CLOSED'
    useFeatureFlagStore().closureState = state
    boundary.getAnonymousFlags.mockRejectedValue(new Error('network'))
    const wrapper = await mountDialog()
    expect(noteText(wrapper)).toContain('scopeGuide.setup.note_closed')
  })

  it('公開フラグが open でも、BE の表示版が CLOSED なら閉鎖用の注記を出す', async () => {
    server.view = 'CLOSED'
    useFeatureFlagStore().closureState = 'open'
    boundary.getAnonymousFlags.mockRejectedValue(new Error('network'))
    const wrapper = await mountDialog()
    expect(noteText(wrapper)).toContain('scopeGuide.setup.note_closed')
  })
})
