import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import type { ComponentPublicInstance, PropType } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import EntityCreateDialog from './EntityCreateDialog.vue'

// Codex検分是正②: CMP-260901-1538 柱③-A の同名確認フロー（DUPNAME_001/DUPNAME_002）のunit spec。
// 対象: (a) 初回ボディと再送ボディの同一性＋fingerprint付与 (b) キャンセルで送信しない
// (c) 再度DUPNAME_001で新fingerprintに更新されたダイアログ再表示 (d) DUPNAME_002は共通ハンドラへ委譲

const apiMock = vi.fn()
const handleApiErrorMock = vi.fn()
const getFieldErrorsMock = vi.fn(() => ({}) as Record<string, string>)
const notificationSuccessMock = vi.fn()
const restoreDraftMock = vi.fn(() => null as Record<string, unknown> | null)

mockNuxtImport('useI18n', () => () => ({
  t: (key: string, params?: Record<string, unknown>) =>
    params ? `${key}:${JSON.stringify(params)}` : key,
}))
mockNuxtImport('useApi', () => () => apiMock)
mockNuxtImport('useNotification', () => () => ({
  success: notificationSuccessMock,
  error: vi.fn(),
}))
mockNuxtImport('useErrorHandler', () => () => ({
  handleApiError: handleApiErrorMock,
  getFieldErrors: getFieldErrorsMock,
}))
mockNuxtImport('useMatchingApi', () => () => ({
  getPrefectures: vi.fn().mockResolvedValue({ data: [] }),
  getCities: vi.fn().mockResolvedValue({ data: [] }),
}))
mockNuxtImport('useTeamApi', () => () => ({
  checkTeamSlugAvailable: vi.fn().mockResolvedValue({ available: true }),
}))
mockNuxtImport('useOrganizationApi', () => () => ({
  checkOrganizationSlugAvailable: vi.fn().mockResolvedValue({ available: true }),
}))
mockNuxtImport('useAuthStore', () => () => ({
  currentUser: { id: 1 },
}))
mockNuxtImport('useFormDraft', () => () => ({
  clear: vi.fn(),
  restore: restoreDraftMock,
}))

