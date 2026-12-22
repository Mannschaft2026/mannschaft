// @vitest-environment happy-dom
import { flushPromises, mount } from '@vue/test-utils'
import { computed, defineComponent, h } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import SignageManager from './SignageManager.vue'

const api = vi.hoisted(() => ({
  getScreens: vi.fn(), createScreen: vi.fn(), updateScreen: vi.fn(),
  getSlots: vi.fn(), getTokens: vi.fn(), addSlot: vi.fn(), issueToken: vi.fn(),
}))
mockNuxtImport('useSignageApi', () => () => api)
// 役割（CMP-261127-1814 ALIC-4）。BE の isAdminOrAbove（ADMIN/DEPUTY_ADMIN）に相当する canManageScope で出し分ける。
const role = vi.hoisted(() => ({ manage: true, resolved: true, failed: false }))
mockNuxtImport('useRoleAccess', () => () => ({
  canManageScope: computed(() => role.manage),
  roleResolved: computed(() => role.resolved),
  roleLoadFailed: computed(() => role.failed),
  loadPermissions: vi.fn().mockResolvedValue({ ok: true }),
}))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))
mockNuxtImport('useDatetime', () => () => ({ formatDateTime: (value: string) => value }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

const screen = {
  id: 1, scopeType: 'TEAM', scopeId: 42, name: '既存画面', description: null,
  layout: 'LANDSCAPE', defaultSlideDuration: 10, transitionEffect: 'FADE', isActive: true,
  createdAt: '2026-01-01T00:00:00',
}
const Button = defineComponent({
  props: ['label', 'type'],
  setup: (props, { attrs }) => () => h('button', { type: props.type ?? 'button', 'aria-label': attrs['aria-label'] }, props.label),
})
const Dialog = defineComponent({
  props: ['visible', 'header'],
  setup: (props, { slots }) => () => props.visible ? h('section', { 'data-header': props.header }, slots.default?.()) : null,
})
const Input = defineComponent({
  props: ['modelValue'], emits: ['update:modelValue'],
  setup: (props, { emit }) => () => h('input', {
    value: props.modelValue,
    onInput: (event: Event) => emit('update:modelValue', (event.target as HTMLInputElement).value),
  }),
})
// textarea の改行を保つため、Textarea は実 textarea で描く（input は改行を落とす）。
const TextareaStub = defineComponent({
  props: ['modelValue'], emits: ['update:modelValue'],
  setup: (props, { emit }) => () => h('textarea', {
    value: props.modelValue,
    onInput: (event: Event) => emit('update:modelValue', (event.target as HTMLTextAreaElement).value),
  }),
})
const Select = defineComponent({
  props: ['modelValue', 'options'], emits: ['update:modelValue'],
  setup: (props, { emit }) => () => h('select', {
    value: props.modelValue,
    onChange: (event: Event) => emit('update:modelValue', (event.target as HTMLSelectElement).value),
  }, props.options.map((option: { value: string; label: string }) => h('option', { value: option.value }, option.label))),
})
function render() {
  return mount(SignageManager, {
    props: { scopeType: 'TEAM', scopeId: 42, scopeSlug: 'my-team' },
    global: { stubs: {
      Button, Dialog, Select, InputText: Input, Textarea: TextareaStub, InputNumber: true, Message: { template: '<div><slot /></div>' },
      PageHeader: true, LoadingBounce: true, DashboardEmptyState: true, SectionCard: { template: '<div><slot /></div>' },
      Tag: true, DataTable: true, Column: true, DashboardErrorState: true, SecretIssuedDialog: true,
    } },
  })
}
beforeEach(() => {
  vi.clearAllMocks()
  role.manage = true
  role.resolved = true
  role.failed = false
  api.getScreens.mockResolvedValue({ data: [screen] })
  api.getSlots.mockResolvedValue({ data: [] })
  api.getTokens.mockResolvedValue({ data: [] })
  api.createScreen.mockResolvedValue({ data: screen })
  api.updateScreen.mockResolvedValue({ data: screen })
  api.addSlot.mockResolvedValue({ data: { id: 1 } })
  api.issueToken.mockResolvedValue({ data: { id: 1, token: 'unit-test-issued-token' } })
})

describe('サイネージ管理のBE enum契約', () => {
  it('発行クリックは選択した画面のIDと入力した端末名を送る', async () => {
    const wrapper = render()
    await flushPromises()
    await wrapper.findAll('button').find((button) => button.text() === 'signage.action.manage')!.trigger('click')
    await flushPromises()
    await wrapper.get('input[aria-label="secret_token.signage.device_name"]').setValue('受付端末')
    await wrapper.findAll('button').find((button) => button.text() === 'secret_token.signage.issue')!.trigger('click')
    await flushPromises()

    expect(api.issueToken).toHaveBeenCalledExactlyOnceWith(1, { name: '受付端末' })
  })

  it('BEが返すnameをトークン行の表示名として表示する', async () => {
    api.getTokens.mockResolvedValue({ data: [{
      id: 1, screenId: 1, name: '実DTOの端末名', isActive: true, allowedIps: [], expiredAt: null,
      createdAt: '2026-01-01T00:00:00',
    }] })
    const wrapper = render()
    await flushPromises()
    await wrapper.findAll('button').find((button) => button.text() === 'signage.action.manage')!.trigger('click')
    await flushPromises()

    expect(wrapper.find('p.text-sm.font-medium').text()).toBe('実DTOの端末名')
  })

  // 取得成功0件の既存表示を固定するcharacterization（初回からgreen）。
  it('画面一覧の取得成功0件では空表示と追加導線を表示する', async () => {
    api.getScreens.mockResolvedValueOnce({ data: [] })
    const wrapper = render()
    await flushPromises()

    expect(wrapper.findComponent({ name: 'DashboardEmptyState' }).exists()).toBe(true)
    expect(wrapper.findComponent({ name: 'DashboardErrorState' }).exists()).toBe(false)
    expect(wrapper.findAll('button').some((button) => button.text() === 'signage.add_screen')).toBe(true)
  })

  it('画面一覧403は未登録と区別し、再試行で成功した一覧を表示する', async () => {
    const failure = { statusCode: 403 }
    api.getScreens.mockRejectedValueOnce(failure)
    const wrapper = render()
    await flushPromises()

    const error = wrapper.findComponent({ name: 'DashboardErrorState' })
    expect(error.exists()).toBe(true)
    expect(error.props('error')).toEqual(failure)
    expect(wrapper.findComponent({ name: 'DashboardEmptyState' }).exists()).toBe(false)
    expect(wrapper.findAll('button').some((button) => button.text() === 'signage.add_screen')).toBe(false)
    await error.vm.$emit('retry')
    await flushPromises()
    expect(api.getScreens).toHaveBeenCalledTimes(2)
    expect(wrapper.text()).toContain('既存画面')
    expect(wrapper.findComponent({ name: 'DashboardErrorState' }).exists()).toBe(false)
  })

  it.each(['getSlots', 'getTokens'] as const)('%sの403は空表示と区別し、同じ取得を再試行できる', async (method) => {
    api[method].mockRejectedValueOnce({ statusCode: 403 })
    const wrapper = render()
    await flushPromises()
    await wrapper.findAll('button').find((button) => button.text() === 'signage.action.manage')!.trigger('click')
    await flushPromises()

    const error = wrapper.findComponent({ name: 'DashboardErrorState' })
    expect(error.exists()).toBe(true)
    expect(error.props('showRetry')).toBe(true)
    if (method === 'getTokens') expect(wrapper.text()).not.toContain('secret_token.signage.empty')
    else expect(wrapper.findComponent({ name: 'DataTable' }).exists()).toBe(false)
    await error.vm.$emit('retry')
    await flushPromises()
    expect(api[method]).toHaveBeenCalledTimes(2)
    expect(api[method]).toHaveBeenLastCalledWith(1)
    expect(wrapper.findComponent({ name: 'DashboardErrorState' }).exists()).toBe(false)
    if (method === 'getTokens') expect(wrapper.text()).toContain('secret_token.signage.empty')
    else expect(wrapper.findComponent({ name: 'DataTable' }).exists()).toBe(true)
  })

  it.each(['LANDSCAPE', 'PORTRAIT', 'STANDARD'])('レイアウト%sで作成でき、未対応transitionを選べない', async (layout) => {
    const wrapper = render()
    await flushPromises()
    await wrapper.findAll('button').find((button) => button.text() === 'signage.add_screen')!.trigger('click')
    await wrapper.find('input').setValue('新しい画面')
    const selects = wrapper.findAll('select')
    expect(selects[1]!.findAll('option').map((option) => option.element.value)).toEqual(['NONE', 'FADE', 'SLIDE'])
    expect(selects[0]!.element.value).toBe('LANDSCAPE')
    await selects[0]!.setValue(layout)
    await wrapper.find('form').trigger('submit')
    // VeeValidateのスキーマ検証はタイマーでまとめられるため、送信結果まで待つ。
    await vi.waitFor(() => {
      expect(api.createScreen).toHaveBeenCalledTimes(1)
      expect(api.createScreen).toHaveBeenCalledWith(expect.objectContaining({ layout, transitionEffect: 'FADE', scopeId: 42 }))
      expect(wrapper.find('form').exists()).toBe(false)
    })
  })

  it('既存LANDSCAPE画面を編集してそのまま保存できる', async () => {
    const wrapper = render()
    await flushPromises()
    await wrapper.findAll('button').find((button) => button.text() === 'signage.action.edit')!.trigger('click')
    await wrapper.find('form').trigger('submit')
    await vi.waitFor(() => {
      expect(api.updateScreen).toHaveBeenCalledTimes(1)
      expect(api.updateScreen).toHaveBeenCalledWith(1, expect.objectContaining({ layout: 'LANDSCAPE' }))
      expect(wrapper.find('form').exists()).toBe(false)
    })
  })

  it.each(['ANNOUNCEMENT', 'SCHEDULE', 'ACTIVITY_HIGHLIGHT', 'RANKING', 'FREE_TEXT', 'FREE_IMAGE', 'WEATHER', 'CLOCK'])('正規slotType=%sを追加できる', async (slotType) => {
    const wrapper = render()
    await flushPromises()
    await wrapper.findAll('button').find((button) => button.text() === 'signage.action.manage')!.trigger('click')
    await flushPromises()
    await wrapper.findAll('button').find((button) => button.text() === 'signage.slots.add')!.trigger('click')
    const select = wrapper.find('select')
    expect(select.findAll('option').map((option) => option.element.value)).toHaveLength(8)
    await select.setValue(slotType)
    await wrapper.find('form').trigger('submit')
    await vi.waitFor(() => {
      expect(api.addSlot).toHaveBeenCalledTimes(1)
      expect(api.addSlot).toHaveBeenCalledWith(1, expect.objectContaining({ slotType }))
      expect(wrapper.find('form').exists()).toBe(false)
    })
  })
})

/** 管理ダイアログを開いた状態を作る（既定は管理者）。 */
async function openDetail() {
  const wrapper = render()
  await flushPromises()
  await wrapper.findAll('button').find((button) => button.text() === 'signage.action.manage')!.trigger('click')
  await flushPromises()
  return wrapper
}
function buttonLabels(wrapper: ReturnType<typeof render>) {
  return wrapper.findAll('button').map((button) => button.text())
}
const activeToken = {
  id: 7, screenId: 1, name: '受付端末', isActive: true, allowedIps: ['192.168.1.10', '10.0.0.0/24'],
  expiredAt: null, createdAt: '2026-01-01T00:00:00',
}

describe('CMP-261127-1814 ALIC-6: 許可IPを発行フォームで設定できる', () => {
  it('発行フォームに許可IP欄があり、未入力＝制限なしの説明がある', async () => {
    const wrapper = await openDetail()
    expect(wrapper.find('textarea[aria-label="secret_token.signage.allowed_ips_label"], input[aria-label="secret_token.signage.allowed_ips_label"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('secret_token.signage.allowed_ips_hint')
  })

  it('改行・カンマ区切りで入力した許可IPを allowedIps として発行APIへ渡す', async () => {
    const wrapper = await openDetail()
    await wrapper.get('input[aria-label="secret_token.signage.device_name"]').setValue('受付端末')
    await wrapper.get('[aria-label="secret_token.signage.allowed_ips_label"]').setValue('192.168.1.10\n 10.0.0.0/24 , 2001:db8::/32\n')
    await wrapper.findAll('button').find((button) => button.text() === 'secret_token.signage.issue')!.trigger('click')
    await flushPromises()

    expect(api.issueToken).toHaveBeenCalledExactlyOnceWith(1, {
      name: '受付端末', allowedIps: ['192.168.1.10', '10.0.0.0/24', '2001:db8::/32'],
    })
  })

  it('IP/CIDRでない値はFEで止め、欄に紐づくエラーを出してAPIを呼ばない', async () => {
    const wrapper = await openDetail()
    await wrapper.get('input[aria-label="secret_token.signage.device_name"]').setValue('受付端末')
    await wrapper.get('[aria-label="secret_token.signage.allowed_ips_label"]').setValue('signage.example.com')
    await wrapper.findAll('button').find((button) => button.text() === 'secret_token.signage.issue')!.trigger('click')
    await flushPromises()

    expect(api.issueToken).not.toHaveBeenCalled()
    expect(wrapper.get('#signage-token-allowed-ips-error').text()).toBe('secret_token.signage.allowed_ips_invalid')
    expect(wrapper.get('[aria-label="secret_token.signage.allowed_ips_label"]').attributes('aria-describedby')).toBe('signage-token-allowed-ips-error')
  })

  it('BEが400 SIGNAGE_010を返したら、許可IP欄に紐づくエラーを表示する', async () => {
    api.issueToken.mockRejectedValueOnce({ statusCode: 400, data: { error: { code: 'SIGNAGE_010', message: 'x' } } })
    const wrapper = await openDetail()
    await wrapper.get('input[aria-label="secret_token.signage.device_name"]').setValue('受付端末')
    await wrapper.get('[aria-label="secret_token.signage.allowed_ips_label"]').setValue('192.168.1.10')
    await wrapper.findAll('button').find((button) => button.text() === 'secret_token.signage.issue')!.trigger('click')
    await flushPromises()

    expect(api.issueToken).toHaveBeenCalledTimes(1)
    expect(wrapper.get('#signage-token-allowed-ips-error').text()).toBe('secret_token.signage.allowed_ips_invalid')
  })

  it('トークン一覧に許可IP（無ければ「制限なし」）を表示する', async () => {
    api.getTokens.mockResolvedValue({ data: [activeToken, { ...activeToken, id: 8, name: '制限なし端末', allowedIps: [] }] })
    const wrapper = await openDetail()
    const rows = wrapper.findAll('[data-testid="signage-token-row"]')
    expect(rows).toHaveLength(2)
    expect(rows[0]!.text()).toContain('192.168.1.10, 10.0.0.0/24')
    expect(rows[1]!.text()).toContain('secret_token.signage.allowed_ips_none')
  })
})

describe('CMP-261127-1814 ALIC-4: 管理操作は管理者（ADMIN/DEPUTY_ADMIN）にだけ出す', () => {
  const MANAGE_LABELS = [
    'signage.add_screen', 'signage.action.deactivate', 'signage.action.emergency',
    'signage.action.edit', 'signage.action.delete',
  ]

  it('管理者には管理操作が出る', async () => {
    const wrapper = render()
    await flushPromises()
    for (const label of [...MANAGE_LABELS, 'signage.action.manage']) expect(buttonLabels(wrapper)).toContain(label)
  })

  it('一般メンバーには管理操作が出ず、詳細はスロットの閲覧だけでトークンを取得しない', async () => {
    role.manage = false
    const wrapper = render()
    await flushPromises()
    for (const label of [...MANAGE_LABELS, 'signage.action.manage']) expect(buttonLabels(wrapper)).not.toContain(label)

    await wrapper.findAll('button').find((button) => button.text() === 'signage.action.detail')!.trigger('click')
    await flushPromises()
    expect(api.getSlots).toHaveBeenCalledWith(1)
    expect(api.getTokens).not.toHaveBeenCalled()
    expect(buttonLabels(wrapper)).not.toContain('signage.slots.add')
    expect(buttonLabels(wrapper)).not.toContain('secret_token.signage.issue')
    expect(wrapper.text()).not.toContain('secret_token.signage.section')
  })

  it('役割が未確定の間は管理操作を出さない', async () => {
    role.resolved = false
    const wrapper = render()
    await flushPromises()
    for (const label of MANAGE_LABELS) expect(buttonLabels(wrapper)).not.toContain(label)
  })
})

describe('CMP-261127-1814 ALIC-9/付随: トークン行の表示', () => {
  it('長い端末名は折り返し、管理ダイアログはモバイル幅を超えない', async () => {
    api.getTokens.mockResolvedValue({ data: [{ ...activeToken, name: 'x'.repeat(100) }] })
    const wrapper = await openDetail()
    expect(wrapper.get('[data-testid="signage-token-name"]').classes()).toContain('break-all')
    expect(wrapper.get('section[data-header="signage.detail.title"]').attributes('style')).toContain('max-width: 95vw')
  })

  it('有効なトークンには再発行と無効化（操作名のaria-label）が出る', async () => {
    api.getTokens.mockResolvedValue({ data: [activeToken] })
    const wrapper = await openDetail()
    expect(buttonLabels(wrapper)).toContain('secret_token.list.reissue')
    const revoke = wrapper.find('button[aria-label="secret_token.signage.revoke_action"]')
    expect(revoke.exists()).toBe(true)
    expect(wrapper.find('button[aria-label="secret_token.signage.revoke_confirm"]').exists()).toBe(false)
  })

  it('失効済みトークンには再発行・無効化を出さない', async () => {
    api.getTokens.mockResolvedValue({ data: [{ ...activeToken, isActive: false }] })
    const wrapper = await openDetail()
    expect(buttonLabels(wrapper)).not.toContain('secret_token.list.reissue')
    expect(wrapper.find('button[aria-label="secret_token.signage.revoke_action"]').exists()).toBe(false)
  })
})

describe('CMP-261127-1814 ALIC-8: 画面の文言をi18nキーで出す', () => {
  it('SFCのテンプレートとスクリプトに日本語の直書きが無い（コメントを除く）', async () => {
    const { readFileSync } = await import('node:fs')
    const { resolve } = await import('node:path')
    const source = readFileSync(resolve(__dirname, 'SignageManager.vue'), 'utf-8')
      .replace(/<!--[\s\S]*?-->/g, '')
      .replace(/\/\*[\s\S]*?\*\//g, '')
      .replace(/^\s*\/\/.*$/gm, '')
      .replace(/\s\/\/ .*$/gm, '')
    const japanese = source.split('\n').filter((line) => /[\u3040-\u30ff\u4e00-\u9fff]/.test(line))
    expect(japanese).toEqual([])
  })
})
