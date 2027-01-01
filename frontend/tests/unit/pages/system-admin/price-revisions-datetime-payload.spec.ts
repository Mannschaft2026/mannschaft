import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import Dropdown from 'primevue/dropdown'

/**
 * 価格改定 管理画面の日時送信値（Codex 検分 P1 指摘3の検体）。
 *
 * `<input type="datetime-local">` の値は `2026-09-24T12:00` のようにオフセットを持たない。
 * BE の `effectiveFrom` / `validFrom` は Java `Instant` のため、オフセット無しの文字列を
 * そのまま送ると Jackson が解釈できず 400 になる。送信前にオフセット付き ISO-8601 へ
 * 変換されていることを、実際に API へ渡るペイロードで検証する。
 *
 * 変換は `useDatetime().buildOffsetDateTimeStr()`（壁時計成分をユーザーTZで解釈する既存の正準）
 * を通すため、画面で入力した壁時計 `2026-09-24T12:00` はそのまま保たれ、オフセットだけが付く。
 */

const createPriceRevision = vi.fn()
const createTaxCode = vi.fn()
const listPriceRevisions = vi.fn()
const listTaxCodes = vi.fn()
const listPlansAdmin = vi.fn()
const listFeaturesAdmin = vi.fn()
const notifyError = vi.fn()
const notifySuccess = vi.fn()

mockNuxtImport('useBillingApi', () => () => ({
  listPlansAdmin,
  listFeaturesAdmin,
  createPriceRevision,
  createTaxCode,
  listPriceRevisions,
  listTaxCodes,
  updateTaxCode: vi.fn(),
}))

mockNuxtImport('useAuthStore', () => () => ({
  isSystemAdmin: true,
  user: { timezone: 'Asia/Tokyo' },
  loadFromStorage: vi.fn(),
}))
mockNuxtImport('useNotification', () => () => ({ error: notifyError, success: notifySuccess }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))

const Page = (await import('~/pages/system-admin/price-revisions/index.vue')).default

interface PageVm {
  form: { productKind: string; productKey: string; scopeKind: string; effectiveFrom: string; effectiveUntil: string }
  taxMode: 'EXCLUSIVE' | 'INCLUSIVE' | null
  bandForm: { inputAmount: number | null; taxCode: string }
  taxRatePercent: number | null
  taxPreviewAvailable: boolean
  taxAmountPreview: number | null
  createDialogOpen: boolean
  openCreateDialog: () => void
  createPriceRevision: () => Promise<void>
  taxCodeForm: { code: string; displayName: string; validFrom: string }
  submitCreateTaxCode: () => Promise<void>
}

/** オフセット付き ISO-8601（末尾が Z または ±HH:mm）。 */
const OFFSET_ISO = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d+)?)?(Z|[+-]\d{2}:\d{2})$/

beforeEach(() => {
  createPriceRevision.mockReset().mockResolvedValue({ data: { id: 'rev-1', status: 'DRAFT' } })
  createTaxCode.mockReset().mockResolvedValue({})
  listPriceRevisions.mockReset().mockResolvedValue({ data: { items: [], totalElements: 0 } })
  listTaxCodes.mockReset().mockResolvedValue([TAX_CODE])
  listPlansAdmin.mockReset().mockResolvedValue({ data: [{ planKey: 'FULL', enabled: true }] })
  listFeaturesAdmin.mockReset().mockResolvedValue({ data: [] })
  notifyError.mockReset()
  notifySuccess.mockReset()
})

/** 税コード選択肢の取得元（適用開始日時 2026-09-24 に有効）。 */
const TAX_CODE = {
  id: 't1', code: 'JP_STANDARD_10', displayName: '標準', rateBasisPoints: 1000,
  stripeTaxCode: null, validFrom: '2026-01-01T00:00:00Z', validUntil: null, enabled: true,
}