const stubs = {
  Dialog: {
    props: ['visible'],
    emits: ['update:visible'],
    template: '<section v-if="visible" role="dialog"><slot /><slot name="footer" /></section>',
  },
  Button: {
    props: ['label', 'disabled'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>',
  },
  InputText: true,
  Select: {
    props: ['modelValue', 'options'],
    emits: ['update:modelValue'],
    template:
      "<div class=\"select-stub\" :data-values=\"(options ?? []).map((o) => o.value ?? o.name).join(',')\" />",
  },
  Textarea: true,
  ToggleSwitch: {
    props: ['modelValue', 'inputId'],
    emits: ['update:modelValue'],
    template: '<input type="checkbox" :id="inputId" />',
  },
}

/** DUPNAME_001（409）を模したエラーオブジェクト（ofetch FetchError 互換の data.error 形状）。 */
function dupname001Error(
  fingerprint: string,
  visibleCandidates: Array<{ id: string; name: string }>,
  hiddenCandidateCount: number,
) {
  return {
    data: {
      error: {
        code: 'DUPNAME_001',
        message: '同名の候補が見つかりました。内容を確認のうえ再送信してください',
        fieldErrors: [],
        details: {
          fingerprint,
          expiresAtEpochSecond: 9999999999,
          visibleCandidates,
          hiddenCandidateCount,
        },
      },
    },
  }
}

/** DUPNAME_002（409・ロック競合）を模したエラーオブジェクト。 */
function dupname002Error() {
  return {
    data: {
      error: {
        code: 'DUPNAME_002',
        message: '同時に同名の作成が競合しています。しばらくして再試行してください',
        fieldErrors: [],
      },
    },
  }
}

async function mountDialog() {
  return mountSuspended(EntityCreateDialog, {
    props: { entityType: 'organization', visible: true },
    global: { stubs },
  })
}

beforeEach(() => {
  apiMock.mockReset()
  handleApiErrorMock.mockReset()
  getFieldErrorsMock.mockReset()
  getFieldErrorsMock.mockReturnValue({})
  notificationSuccessMock.mockReset()
  restoreDraftMock.mockReset()
  restoreDraftMock.mockReturnValue(null)
})

describe('EntityCreateDialog 同名確認フロー', () => {
  it('初回から開いた遅延ダイアログも下書きを一度復元して送信する', async () => {
    restoreDraftMock.mockReturnValue({ name: '復元した組織', visibility: 'PRIVATE' })
    apiMock.mockResolvedValue({ data: { id: '20', name: 'x', slug: 'x' } })
    const wrapper = await mountDialog()
    await flushPromises()
    expect(restoreDraftMock).toHaveBeenCalledOnce()
    await wrapper.get('[data-testid="entity-create-submit"]').trigger('click')
    await flushPromises()
    expect(apiMock.mock.calls[0]![1].body).toMatchObject({ name: '復元した組織', visibility: 'PRIVATE' })
  })

  it('(a) 確認後の再送は初回ボディに confirmDuplicate/fingerprint を足しただけの同一ボディになる', async () => {
    apiMock.mockRejectedValueOnce(dupname001Error('fp-1', [{ id: '10', name: '重複組織' }], 0))
    apiMock.mockResolvedValueOnce({ data: { id: '20', name: 'x', slug: 'x' } })

    const wrapper = await mountDialog()
    await wrapper.get('[data-testid="entity-create-submit"]').trigger('click')
    await flushPromises()

    expect(apiMock).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="duplicate-name-confirm-dialog"]').exists()).toBe(true)

    const firstBody = apiMock.mock.calls[0]![1].body

    await wrapper.get('[data-testid="duplicate-name-confirm"]').trigger('click')
    await flushPromises()

    expect(apiMock).toHaveBeenCalledTimes(2)
    const secondBody = apiMock.mock.calls[1]![1].body
    expect(secondBody).toEqual({
      ...firstBody,
      confirmDuplicate: true,
      duplicateNameFingerprint: 'fp-1',
    })
    // 確認応答成功後はダイアログが閉じる。
    expect(wrapper.find('[data-testid="duplicate-name-confirm-dialog"]').exists()).toBe(false)
  })

  it('(b) 確認ダイアログで「やめる」を選んだ場合は再送しない', async () => {
    apiMock.mockRejectedValueOnce(dupname001Error('fp-1', [], 2))

    const wrapper = await mountDialog()
    await wrapper.get('[data-testid="entity-create-submit"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-testid="duplicate-name-confirm-dialog"]').exists()).toBe(true)

    await wrapper.get('[data-testid="duplicate-name-cancel"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-testid="duplicate-name-confirm-dialog"]').exists()).toBe(false)
    expect(apiMock).toHaveBeenCalledTimes(1)
  })

  it('(c) 確認再送がまた DUPNAME_001 になったら新しい fingerprint でダイアログを再表示する', async () => {
    apiMock.mockRejectedValueOnce(dupname001Error('fp-1', [{ id: '10', name: 'A' }], 0))
    apiMock.mockRejectedValueOnce(dupname001Error('fp-2', [{ id: '11', name: 'B' }], 3))
    apiMock.mockResolvedValueOnce({ data: { id: '30', name: 'x', slug: 'x' } })

    const wrapper = await mountDialog()
    await wrapper.get('[data-testid="entity-create-submit"]').trigger('click')
    await flushPromises()

    await wrapper.get('[data-testid="duplicate-name-confirm"]').trigger('click')
    await flushPromises()

    // 2回目の確認送信も 409 になったため、ダイアログは閉じずに新しい候補で再表示される。
    expect(apiMock).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-testid="duplicate-name-confirm-dialog"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('B')

    await wrapper.get('[data-testid="duplicate-name-confirm"]').trigger('click')
    await flushPromises()

    expect(apiMock).toHaveBeenCalledTimes(3)
    const thirdBody = apiMock.mock.calls[2]![1].body
    expect(thirdBody.duplicateNameFingerprint).toBe('fp-2')
  })

  it('(d) DUPNAME_002 は確認ダイアログを出さず共通エラーハンドラへ委譲する', async () => {
    apiMock.mockRejectedValueOnce(dupname002Error())

    const wrapper = await mountDialog()
    await wrapper.get('[data-testid="entity-create-submit"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-testid="duplicate-name-confirm-dialog"]').exists()).toBe(false)
    expect(handleApiErrorMock).toHaveBeenCalledTimes(1)
    expect(handleApiErrorMock.mock.calls[0]![0]).toEqual(dupname002Error())
  })
})

