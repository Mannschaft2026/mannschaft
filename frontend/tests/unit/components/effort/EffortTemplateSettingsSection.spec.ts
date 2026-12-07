/**
 * F06.4.1 PR-2 FE: チームテンプレート編集の「頑張り記録の指標」セクション。
 * 権限出し分け・保存リクエスト形・400 fieldErrors 表示・409 再取得・取得失敗/403。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import EffortTemplateSettingsSection from '~/components/effort/EffortTemplateSettingsSection.vue'
import ActivityTemplateForm from '~/components/activity/ActivityTemplateForm.vue'
import type { ActivityTemplate } from '~/types/activity'

// mountSuspended の初回は Nuxt 環境の冷間コンパイルで既定 5 秒を超えうる。
vi.setConfig({ testTimeout: 120000, hookTimeout: 120000 })

const { getMock, updateMock, confirmRequire } = vi.hoisted(() => ({ getMock: vi.fn(), updateMock: vi.fn(), confirmRequire: vi.fn() }))
mockNuxtImport('useConfirm', () => () => ({ require: confirmRequire }))
mockNuxtImport('useEffortTemplateSettingsApi', () => () => ({ get: getMock, update: updateMock }))

const settings = (version = 3, durationFieldKey: string | undefined = 'f1_aaaaaaaaaa') => ({
  data: {
    version,
    definition: {
      durationFieldKey,
      subjectFieldKey: undefined,
      fields: [
        { fieldKey: 'f1_aaaaaaaaaa', label: '勉強時間', type: 'NUMBER', semantic: 'DURATION', unit: 'MINUTE', aggregation: 'SUM' },
        { fieldKey: 'f2_bbbbbbbbbb', label: '科目', type: 'TEXT', semantic: 'TEXT', unit: 'NONE', aggregation: 'NONE' },
      ],
    },
  },
})

const httpError = (status: number, fieldErrors?: Array<{ field: string; message: string }>) =>
  Object.assign(new Error(`HTTP ${status}`), { status, data: { error: { fieldErrors } } })

async function mountSection() {
  const w = await mountSuspended(EffortTemplateSettingsSection, { props: { teamId: 7, templateId: 11 } })
  await flushPromises()
  return w
}

describe('EffortTemplateSettingsSection', () => {
  beforeEach(() => {
    getMock.mockReset()
    updateMock.mockReset()
  })

  it('読み込んだ設定を項目ごとに表示し、保存は全項目を version 付きで PUT する', async () => {
    getMock.mockResolvedValue(settings())
    updateMock.mockResolvedValue(settings(4))
    const w = await mountSection()
    expect(getMock).toHaveBeenCalledWith(7, 11)
    expect(w.find('[data-testid="effort-setting-row-f1_aaaaaaaaaa"]').exists()).toBe(true)
    expect(w.find('[data-testid="effort-setting-row-f2_bbbbbbbbbb"]').exists()).toBe(true)

    await w.find('[data-testid="effort-settings-save"]').trigger('click')
    await flushPromises()
    expect(updateMock).toHaveBeenCalledWith(7, 11, {
      version: 3,
      fields: [
        { fieldKey: 'f1_aaaaaaaaaa', semantic: 'DURATION', unit: 'MINUTE', aggregation: 'SUM' },
        { fieldKey: 'f2_bbbbbbbbbb', semantic: 'TEXT', unit: 'NONE', aggregation: 'NONE' },
      ],
      durationFieldKey: 'f1_aaaaaaaaaa',
      subjectFieldKey: undefined,
    })
    expect(w.find('[data-testid="effort-settings-saved"]').exists()).toBe(true)
  })

  it('400 の fieldErrors を該当項目と対応先に表示する', async () => {
    getMock.mockResolvedValue(settings())
    updateMock.mockRejectedValue(httpError(400, [
      { field: 'fields.f2_bbbbbbbbbb', message: 'この項目の型には指定の意味を設定できません' },
      { field: 'fields.durationFieldKey', message: '対応先が不正です' },
      { field: 'fields', message: '全体のエラー' },
    ]))
    const w = await mountSection()
    await w.find('[data-testid="effort-settings-save"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="effort-setting-error-f2_bbbbbbbbbb"]').text()).toContain('指定の意味を設定できません')
    expect(w.find('[data-testid="effort-setting-duration-error"]').text()).toContain('対応先が不正です')
    expect(w.find('[data-testid="effort-setting-general-error"]').text()).toContain('全体のエラー')
    expect(w.find('[data-testid="effort-settings-saved"]').exists()).toBe(false)
  })

  it('409 の後の再読込も、未保存の入力があれば先に破棄を確認し、拒否なら入力を残して取り直さない（E20）', async () => {
    getMock.mockResolvedValue(settings(3))
    updateMock.mockRejectedValue(httpError(409))
    const w = await mountSection()
    await (w.findComponent('[data-testid="effort-setting-semantic-f1_aaaaaaaaaa"]') as unknown as VueWrapper).vm.$emit('update:modelValue', 'NUMBER')
    await flushPromises()
    // 保存時の系列変更の確認（E22）は承諾する
    confirmRequire.mockImplementationOnce((o: { accept?: () => void }) => o.accept?.())
    await w.find('[data-testid="effort-settings-save"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="effort-settings-conflict"]').exists()).toBe(true)
    const before = confirmRequire.mock.calls.length
    await w.find('[data-testid="effort-settings-conflict"] button').trigger('click')
    await flushPromises()
    expect(confirmRequire.mock.calls.length).toBe(before + 1)
    confirmRequire.mock.calls[before]![0].reject()
    await flushPromises()
    expect(getMock).toHaveBeenCalledTimes(1)
    const sem = w.findComponent('[data-testid="effort-setting-semantic-f1_aaaaaaaaaa"]') as unknown as VueWrapper
    expect((sem.props() as { modelValue: string }).modelValue).toBe('NUMBER')
    expect(w.find('[data-testid="effort-settings-conflict"]').exists()).toBe(true)
  })

  it('409 は競合を表示し、再読込ボタンで最新を取り直す', async () => {
    getMock.mockResolvedValueOnce(settings(3)).mockResolvedValueOnce(settings(5))
    updateMock.mockRejectedValue(httpError(409))
    const w = await mountSection()
    await w.find('[data-testid="effort-settings-save"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="effort-settings-conflict"]').exists()).toBe(true)

    await w.find('[data-testid="effort-settings-conflict"] button').trigger('click')
    await flushPromises()
    expect(getMock).toHaveBeenCalledTimes(2)
    expect(w.find('[data-testid="effort-settings-conflict"]').exists()).toBe(false)

    updateMock.mockResolvedValue(settings(6))
    await w.find('[data-testid="effort-settings-save"]').trigger('click')
    await flushPromises()
    expect(updateMock).toHaveBeenLastCalledWith(7, 11, expect.objectContaining({ version: 5 }))
  })

  it('取得失敗はエラーと再試行を表示し、握りつぶさない', async () => {
    getMock.mockRejectedValueOnce(httpError(500)).mockResolvedValueOnce(settings())
    const w = await mountSection()
    expect(w.find('[data-testid="effort-settings-load-error"]').exists()).toBe(true)
    await w.find('[data-testid="effort-settings-load-error"] button').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="effort-settings-load-error"]').exists()).toBe(false)
    expect(w.find('[data-testid="effort-setting-row-f1_aaaaaaaaaa"]').exists()).toBe(true)
  })

  it('取得が 403 のときはセクションごと出さない', async () => {
    getMock.mockRejectedValue(httpError(403))
    const w = await mountSection()
    expect(w.find('[data-testid="effort-template-settings"]').exists()).toBe(false)
    expect(w.find('[data-testid="effort-settings-load-error"]').exists()).toBe(false)
  })
})

describe('E22: unit・semantic 変更の警告 / E20: 未保存破棄の確認', () => {
  beforeEach(() => {
    getMock.mockReset()
    updateMock.mockReset()
    confirmRequire.mockReset()
    getMock.mockResolvedValue(settings())
  })

  it('変更が無ければ注記も確認も出さず、そのまま保存する', async () => {
    updateMock.mockResolvedValue(settings(4))
    const w = await mountSection()
    expect(w.find('[data-testid="effort-setting-series-note-f1_aaaaaaaaaa"]').exists()).toBe(false)
    await w.find('[data-testid="effort-settings-save"]').trigger('click')
    await flushPromises()
    expect(confirmRequire).not.toHaveBeenCalled()
    expect(updateMock).toHaveBeenCalledTimes(1)
  })

  it('unit を変えると欄の近くに「別の系列」の注記が出て、保存時に ConfirmDialog で確かめる。キャンセルすると保存しない', async () => {
    const w = await mountSection()
    await w.find('[data-testid="effort-setting-unit-f1_aaaaaaaaaa"]').setValue('HOUR')
    await flushPromises()
    // semantic が NUMBER でないと unit は編集不可のため、semantic を NUMBER に変えて unit を直接編集できる状態にする
    expect(w.find('[data-testid="effort-setting-series-note-f1_aaaaaaaaaa"]').exists()).toBe(false)
    await (w.findComponent('[data-testid="effort-setting-semantic-f1_aaaaaaaaaa"]') as unknown as VueWrapper).vm.$emit('update:modelValue', 'NUMBER')
    await (w.findComponent('[data-testid="effort-setting-semantic-f1_aaaaaaaaaa"]') as unknown as VueWrapper).vm.$emit('change')
    await flushPromises()
    expect(w.find('[data-testid="effort-setting-series-note-f1_aaaaaaaaaa"]').text()).toBe('If you change the unit or meaning, records are totaled as a separate series from earlier ones.')

    await w.find('[data-testid="effort-settings-save"]').trigger('click')
    await flushPromises()
    expect(confirmRequire).toHaveBeenCalledTimes(1)
    expect(updateMock).not.toHaveBeenCalled()

    // 確認を承諾すると保存する
    updateMock.mockResolvedValue(settings(4))
    confirmRequire.mock.calls[0]![0].accept()
    await flushPromises()
    expect(updateMock).toHaveBeenCalledTimes(1)
  })

  it('未保存の変更があるときだけ破棄の確認を出し、キャンセルすると入力が残る', async () => {
    const w = await mountSection()
    const vm = w.vm as unknown as { confirmDiscard: () => Promise<boolean> }
    // 変更なし: 確認なしで true
    expect(await vm.confirmDiscard()).toBe(true)
    expect(confirmRequire).not.toHaveBeenCalled()

    // 変更あり（semantic を切り替える）: 確認が出る。reject で false
    await (w.findComponent('[data-testid="effort-setting-semantic-f1_aaaaaaaaaa"]') as unknown as VueWrapper).vm.$emit('update:modelValue', 'NUMBER')
    await flushPromises()
    const pending = vm.confirmDiscard()
    expect(confirmRequire).toHaveBeenCalledTimes(1)
    confirmRequire.mock.calls[0]![0].reject()
    expect(await pending).toBe(false)
    expect(w.find('[data-testid="effort-setting-row-f1_aaaaaaaaaa"]').exists()).toBe(true)

    // 承諾なら true
    const pending2 = vm.confirmDiscard()
    confirmRequire.mock.calls[1]![0].accept()
    expect(await pending2).toBe(true)
  })

  it('ActivityTemplateForm は未保存の指標設定があるとき、閉じる前に破棄を確認し、キャンセルなら閉じない', async () => {
    const template: ActivityTemplate = {
      id: 11, scopeType: 'TEAM', scopeId: 7, name: 'T', description: null, icon: null, color: null,
      isParticipantRequired: false, defaultVisibility: null, sortOrder: 0, fields: [], createdAt: '', updatedAt: '',
    }
    const form = await mountSuspended(ActivityTemplateForm, { props: { template, visible: true, canManageEffortSettings: true, scopeType: 'TEAM', scopeId: 7 } })
    await flushPromises()
    const section = form.findComponent(EffortTemplateSettingsSection)
    await (section.findComponent('[data-testid="effort-setting-semantic-f1_aaaaaaaaaa"]') as unknown as VueWrapper).vm.$emit('update:modelValue', 'NUMBER')
    await flushPromises()
    ;(form.vm as unknown as { handleCancel: () => void }).handleCancel()
    await flushPromises()
    expect(confirmRequire).toHaveBeenCalledTimes(1)
    confirmRequire.mock.calls[0]![0].reject()
    await flushPromises()
    expect(form.emitted('update:visible')).toBeUndefined()
  })

  it('ActivityTemplateForm の本体保存でも、未保存の指標設定があれば保存前に破棄を確認し、キャンセルなら保存も閉じもしない', async () => {
    const template: ActivityTemplate = {
      id: 11, scopeType: 'TEAM', scopeId: 7, name: 'T', description: null, icon: null, color: null,
      isParticipantRequired: false, defaultVisibility: null, sortOrder: 0, fields: [], createdAt: '', updatedAt: '',
    }
    const form = await mountSuspended(ActivityTemplateForm, { props: { template, visible: true, canManageEffortSettings: true, scopeType: 'TEAM', scopeId: 7 } })
    await flushPromises()
    const section = form.findComponent(EffortTemplateSettingsSection)
    await (section.findComponent('[data-testid="effort-setting-semantic-f1_aaaaaaaaaa"]') as unknown as VueWrapper).vm.$emit('update:modelValue', 'NUMBER')
    await flushPromises()
    const saving = (form.vm as unknown as { handleSave: () => Promise<void> }).handleSave()
    await flushPromises()
    expect(confirmRequire).toHaveBeenCalledTimes(1)
    confirmRequire.mock.calls[0]![0].reject()
    await saving
    await flushPromises()
    expect(form.emitted('update:visible')).toBeUndefined()
    expect(form.emitted('saved')).toBeUndefined()
  })
})

describe('ActivityTemplateForm の出し分け', () => {
  const template: ActivityTemplate = {
    id: 11, scopeType: 'TEAM', scopeId: 7, name: 'T', description: null, icon: null, color: null,
    isParticipantRequired: false, defaultVisibility: null, sortOrder: 0, fields: [], createdAt: '', updatedAt: '',
  }

  beforeEach(() => {
    getMock.mockReset()
    getMock.mockResolvedValue(settings())
  })

  it('管理権限があり保存済みテンプレートのときだけ指標セクションを出す', async () => {
    const allowed = await mountSuspended(ActivityTemplateForm, { props: { template, visible: true, canManageEffortSettings: true, scopeType: 'TEAM', scopeId: 1 } })
    await flushPromises()
    expect(allowed.findComponent(EffortTemplateSettingsSection).exists()).toBe(true)

    const denied = await mountSuspended(ActivityTemplateForm, { props: { template, visible: true, canManageEffortSettings: false, scopeType: 'TEAM', scopeId: 1 } })
    await flushPromises()
    expect(denied.findComponent(EffortTemplateSettingsSection).exists()).toBe(false)

    const creating = await mountSuspended(ActivityTemplateForm, { props: { template: null, visible: true, canManageEffortSettings: true, scopeType: 'TEAM', scopeId: 1 } })
    await flushPromises()
    expect(creating.findComponent(EffortTemplateSettingsSection).exists()).toBe(false)
  })
})