/** 作成ダイアログを開き、選択肢（商品キー・税コード）の取得完了まで待つ。 */
async function openCreate(vm: PageVm) {
  vm.openCreateDialog()
  await flushPromises()
}

async function mountPage() {
  const DialogStub = defineComponent({
    props: { visible: Boolean },
    setup(_, { slots }) {
      return () => h('div', [slots.header?.(), slots.default?.(), slots.footer?.()])
    },
  })
  return mountSuspended(Page, {
    global: {
      stubs: {
        // Dropdown は Select から props を継承するため、自動 stub では optionLabel が失われる。
        // 実部品で表示ラベルと内部値の契約を検証する。
        Dialog: DialogStub, Button: true, Column: true, DataTable: true, Dropdown: false,
        InputNumber: true, InputText: true, Tag: true,
      },
    },
  })
}

describe('/system-admin/price-revisions 日時送信値', () => {
  it.each([
    ['PRICE_REVISION_013', 'errorFutureExists'],
    ['PRICE_REVISION_023', 'errorReservationOrder'],
  ])('作成時の %s は対応する案内を表示し、入力画面を保つ', async (code, message) => {
    createPriceRevision.mockRejectedValue({ statusCode: 409, data: { error: { code } } })
    const wrapper = await mountPage()
    const vm = wrapper.vm as unknown as PageVm
    await openCreate(vm)
    vm.form.productKey = 'FULL'
    vm.form.effectiveFrom = '2026-09-24T12:00'
    await flushPromises()
    vm.taxMode = 'EXCLUSIVE'
    vm.bandForm.inputAmount = 1000
    vm.bandForm.taxCode = 'JP_STANDARD_10'

    await vm.createPriceRevision()

    const i18n = useNuxtApp().$i18n as { t: (key: string) => string }
    const key = `billing.priceRevisions.${message}`
    expect(i18n.t(key)).not.toBe(key)
    expect(notifyError).toHaveBeenCalledExactlyOnceWith(i18n.t(key))
    expect(notifySuccess).not.toHaveBeenCalled()
    expect(vm.createDialogOpen).toBe(true)
  })

  it('CMP-261123-1826: 選択肢は訳語で表示し、絞込と作成の API には内部値を送る', async () => {
    const wrapper = await mountPage()
    const vm = wrapper.vm as unknown as PageVm
    await openCreate(vm)
    const i18n = useNuxtApp().$i18n as { t: (key: string) => string }
    const groups = [
      ['pr-filter-status', 'status', 'DRAFT'],
      ['pr-product-kind', 'productKind', 'PLAN'],
      ['pr-product-key', 'productKey', 'FULL'],
      ['pr-scope-kind', 'scopeKind', 'TEAM'],
      ['pr-tax-mode', 'taxBehavior', 'EXCLUSIVE'],
    ] as const
    for (const [id, group, value] of groups) {
      const target = wrapper.findAllComponents(Dropdown).find(c => c.attributes('id') === id)
      expect(target, id).toBeDefined()
      const label = target!.props('optionLabel') as (value: string) => string
      const key = `billing.priceRevisions.labels.${group}.${value}`
      expect(label(value)).toBe(i18n.t(key))
      expect(label(value)).not.toBe(value)
      target!.vm.$emit('update:modelValue', value)
      await flushPromises()
      if (id === 'pr-filter-status') {
        // フィルタの変更だけでは検索しない。検索操作が内部値を送ることを作成前に確かめる。
        await wrapper.find('[icon="pi pi-search"]').trigger('click')
        await flushPromises()
        expect(listPriceRevisions).toHaveBeenLastCalledWith(expect.objectContaining({ status: 'DRAFT' }))
      }
    }
    expect(wrapper.text()).toContain(i18n.t('billing.priceRevisions.taxBehaviorHelp'))
    vm.form.effectiveFrom = '2026-09-24T12:00'
    await flushPromises()
    vm.bandForm.inputAmount = 1000
    vm.bandForm.taxCode = 'JP_STANDARD_10'
    await vm.createPriceRevision()

    expect(createPriceRevision).toHaveBeenCalledWith(expect.objectContaining({
      productKind: 'PLAN',
      productKey: 'FULL',
      scopeKind: 'TEAM',
      bands: [expect.objectContaining({ taxBehavior: 'EXCLUSIVE' })],
    }))
  })

  it('DRAFT 作成の effectiveFrom はオフセット付き ISO-8601 で送信され、入力した壁時計を保つ', async () => {
    const wrapper = await mountPage()
    const vm = wrapper.vm as unknown as PageVm
    await openCreate(vm)
    vm.form.productKey = 'FULL'
    vm.form.effectiveFrom = '2026-09-24T12:00'
    await flushPromises()
    vm.taxMode = 'EXCLUSIVE'
    vm.bandForm.inputAmount = 1000
    vm.bandForm.taxCode = 'JP_STANDARD_10'

    await vm.createPriceRevision()

    expect(createPriceRevision).toHaveBeenCalledTimes(1)
    const payload = createPriceRevision.mock.calls[0]![0] as { effectiveFrom: string; effectiveUntil: string | null }
    expect(payload.effectiveFrom).toMatch(OFFSET_ISO)
    expect(payload.effectiveFrom.startsWith('2026-09-24T12:00')).toBe(true)
    expect(payload.effectiveUntil).toBeNull()
  })

  it('DRAFT 作成で effectiveUntil を入れた場合もオフセット付きで送信される', async () => {
    const wrapper = await mountPage()
    const vm = wrapper.vm as unknown as PageVm
    await openCreate(vm)
    vm.form.productKey = 'FULL'
    vm.form.effectiveFrom = '2026-09-24T12:00'
    vm.form.effectiveUntil = '2026-12-31T23:30'
    await flushPromises()
    vm.taxMode = 'EXCLUSIVE'
    vm.bandForm.inputAmount = 1000
    vm.bandForm.taxCode = 'JP_STANDARD_10'

    await vm.createPriceRevision()

    const payload = createPriceRevision.mock.calls[0]![0] as { effectiveUntil: string | null }
    expect(payload.effectiveUntil).toMatch(OFFSET_ISO)
    expect(payload.effectiveUntil!.startsWith('2026-12-31T23:30')).toBe(true)
  })

  it('税コード登録の validFrom もオフセット付き ISO-8601 で送信される', async () => {
    const wrapper = await mountPage()
    const vm = wrapper.vm as unknown as PageVm
    vm.taxCodeForm.code = 'JP_TEST_5'
    vm.taxCodeForm.displayName = 'テスト税率5%'
    vm.taxCodeForm.validFrom = '2026-10-01T00:00'

    await vm.submitCreateTaxCode()

    expect(createTaxCode).toHaveBeenCalledTimes(1)
    const payload = createTaxCode.mock.calls[0]![0] as { validFrom: string }
    expect(payload.validFrom).toMatch(OFFSET_ISO)
    expect(payload.validFrom.startsWith('2026-10-01T00:00')).toBe(true)
  })

  it('選択肢に無い商品キー・税コードは送信されない（送信前に防ぐ）', async () => {
    const wrapper = await mountPage()
    const vm = wrapper.vm as unknown as PageVm
    await openCreate(vm)
    vm.form.effectiveFrom = '2026-09-24T12:00'
    await flushPromises()
    vm.taxMode = 'EXCLUSIVE'
    vm.bandForm.inputAmount = 1000

    // 存在しない商品キー
    vm.form.productKey = 'ADVANCED'
    vm.bandForm.taxCode = 'JP_STANDARD_10'
    await vm.createPriceRevision()
    // 存在しない税コード
    vm.form.productKey = 'FULL'
    vm.bandForm.taxCode = 'NO_SUCH_CODE'
    await vm.createPriceRevision()

    expect(createPriceRevision).not.toHaveBeenCalled()
  })

  it('適用開始日時に有効でない税コードは送信されない', async () => {
    listTaxCodes.mockResolvedValue([{ ...TAX_CODE, validFrom: '2026-10-01T00:00:00Z' }])
    const wrapper = await mountPage()
    const vm = wrapper.vm as unknown as PageVm
    await openCreate(vm)
    vm.form.productKey = 'FULL'
    vm.form.effectiveFrom = '2026-09-24T12:00'
    await flushPromises()
    vm.taxMode = 'EXCLUSIVE'
    vm.bandForm.inputAmount = 1000
    vm.bandForm.taxCode = 'JP_STANDARD_10'

    await vm.createPriceRevision()

    expect(createPriceRevision).not.toHaveBeenCalled()
  })

  it('税率は％入力が basis points に変換されて送信される（7.5% → 750）', async () => {
    const wrapper = await mountPage()
    const vm = wrapper.vm as unknown as PageVm
    vm.taxCodeForm.code = 'JP_TEST_75'
    vm.taxCodeForm.displayName = 'テスト'
    vm.taxCodeForm.validFrom = '2026-10-01T00:00'
    vm.taxRatePercent = 7.5

    await vm.submitCreateTaxCode()

    expect(createTaxCode).toHaveBeenCalledTimes(1)
    expect((createTaxCode.mock.calls[0]![0] as { rateBasisPoints: number }).rateBasisPoints).toBe(750)
  })

  it.each([[-1], [100.01], [7.505], [null]])('税率 %s%% は送信されない', async (percent) => {
    const wrapper = await mountPage()
    const vm = wrapper.vm as unknown as PageVm
    vm.taxCodeForm.code = 'JP_TEST_BAD'
    vm.taxCodeForm.displayName = 'テスト'
    vm.taxCodeForm.validFrom = '2026-10-01T00:00'
    vm.taxRatePercent = percent

    await vm.submitCreateTaxCode()

    expect(createTaxCode).not.toHaveBeenCalled()
  })

  it('税コード未選択のときは税額プレビューを出さない（税額0・税込=税抜と誤解させない）', async () => {
    const wrapper = await mountPage()
    const vm = wrapper.vm as unknown as PageVm
    await openCreate(vm)
    vm.form.effectiveFrom = '2026-09-24T12:00'
    await flushPromises()
    vm.taxMode = 'EXCLUSIVE'
    vm.bandForm.inputAmount = 1000
    await flushPromises()

    expect(vm.taxPreviewAvailable).toBe(false)
    expect(wrapper.text()).not.toContain('billing.priceRevisions.amountIncludingTax')

    vm.bandForm.taxCode = 'JP_STANDARD_10'
    await flushPromises()

    expect(vm.taxPreviewAvailable).toBe(true)
    expect(vm.taxAmountPreview).toBe(100)
  })

  it('税率0%の税コードを選ぶと税額0を正しく表示し、未選択（案内文）と区別される', async () => {
    listTaxCodes.mockResolvedValue([{ ...TAX_CODE, id: 't0', code: 'JP_EXEMPT_0', rateBasisPoints: 0 }])
    const wrapper = await mountPage()
    const vm = wrapper.vm as unknown as PageVm
    await openCreate(vm)
    vm.form.effectiveFrom = '2026-09-24T12:00'
    await flushPromises()
    vm.taxMode = 'EXCLUSIVE'
    vm.bandForm.inputAmount = 1000
    await flushPromises()
    expect(vm.taxPreviewAvailable).toBe(false)

    vm.bandForm.taxCode = 'JP_EXEMPT_0'
    await flushPromises()

    expect(vm.taxPreviewAvailable).toBe(true)
    expect(vm.taxAmountPreview).toBe(0)
    expect(wrapper.find('[aria-label="tax-preview-hint"]').exists()).toBe(false)
  })
})