// 実DOMの選択欄でコンポーネントの選択肢を描画し、ユーザー操作を通知する。
const SelectInput = defineComponent({
  props: {
    modelValue: { type: String, default: '' },
    options: { type: Array as PropType<Array<{ label: string; value: string }>>, default: () => [] },
  },
  emits: ['update:modelValue'],
  setup(props, { emit }) {
    return () => h('select', {
      value: props.modelValue,
      onChange: (event: Event) => emit('update:modelValue', (event.target as HTMLSelectElement).value),
    }, props.options.map(option => h('option', { value: option.value }, option.label)))
  },
})

async function visibilityDialog(entityType: 'team' | 'organization', visible = true) {
  return mountSuspended(EntityCreateDialog, {
    props: { entityType, visible },
    global: { stubs: { ...stubs, Select: SelectInput } },
  })
}

describe('チーム作成のサポーターヘルプ', () => {
  it('フォームを送信せず説明を開閉できる', async () => {
    const wrapper = await visibilityDialog('team')
    const help = wrapper.get('[data-testid="entity-create-supporter-help"]')
    const dialog = '[data-testid="entity-create-supporter-help-dialog"]'

    expect(wrapper.find(dialog).exists()).toBe(false)
    await help.trigger('click')
    expect(help.attributes('aria-expanded')).toBe('true')
    expect(wrapper.get(dialog).text()).toContain('entity_create.supporter_help_description')
    await wrapper.get(dialog).get('button').trigger('click')
    expect(wrapper.find(dialog).exists()).toBe(false)
    expect(wrapper.find('[data-testid="entity-create-submit"]').exists()).toBe(true)
    expect(apiMock).not.toHaveBeenCalled()
  })

  it('組織作成のフォームにはチーム用の説明を表示しない', async () => {
    const wrapper = await visibilityDialog('organization')
    expect(wrapper.find('[data-testid="entity-create-supporter-help"]').exists()).toBe(false)
  })
})

describe('EntityCreateDialog 公開範囲の API 契約', () => {
  it('組織専用の非公開ラベルを描画し PRIVATE を送信する', async () => {
    apiMock.mockResolvedValue({ data: { id: '20', name: 'x', slug: 'x' } })
    const wrapper = await visibilityDialog('organization')
    const visibility = wrapper.findAll('select').find(select => select.find('option[value="PRIVATE"]').exists())!
    expect(visibility.get('option[value="PRIVATE"]').text()).toBe('organization_visibility.PRIVATE')
    expect(visibility.find('option[value="MEMBERS_AND_ABOVE"]').exists()).toBe(false)
    await visibility.setValue('PRIVATE')
    await wrapper.get('[data-testid="entity-create-submit"]').trigger('click')
    await flushPromises()
    expect(apiMock).toHaveBeenCalledWith('/api/v1/organizations', expect.objectContaining({
      method: 'POST', body: expect.objectContaining({ visibility: 'PRIVATE' }),
    }))
  })

  it('同名確認の再送本文でも PRIVATE と元の本文を保持する', async () => {
    apiMock.mockRejectedValueOnce(dupname001Error('private-fp', [], 0))
    apiMock.mockResolvedValueOnce({ data: { id: '20', name: 'x', slug: 'x' } })
    const wrapper = await visibilityDialog('organization')
    const visibility = wrapper.findAll('select').find(select => select.find('option[value="PRIVATE"]').exists())!
    await visibility.setValue('PRIVATE')
    await wrapper.get('[data-testid="entity-create-submit"]').trigger('click')
    await flushPromises()
    const first = apiMock.mock.calls[0]![1].body
    expect(first.visibility).toBe('PRIVATE')
    await wrapper.get('[data-testid="duplicate-name-confirm"]').trigger('click')
    await flushPromises()
    expect(apiMock.mock.calls[1]![1].body).toEqual({
      ...first, confirmDuplicate: true, duplicateNameFingerprint: 'private-fp',
    })
  })

  it('復元時に旧組織下書きの非公開値だけを移行する', async () => {
    restoreDraftMock.mockReturnValue({ visibility: 'MEMBERS_AND_ABOVE', name: 'draft' })
    apiMock.mockResolvedValue({ data: { id: '20', name: 'x', slug: 'x' } })
    const wrapper = await visibilityDialog('organization', false)
    await wrapper.setProps({ visible: true })
    const visibility = wrapper.findAll('select').find(select => select.find('option[value="PRIVATE"]').exists())!
    expect((visibility.element as HTMLSelectElement).value).toBe('PRIVATE')
    await wrapper.get('[data-testid="entity-create-submit"]').trigger('click')
    await flushPromises()
    expect(apiMock.mock.calls[0]![1].body).toMatchObject({ name: 'draft', visibility: 'PRIVATE' })
  })

  it('未知の組織下書き公開範囲は PUBLIC に戻して送信する', async () => {
    restoreDraftMock.mockReturnValue({ visibility: 'INVALID_VISIBILITY', name: 'draft' })
    apiMock.mockResolvedValue({ data: { id: '20', name: 'x', slug: 'x' } })
    const wrapper = await visibilityDialog('organization', false)
    await wrapper.setProps({ visible: true })
    const visibility = wrapper.findAll('select').find(select => select.find('option[value="PRIVATE"]').exists())!
    expect((visibility.element as HTMLSelectElement).value).toBe('PUBLIC')
    await wrapper.get('[data-testid="entity-create-submit"]').trigger('click')
    await flushPromises()
    expect(apiMock.mock.calls[0]![1].body).toMatchObject({ name: 'draft', visibility: 'PUBLIC' })
  })

  it('チームの4段階を保持し、種類の切替時に公開範囲を初期化する', async () => {
    apiMock.mockResolvedValue({ data: { id: '20', name: 'x', slug: 'x' } })
    const wrapper = await visibilityDialog('team')
    const visibility = wrapper.findAll('select').find(select => select.find('option[value="GUESTS_AND_ABOVE"]').exists())!
    expect(visibility.findAll('option').map(option => (option.element as HTMLOptionElement).value)).toEqual([
      'PUBLIC', 'GUESTS_AND_ABOVE', 'SUPPORTERS_AND_ABOVE', 'MEMBERS_AND_ABOVE',
    ])
    await visibility.setValue('SUPPORTERS_AND_ABOVE')
    await wrapper.get('[data-testid="entity-create-submit"]').trigger('click')
    await flushPromises()
    expect(apiMock.mock.calls[0]![1].body.visibility).toBe('SUPPORTERS_AND_ABOVE')
    await visibility.setValue('MEMBERS_AND_ABOVE')
    await wrapper.setProps({ entityType: 'organization' })
    const orgVisibility = wrapper.findAll('select').find(select => select.find('option[value="PRIVATE"]').exists())!
    expect((orgVisibility.element as HTMLSelectElement).value).toBe('PUBLIC')
    await wrapper.get('[data-testid="entity-create-submit"]').trigger('click')
    await flushPromises()
    expect(apiMock.mock.calls[1]![0]).toBe('/api/v1/organizations')
    expect(apiMock.mock.calls[1]![1].body.visibility).toBe('PUBLIC')
  })
})


describe('EntityCreateDialog 作成対象と同名確認の境界', () => {
  it('保留中の同名確認本文を別の作成対象へ持ち越さない', async () => {
    apiMock.mockRejectedValueOnce(dupname001Error('team-fp', [], 0))
    const wrapper = await visibilityDialog('team')
    await wrapper.get('[data-testid="entity-create-submit"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="duplicate-name-confirm-dialog"]').exists()).toBe(true)
    await wrapper.setProps({ entityType: 'organization' })
    expect(wrapper.find('[data-testid="duplicate-name-confirm-dialog"]').exists()).toBe(false)
    expect(apiMock).toHaveBeenCalledTimes(1)
  })
})

// CMP-261010-1129: 組織作成の公開範囲・fieldErrors 表示・サポーター label 結線。
describe('EntityCreateDialog 組織作成の公開範囲とエラー表示 (CMP-261010-1129)', () => {
  const valuesOf = (w: Awaited<ReturnType<typeof mountDialog>>) =>
    w.get('[data-testid="entity-create-visibility"]').attributes('data-values')

  it('AC1: 組織の公開範囲選択肢は BE の組織列挙値 PUBLIC,PRIVATE のみ', async () => {
    const wrapper = await mountDialog()
    expect(valuesOf(wrapper)).toBe('PUBLIC,PRIVATE')
  })

  it('AC1: チームの公開範囲選択肢は従来のまま', async () => {
    const wrapper = await mountSuspended(EntityCreateDialog, {
      props: { entityType: 'team', visible: true },
      global: { stubs },
    })
    expect(valuesOf(wrapper)).toBe(
      'PUBLIC,GUESTS_AND_ABOVE,SUPPORTERS_AND_ABOVE,MEMBERS_AND_ABOVE',
    )
  })

  it('AC2: PRIVATE を選ぶと visibility=PRIVATE で POST される', async () => {
    apiMock.mockResolvedValueOnce({ data: { id: '1', name: 'x', slug: 'x' } })
    const wrapper = await mountDialog()
    wrapper
      .getComponent<ComponentPublicInstance>('[data-testid="entity-create-visibility"]')
      .vm.$emit('update:modelValue', 'PRIVATE')
    await flushPromises()
    await wrapper.get('[data-testid="entity-create-submit"]').trigger('click')
    await flushPromises()
    expect(apiMock.mock.calls[0]![1].body.visibility).toBe('PRIVATE')
  })

  it('AC3: fieldErrors は対応入力が無い項目も含め全て画面に表示され、通知で握りつぶされない', async () => {
    apiMock.mockRejectedValueOnce({ data: { error: { code: 'COMMON_001', fieldErrors: [] } } })
    getFieldErrorsMock.mockReturnValue({
      name: 'ERR_NAME',
      visibility: 'ERR_VISIBILITY',
      orgType: 'ERR_ORGTYPE',
      unknownField: 'ERR_UNKNOWN',
    })
    const wrapper = await mountDialog()
    await wrapper.get('[data-testid="entity-create-submit"]').trigger('click')
    await flushPromises()
    const text = wrapper.text()
    for (const m of ['ERR_NAME', 'ERR_VISIBILITY', 'ERR_ORGTYPE', 'ERR_UNKNOWN']) {
      expect(text).toContain(m)
    }
  })

  it('AC4: サポーター機能トグルの label は入力 id と結ばれている', async () => {
    const wrapper = await mountDialog()
    const forAttr = wrapper.get('[data-testid="entity-create-supporter-label"]').attributes('for')
    expect(forAttr).toBeTruthy()
    expect(wrapper.find(`input[id="${forAttr}"]`).exists()).toBe(true)
  })
})

describe('作成フォームの翻訳', () => {
  it.each(['team', 'organization'] as const)('%s の作成フォームに翻訳を適用する', async (entityType) => {
    const wrapper = await mountSuspended(EntityCreateDialog, { props: { visible: true, entityType }, global: { stubs } })
    expect(wrapper.text()).toContain('entity_create.name')
    expect(wrapper.text()).toContain('entity_create.genre')
    expect(wrapper.text()).toContain('button.cancel')
    expect(wrapper.text()).not.toContain('名前（カナ）')
  })
})
