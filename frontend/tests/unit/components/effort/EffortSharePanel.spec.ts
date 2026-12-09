/**
 * F06.4.1 PR-4: チーム共有ステップ（EffortSharePanel）。
 * E02 共有の段階表示・明示共有・空 allowlist 拒否 / E11 共有失敗と再試行 / E16 EFFORT_003・EFFORT_002 の誘導 /
 * E25 取消・管理者非表示の状態表示 / 0 件（共有できるチームなし）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import EffortSharePanel from '~/components/effort/EffortSharePanel.vue'

vi.setConfig({ testTimeout: 120000, hookTimeout: 120000 })

const m = vi.hoisted(() => ({
  apiFn: vi.fn(),
  createDefinitionSnapshot: vi.fn(),
  preview: vi.fn(),
  share: vi.fn(),
  retry: vi.fn(),
  revoke: vi.fn(),
  recordGet: vi.fn(),
  getTemplates: vi.fn(),
  confirmRequire: vi.fn(),
}))
mockNuxtImport('useApi', () => () => m.apiFn)
mockNuxtImport('useEffortShareApi', () => () => ({
  createDefinitionSnapshot: m.createDefinitionSnapshot,
  preview: m.preview,
  share: m.share,
  retry: m.retry,
  revoke: m.revoke,
}))
mockNuxtImport('useEffortRecordApi', () => () => ({ get: m.recordGet }))
mockNuxtImport('useActivityApi', () => () => ({ getTemplates: m.getTemplates }))
mockNuxtImport('useConfirm', () => () => ({ require: m.confirmRequire }))

const httpError = (status: number, code?: string) =>
  Object.assign(new Error(`HTTP ${status}`), { status, data: { error: { code } } })

const sourceField = { fieldKey: 'src_min', label: '勉強時間', type: 'NUMBER', semantic: 'DURATION', unit: 'MINUTE' }
const baseRecord = (share: Record<string, unknown> | null = null) => ({
  id: 'rec-1', version: 3, contentRevision: 1, recordedOn: '2026-11-24',
  definition: { definitionUuid: 'def-1', revision: 1, fields: [sourceField] },
  values: [{ fieldKey: 'src_min', value: '30.00' }], privateNote: '秘密のメモ', share,
}) as never

const targetField = { fieldKey: 'tgt_min', label: '時間', type: 'NUMBER', semantic: 'DURATION', unit: 'MINUTE' }

async function mountPanel(record: unknown = baseRecord(), saveBeforePreview = vi.fn().mockResolvedValue(baseRecord())) {
  const w = await mountSuspended(EffortSharePanel, { props: { record: record as never, saveBeforePreview, dirty: false } })
  await flushPromises()
  return { w, saveBeforePreview }
}

async function pickTemplateAndField(w: Awaited<ReturnType<typeof mountPanel>>['w']) {
  await (w.findComponent('[data-testid="effort-share-template"]') as unknown as VueWrapper).vm.$emit('update:modelValue', 11)
  await flushPromises()
  await (w.findComponent('[data-testid="effort-share-select-tgt_min"]') as unknown as VueWrapper).vm.$emit('update:modelValue', ['tgt_min'])
  await flushPromises()
}

describe('EffortSharePanel', () => {
  beforeEach(() => {
    Object.values(m).forEach((fn) => fn.mockReset())
    m.apiFn.mockResolvedValue({ data: [{ id: 5, slug: 'tigers', name: 'タイガース' }] })
    m.getTemplates.mockResolvedValue({ data: [{ id: 11, name: '週次報告' }] })
    m.createDefinitionSnapshot.mockResolvedValue({ data: { definitionToken: 'dtok', definition: { fields: [targetField] } } })
  })

  it('所属チームが0件のときは共有できない旨を出し、共有 API は呼ばない（0件）', async () => {
    m.apiFn.mockResolvedValue({ data: [] })
    const { w } = await mountPanel()
    expect(w.find('[data-testid="effort-share-no-team"]').exists()).toBe(true)
    expect(m.createDefinitionSnapshot).not.toHaveBeenCalled()
  })

  it('チーム取得に失敗したらエラーと再試行を出す（握りつぶさない）', async () => {
    m.apiFn.mockRejectedValueOnce(httpError(500)).mockResolvedValueOnce({ data: [{ id: 5, slug: 't', name: 'T' }] })
    const { w } = await mountPanel()
    expect(w.find('[data-testid="effort-share-teams-error"]').exists()).toBe(true)
    await w.find('[data-testid="effort-share-teams-error"] button').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="effort-share-teams-error"]').exists()).toBe(false)
  })

  it('1チームなら初期選択するが、共有 API は preview 後の「この内容を共有」まで呼ばない', async () => {
    m.preview.mockResolvedValue({ data: { previewToken: 'ptok', recordVersion: 3, projection: { fields: [{ fieldKey: 'tgt_min', label: '時間', displayValue: '30 分' }] } } })
    m.share.mockResolvedValue({ data: baseRecord({ id: 's1', state: 'PENDING', version: 0 }) })
    const { w, saveBeforePreview } = await mountPanel()
    await pickTemplateAndField(w)
    expect(m.createDefinitionSnapshot).toHaveBeenCalledWith(5, 11)

    await w.find('[data-testid="effort-share-preview-btn"]').trigger('click')
    await flushPromises()
    expect(saveBeforePreview).toHaveBeenCalledTimes(1)
    expect(m.preview).toHaveBeenCalledWith('rec-1', {
      version: 3, teamId: 5, definitionToken: 'dtok',
      mappings: [{ targetFieldKey: 'tgt_min', sourceFieldKey: 'src_min', valueOverride: null }],
      selectedFieldKeys: ['tgt_min'],
    })
    expect(m.share).not.toHaveBeenCalled()
    expect(w.find('[data-testid="effort-share-preview"]').text()).toContain('30 分')
    expect(w.find('[data-testid="effort-share-preview"]').text()).not.toContain('秘密のメモ')

    await w.find('[data-testid="effort-share-confirm"]').trigger('click')
    await flushPromises()
    expect(m.share).toHaveBeenCalledTimes(1)
    const [id, body, key] = m.share.mock.calls[0]!
    expect(id).toBe('rec-1')
    expect(body).toEqual({
      version: 3, previewToken: 'ptok',
      mappings: [{ targetFieldKey: 'tgt_min', sourceFieldKey: 'src_min', valueOverride: null }],
      selectedFieldKeys: ['tgt_min'],
    })
    expect(key).toMatch(/^[0-9a-f-]{36}$/)
    expect(w.emitted('updated')).toHaveLength(1)
  })

  it('「入力へ戻る」は共有 API を呼ばない', async () => {
    m.preview.mockResolvedValue({ data: { previewToken: 'ptok', recordVersion: 3, projection: { fields: [] } } })
    const { w } = await mountPanel()
    await pickTemplateAndField(w)
    await w.find('[data-testid="effort-share-preview-btn"]').trigger('click')
    await flushPromises()
    await w.find('[data-testid="effort-share-back"]').trigger('click')
    await flushPromises()
    expect(m.share).not.toHaveBeenCalled()
    expect(w.find('[data-testid="effort-share-preview"]').exists()).toBe(false)
    expect(w.find('[data-testid="effort-share-fields"]').exists()).toBe(true)
  })

  it('共有項目を1つも選ばないときは保存も preview もせず、エラーを出す（空 allowlist）', async () => {
    const { w, saveBeforePreview } = await mountPanel()
    await (w.findComponent('[data-testid="effort-share-template"]') as unknown as VueWrapper).vm.$emit('update:modelValue', 11)
    await flushPromises()
    await w.find('[data-testid="effort-share-preview-btn"]').trigger('click')
    await flushPromises()
    expect(saveBeforePreview).not.toHaveBeenCalled()
    expect(m.preview).not.toHaveBeenCalled()
    expect(w.find('[data-testid="effort-share-error"]').text()).toBe('Select at least one field to share')
  })

  it('廃止されたテンプレート（EFFORT_002）は共有できない旨を出す', async () => {
    m.createDefinitionSnapshot.mockRejectedValue(httpError(409, 'EFFORT_002'))
    const { w } = await mountPanel()
    await (w.findComponent('[data-testid="effort-share-template"]') as unknown as VueWrapper).vm.$emit('update:modelValue', 11)
    await flushPromises()
    expect(w.find('[data-testid="effort-share-error"]').text()).toBe('This template has been retired and cannot be newly shared')
    expect(w.find('[data-testid="effort-share-fields"]').exists()).toBe(false)
  })

  it('共有失敗（FAILED）は個人保存の失敗と区別し、再試行できる', async () => {
    m.retry.mockResolvedValue({ data: baseRecord({ id: 's1', state: 'PENDING', version: 5 }) })
    const { w } = await mountPanel(baseRecord({ id: 's1', state: 'FAILED', version: 4, updatedAt: '2026-11-25T00:00:00Z' }))
    expect(w.find('[data-testid="effort-share-state-FAILED"]').exists()).toBe(true)
    await w.find('[data-testid="effort-share-retry"]').trigger('click')
    await flushPromises()
    expect(m.retry).toHaveBeenCalledWith('rec-1', 3, 4, expect.stringMatching(/^[0-9a-f-]{36}$/))
    expect(w.emitted('updated')).toHaveLength(1)
  })

  it('共有中は取消でき、確認後に取消 API を呼ぶ。取消済みは「共有し直す」を出す', async () => {
    m.confirmRequire.mockImplementation((o: { accept?: () => void }) => o.accept?.())
    m.revoke.mockResolvedValue({ data: baseRecord({ id: 's1', state: 'REVOKED', version: 6 }) })
    const { w } = await mountPanel(baseRecord({ id: 's1', state: 'VISIBLE', version: 5 }))
    await w.find('[data-testid="effort-share-revoke"]').trigger('click')
    await flushPromises()
    expect(m.confirmRequire).toHaveBeenCalledTimes(1)
    expect(m.revoke).toHaveBeenCalledWith('rec-1', 3, 5, expect.stringMatching(/^[0-9a-f-]{36}$/))

    const { w: revoked } = await mountPanel(baseRecord({ id: 's1', state: 'REVOKED', version: 6 }))
    expect(revoked.find('[data-testid="effort-share-state-REVOKED"]').exists()).toBe(true)
    expect(revoked.find('[data-testid="effort-share-again"]').exists()).toBe(true)
    expect(revoked.find('[data-testid="effort-share-revoke"]').exists()).toBe(false)
  })

  it('管理者により非表示（MODERATED）は再試行・取消・再共有の操作を出さない', async () => {
    const { w } = await mountPanel(baseRecord({ id: 's1', state: 'MODERATED', version: 6 }))
    expect(w.find('[data-testid="effort-share-state-MODERATED"]').exists()).toBe(true)
    for (const id of ['effort-share-retry', 'effort-share-revoke', 'effort-share-again', 'effort-share-team']) {
      expect(w.find(`[data-testid="${id}"]`).exists()).toBe(false)
    }
  })

  it('テンプレート取得には数値のチームIDを渡す（規約: スコープIDは数値）', async () => {
    await mountPanel()
    expect(m.getTemplates).toHaveBeenCalledWith('TEAM', 5)
  })

  it('テンプレート取得の失敗は空状態と区別し、再試行で同じチームを取り直す', async () => {
    m.getTemplates.mockRejectedValueOnce(httpError(503)).mockResolvedValueOnce({ data: [{ id: 11, name: '週次報告' }] })
    const { w } = await mountPanel()
    expect(w.find('[data-testid="effort-share-templates-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="effort-share-no-template"]').exists()).toBe(false)
    await w.find('[data-testid="effort-share-templates-error"] button').trigger('click')
    await flushPromises()
    expect(m.getTemplates).toHaveBeenCalledTimes(2)
    expect(m.getTemplates).toHaveBeenLastCalledWith('TEAM', 5)
    expect(w.find('[data-testid="effort-share-templates-error"]').exists()).toBe(false)
    expect(w.find('[data-testid="effort-share-template"]').exists()).toBe(true)
  })

  it('新規記録（未保存）でもフォームの定義の項目を引き継ぎ候補にする（暗黙保存はしない）', async () => {
    const saveBeforePreview = vi.fn()
    const w = await mountSuspended(EffortSharePanel, { props: { record: null, saveBeforePreview, dirty: true, formFields: [sourceField] as never } })
    await flushPromises()
    await (w.findComponent('[data-testid="effort-share-template"]') as unknown as VueWrapper).vm.$emit('update:modelValue', 11)
    await flushPromises()
    const src = w.findComponent('[data-testid="effort-share-source-tgt_min"]') as unknown as VueWrapper
    const srcProps = src.props() as unknown as { modelValue: string | null; options: Array<{ value: string | null }> }
    expect(srcProps.modelValue).toBe('src_min')
    expect(srcProps.options.map((o) => o.value)).toContain('src_min')
    expect(saveBeforePreview).not.toHaveBeenCalled()
  })

  it('チームAへのプレビュー要求中にチームBへ切り替えたら、Aの遅延応答は捨てる', async () => {
    m.apiFn.mockResolvedValue({ data: [{ id: 5, slug: 'a', name: 'チームA' }, { id: 6, slug: 'b', name: 'チームB' }] })
    let resolveA: (v: unknown) => void = () => {}
    m.preview.mockImplementationOnce(() => new Promise((r) => { resolveA = r }))
    const { w } = await mountPanel()
    await (w.findComponent('[data-testid="effort-share-team"]') as unknown as VueWrapper).vm.$emit('update:modelValue', 5)
    await flushPromises()
    await pickTemplateAndField(w)
    await w.find('[data-testid="effort-share-preview-btn"]').trigger('click')
    await flushPromises()
    expect(m.preview).toHaveBeenCalledTimes(1)
    // 要求中にチームBへ切り替える（入力済みなので破棄を確認 → 承諾）
    m.confirmRequire.mockImplementation((o: { accept?: () => void }) => o.accept?.())
    await (w.findComponent('[data-testid="effort-share-team"]') as unknown as VueWrapper).vm.$emit('update:modelValue', 6)
    await flushPromises()
    resolveA({ data: { previewToken: 'ptok-A', recordVersion: 3, projection: { fields: [{ fieldKey: 'tgt_min', label: '時間', displayValue: '30 分' }] } } })
    await flushPromises()
    expect(w.find('[data-testid="effort-share-preview"]').exists()).toBe(false)
    expect(w.find('[data-testid="effort-share-confirm"]').exists()).toBe(false)
    expect(m.share).not.toHaveBeenCalled()
  })

  it('要求中に共有項目を変えたら、古い条件のプレビュー応答は捨てる', async () => {
    let resolveA: (v: unknown) => void = () => {}
    m.preview.mockImplementationOnce(() => new Promise((r) => { resolveA = r }))
    m.createDefinitionSnapshot.mockResolvedValue({ data: { definitionToken: 'dtok', definition: { fields: [targetField, { ...targetField, fieldKey: 'tgt_2' }] } } })
    const { w } = await mountPanel()
    await pickTemplateAndField(w)
    await w.find('[data-testid="effort-share-preview-btn"]').trigger('click')
    await flushPromises()
    await (w.findComponent('[data-testid="effort-share-select-tgt_2"]') as unknown as VueWrapper).vm.$emit('update:modelValue', ['tgt_min', 'tgt_2'])
    await flushPromises()
    resolveA({ data: { previewToken: 'ptok-A', recordVersion: 3, projection: { fields: [] } } })
    await flushPromises()
    expect(w.find('[data-testid="effort-share-preview"]').exists()).toBe(false)
  })

  it('確定 API は受理済みプレビューで送った mappings・allowlist を送り、見出しは受理時のチームを出す', async () => {
    m.preview.mockResolvedValue({ data: { previewToken: 'ptok', recordVersion: 3, projection: { fields: [] } } })
    m.share.mockResolvedValue({ data: baseRecord({ id: 's1', state: 'PENDING', version: 0 }) })
    const { w } = await mountPanel()
    await pickTemplateAndField(w)
    await w.find('[data-testid="effort-share-preview-btn"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="effort-share-preview"]').text()).toContain('タイガース')
    await w.find('[data-testid="effort-share-confirm"]').trigger('click')
    await flushPromises()
    expect(m.share.mock.calls[0]![1]).toMatchObject({ previewToken: 'ptok', selectedFieldKeys: ['tgt_min'] })
  })

  it('取消より前に始まった状態確認の遅延応答（PENDING）で、取消後の表示を巻き戻さない', async () => {
    let resolveGet: (v: unknown) => void = () => {}
    m.recordGet.mockImplementationOnce(() => new Promise((r) => { resolveGet = r }))
    m.confirmRequire.mockImplementation((o: { accept?: () => void }) => o.accept?.())
    m.revoke.mockResolvedValue({ data: baseRecord({ id: 's1', state: 'REVOKED', version: 6 }) })
    const { w } = await mountPanel(baseRecord({ id: 's1', state: 'PENDING', version: 5, updatedAt: new Date().toISOString() }))
    await w.find('[data-testid="effort-share-check"]').trigger('click')
    await flushPromises()
    await w.find('[data-testid="effort-share-revoke"]').trigger('click')
    await flushPromises()
    expect(w.emitted('updated')).toHaveLength(1)
    resolveGet({ data: baseRecord({ id: 's1', state: 'PENDING', version: 5 }) })
    await flushPromises()
    expect(w.emitted('updated')).toHaveLength(1)
    expect((w.emitted('updated')![0]![0] as { share: { state: string } }).share.state).toBe('REVOKED')
  })

  it('PENDING が 60 秒を超えた時点で、操作なしに再試行ボタンを出す', async () => {
    const { w } = await mountPanel(baseRecord({ id: 's1', state: 'VISIBLE', version: 5 }))
    await w.setProps({ record: baseRecord({ id: 's1', state: 'PENDING', version: 5, updatedAt: new Date(Date.now() - 59_700).toISOString() }) })
    await flushPromises()
    expect(w.find('[data-testid="effort-share-retry"]').exists()).toBe(false)
    await new Promise((r) => setTimeout(r, 700))
    await flushPromises()
    expect(w.find('[data-testid="effort-share-retry"]').exists()).toBe(true)
  })

  it('公開中の共有は取り消さずに項目を変更でき、共有先チームは固定のまま新しい preview → 共有 PUT へ進む', async () => {
    m.apiFn.mockResolvedValue({ data: [{ id: 5, slug: 'a', name: 'チームA' }, { id: 6, slug: 'b', name: 'チームB' }] })
    m.createDefinitionSnapshot.mockResolvedValue({ data: { definitionToken: 'dtok', definition: { fields: [targetField, { ...targetField, fieldKey: 'tgt_2' }] } } })
    m.preview.mockResolvedValue({ data: { previewToken: 'ptok', recordVersion: 3, projection: { fields: [] } } })
    m.share.mockResolvedValue({ data: baseRecord({ id: 's1', state: 'PENDING', version: 6, teamId: 5 }) })
    const { w } = await mountPanel(baseRecord({ id: 's1', state: 'VISIBLE', version: 5, teamId: 5, selectedFieldKeys: ['tgt_min'] }))
    expect(w.find('[data-testid="effort-share-fields"]').exists()).toBe(false)
    await w.find('[data-testid="effort-share-change"]').trigger('click')
    await flushPromises()
    const team = w.findComponent('[data-testid="effort-share-team"]') as unknown as VueWrapper
    expect((team.props() as { modelValue: number | null; disabled: boolean }).modelValue).toBe(5)
    expect((team.props() as { disabled: boolean }).disabled).toBe(true)
    expect(m.getTemplates).toHaveBeenLastCalledWith('TEAM', 5)
    await (w.findComponent('[data-testid="effort-share-template"]') as unknown as VueWrapper).vm.$emit('update:modelValue', 11)
    await flushPromises()
    // 現在の共有項目を初期選択し、項目を外す変更もできる
    const sel = w.findComponent('[data-testid="effort-share-select-tgt_min"]') as unknown as VueWrapper
    expect((sel.props() as { modelValue: string[] }).modelValue).toEqual(['tgt_min'])
    await (w.findComponent('[data-testid="effort-share-select-tgt_2"]') as unknown as VueWrapper).vm.$emit('update:modelValue', ['tgt_2'])
    await flushPromises()
    await w.find('[data-testid="effort-share-preview-btn"]').trigger('click')
    await flushPromises()
    expect(m.preview.mock.calls[0]![1]).toMatchObject({ teamId: 5, selectedFieldKeys: ['tgt_2'] })
    await w.find('[data-testid="effort-share-confirm"]').trigger('click')
    await flushPromises()
    expect(m.share).toHaveBeenCalledTimes(1)
    expect(m.revoke).not.toHaveBeenCalled()
  })

  it('共有先の選択肢項目（SELECT）の上書きは定義の選択肢から選び、キーを送る', async () => {
    const selectField = { fieldKey: 'tgt_sel', label: '種目', type: 'SELECT', semantic: 'TEXT', required: true, options: [{ key: 'opt_run', label: 'ラン' }, { key: 'opt_swim', label: 'スイム' }] }
    m.createDefinitionSnapshot.mockResolvedValue({ data: { definitionToken: 'dtok', definition: { fields: [selectField] } } })
    m.preview.mockResolvedValue({ data: { previewToken: 'ptok', recordVersion: 3, projection: { fields: [] } } })
    const { w } = await mountPanel()
    await (w.findComponent('[data-testid="effort-share-template"]') as unknown as VueWrapper).vm.$emit('update:modelValue', 11)
    await flushPromises()
    const ov = w.findComponent('[data-testid="effort-share-override-tgt_sel"]') as unknown as VueWrapper
    const opts = (ov.props() as { options: Array<{ value: string; label: string }> }).options
    expect(opts.map((o) => o.value)).toEqual(['', 'opt_run', 'opt_swim'])
    expect(opts.map((o) => o.label)).toContain('スイム')
    await ov.vm.$emit('update:modelValue', 'opt_swim')
    await (w.findComponent('[data-testid="effort-share-select-tgt_sel"]') as unknown as VueWrapper).vm.$emit('update:modelValue', ['tgt_sel'])
    await flushPromises()
    await w.find('[data-testid="effort-share-preview-btn"]').trigger('click')
    await flushPromises()
    expect(m.preview.mock.calls[0]![1].mappings).toEqual([{ targetFieldKey: 'tgt_sel', sourceFieldKey: null, valueOverride: 'opt_swim' }])
  })

  it('チーム切替の破棄確認を拒否したら、選択欄も元のチームへ戻す', async () => {
    m.apiFn.mockResolvedValue({ data: [{ id: 5, slug: 'a', name: 'チームA' }, { id: 6, slug: 'b', name: 'チームB' }] })
    const { w } = await mountPanel()
    const team = () => w.findComponent('[data-testid="effort-share-team"]') as unknown as VueWrapper
    await team().vm.$emit('update:modelValue', 5)
    await flushPromises()
    await pickTemplateAndField(w)
    await team().vm.$emit('update:modelValue', 6)
    await flushPromises()
    expect(m.confirmRequire).toHaveBeenCalledTimes(1)
    m.confirmRequire.mock.calls[0]![0].reject()
    await flushPromises()
    expect((team().props() as { modelValue: number | null }).modelValue).toBe(5)
    expect(w.find('[data-testid="effort-share-fields"]').exists()).toBe(true)
  })

  it('共有項目を選ぶ前でも、対応・上書き値を変えていればチーム切替で破棄を確認する', async () => {
    m.apiFn.mockResolvedValue({ data: [{ id: 5, slug: 'a', name: 'チームA' }, { id: 6, slug: 'b', name: 'チームB' }] })
    const { w } = await mountPanel()
    const team = () => w.findComponent('[data-testid="effort-share-team"]') as unknown as VueWrapper
    await team().vm.$emit('update:modelValue', 5)
    await flushPromises()
    await (w.findComponent('[data-testid="effort-share-template"]') as unknown as VueWrapper).vm.$emit('update:modelValue', 11)
    await flushPromises()
    await (w.findComponent('[data-testid="effort-share-source-tgt_min"]') as unknown as VueWrapper).vm.$emit('update:modelValue', null)
    await flushPromises()
    await team().vm.$emit('update:modelValue', 6)
    await flushPromises()
    expect(m.confirmRequire).toHaveBeenCalledTimes(1)
  })

  it('記録Aの共有確定の遅延応答は、切り替えた記録Bの「共有内容を変更」の画面を閉じない（一覧への反映だけ）', async () => {
    let resolveShare: (v: unknown) => void = () => {}
    m.preview.mockResolvedValue({ data: { previewToken: 'ptok', recordVersion: 3, projection: { fields: [] } } })
    m.share.mockImplementationOnce(() => new Promise((r) => { resolveShare = r }))
    const { w } = await mountPanel()
    await pickTemplateAndField(w)
    await w.find('[data-testid="effort-share-preview-btn"]').trigger('click')
    await flushPromises()
    await w.find('[data-testid="effort-share-confirm"]').trigger('click')
    await flushPromises()
    // 記録Bへ切り替え、共有内容の変更を始める
    const recB = { ...(baseRecord({ id: 's-b', state: 'VISIBLE', version: 2, teamId: 5, selectedFieldKeys: ['tgt_min'] }) as object), id: 'rec-b' }
    await w.setProps({ record: recB as never })
    await flushPromises()
    await w.find('[data-testid="effort-share-change"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="effort-share-change-cancel"]').exists()).toBe(true)
    resolveShare({ data: baseRecord({ id: 's1', state: 'PENDING', version: 0 }) })
    await flushPromises()
    expect(w.emitted('updated')).toHaveLength(1)
    expect(w.find('[data-testid="effort-share-change-cancel"]').exists()).toBe(true)
    expect(w.find('[data-testid="effort-share-check"]').exists()).toBe(false)
  })

  it('入力後にテンプレートを選び直すときは破棄を確認し、拒否なら入力と選択中のテンプレートを保つ', async () => {
    m.getTemplates.mockResolvedValue({ data: [{ id: 11, name: '週次報告' }, { id: 12, name: '月次報告' }] })
    const { w } = await mountPanel()
    await pickTemplateAndField(w)
    const tpl = () => w.findComponent('[data-testid="effort-share-template"]') as unknown as VueWrapper
    await tpl().vm.$emit('update:modelValue', 12)
    await flushPromises()
    expect(m.confirmRequire).toHaveBeenCalledTimes(1)
    m.confirmRequire.mock.calls[0]![0].reject()
    await flushPromises()
    expect((tpl().props() as { modelValue: number | null }).modelValue).toBe(11)
    expect(m.createDefinitionSnapshot).toHaveBeenCalledTimes(1)
    const sel = w.findComponent('[data-testid="effort-share-select-tgt_min"]') as unknown as VueWrapper
    expect((sel.props() as { modelValue: string[] }).modelValue).toEqual(['tgt_min'])
  })

  it('定義トークンの期限が切れていたら同じ定義のトークンを取り直し、入力を保ったまま preview する', async () => {
    const past = new Date(Date.now() - 1000).toISOString()
    m.createDefinitionSnapshot
      .mockResolvedValueOnce({ data: { definitionToken: 'dtok-old', expiresAt: past, definition: { definitionUuid: 'tdef', revision: 2, fields: [targetField] } } })
      .mockResolvedValueOnce({ data: { definitionToken: 'dtok-new', expiresAt: new Date(Date.now() + 600_000).toISOString(), definition: { definitionUuid: 'tdef', revision: 2, fields: [targetField] } } })
    m.preview.mockResolvedValue({ data: { previewToken: 'ptok', recordVersion: 3, projection: { fields: [] } } })
    const { w } = await mountPanel()
    await pickTemplateAndField(w)
    await w.find('[data-testid="effort-share-preview-btn"]').trigger('click')
    await flushPromises()
    expect(m.createDefinitionSnapshot).toHaveBeenCalledTimes(2)
    expect(m.preview).toHaveBeenCalledTimes(1)
    expect(m.preview.mock.calls[0]![1]).toMatchObject({ definitionToken: 'dtok-new', selectedFieldKeys: ['tgt_min'] })
    expect(w.find('[data-testid="effort-share-preview"]').exists()).toBe(true)
  })

  it('取り直した定義が変わっていたら preview せず、選び直しを求める', async () => {
    const past = new Date(Date.now() - 1000).toISOString()
    m.createDefinitionSnapshot
      .mockResolvedValueOnce({ data: { definitionToken: 'dtok-old', expiresAt: past, definition: { definitionUuid: 'tdef', revision: 2, fields: [targetField] } } })
      .mockResolvedValueOnce({ data: { definitionToken: 'dtok-new', expiresAt: new Date(Date.now() + 600_000).toISOString(), definition: { definitionUuid: 'tdef', revision: 3, fields: [targetField] } } })
    const { w } = await mountPanel()
    await pickTemplateAndField(w)
    await w.find('[data-testid="effort-share-preview-btn"]').trigger('click')
    await flushPromises()
    expect(m.preview).not.toHaveBeenCalled()
    expect(w.find('[data-testid="effort-share-error"]').text()).toBe('The template has changed. Please choose the fields to share again.')
  })

  it('原本を訂正して保存（共有が一時的に PENDING）しても、開始済みの共有変更はプレビュー・確定まで進める', async () => {
    m.preview.mockResolvedValue({ data: { previewToken: 'ptok', recordVersion: 4, projection: { fields: [] } } })
    const visible = baseRecord({ id: 's1', state: 'VISIBLE', version: 5, teamId: 5, selectedFieldKeys: ['tgt_min'] })
    const savedPending = { ...(baseRecord({ id: 's1', state: 'PENDING', version: 6, teamId: 5, selectedFieldKeys: ['tgt_min'], updatedAt: new Date().toISOString() }) as object), version: 4 }
    const w = await mountSuspended(EffortSharePanel, { props: { record: visible, dirty: true, saveBeforePreview: vi.fn() } })
    await flushPromises()
    await w.setProps({ saveBeforePreview: vi.fn(async () => { await w.setProps({ record: savedPending as never, dirty: false }); return savedPending as never }) })
    await w.find('[data-testid="effort-share-change"]').trigger('click')
    await flushPromises()
    await pickTemplateAndField(w)
    await w.find('[data-testid="effort-share-preview-btn"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="effort-share-preview"]').exists()).toBe(true)
    expect(w.find('[data-testid="effort-share-confirm"]').exists()).toBe(true)
  })

  it('プレビュー表示後に原本フォームを編集したらプレビューを破棄し、確定させない', async () => {
    m.preview.mockResolvedValue({ data: { previewToken: 'ptok', recordVersion: 3, projection: { fields: [] } } })
    const { w } = await mountPanel()
    await pickTemplateAndField(w)
    await w.find('[data-testid="effort-share-preview-btn"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="effort-share-confirm"]').exists()).toBe(true)
    await w.setProps({ dirty: true })
    await flushPromises()
    expect(w.find('[data-testid="effort-share-preview"]').exists()).toBe(false)
    expect(w.find('[data-testid="effort-share-confirm"]').exists()).toBe(false)
    expect(w.find('[data-testid="effort-share-error"]').text()).toBe('You changed the record. Save it and review the shared content again.')
    expect(m.share).not.toHaveBeenCalled()
  })

  it('保存前に始まった状態確認の応答（古い版）は反映せず、ポーリングの終了判定にも使わない', async () => {
    let resolveGet: (v: unknown) => void = () => {}
    m.recordGet.mockImplementationOnce(() => new Promise((r) => { resolveGet = r }))
    const { w } = await mountPanel(baseRecord({ id: 's1', state: 'PENDING', version: 5, updatedAt: new Date().toISOString() }))
    await w.find('[data-testid="effort-share-check"]').trigger('click')
    await flushPromises()
    // 同じ原本を保存した（原本 version 3 → 4）
    await w.setProps({ record: { ...(baseRecord({ id: 's1', state: 'PENDING', version: 6, updatedAt: new Date().toISOString() }) as object), version: 4 } as never })
    await flushPromises()
    resolveGet({ data: baseRecord({ id: 's1', state: 'VISIBLE', version: 5 }) })
    await flushPromises()
    expect(w.emitted('updated')).toBeUndefined()
  })

  it('状態確認は一度に1件だけ。応答を待つ間は次の確認を始めない', async () => {
    m.recordGet.mockImplementation(() => new Promise(() => {}))
    const { w } = await mountPanel(baseRecord({ id: 's1', state: 'VISIBLE', version: 5 }))
    vi.useFakeTimers()
    try {
      await w.setProps({ record: baseRecord({ id: 's1', state: 'PENDING', version: 6, updatedAt: new Date().toISOString() }) })
      await vi.advanceTimersByTimeAsync(5_100)
      expect(m.recordGet).toHaveBeenCalledTimes(1)
      await vi.advanceTimersByTimeAsync(15_000)
      expect(m.recordGet).toHaveBeenCalledTimes(1)
    } finally {
      vi.useRealTimers()
    }
  })

  it('取消の確認は開いた時点の原本に固定し、確認中に原本が切り替わったら別の原本を取り消さない', async () => {
    const { w } = await mountPanel(baseRecord({ id: 's1', state: 'VISIBLE', version: 5 }))
    await w.find('[data-testid="effort-share-revoke"]').trigger('click')
    expect(m.confirmRequire).toHaveBeenCalledTimes(1)
    const other = { ...(baseRecord({ id: 's2', state: 'VISIBLE', version: 5 }) as object), id: 'rec-2' }
    await w.setProps({ record: other as never })
    await flushPromises()
    m.confirmRequire.mock.calls[0]![0].accept()
    await flushPromises()
    expect(m.revoke).not.toHaveBeenCalled()
  })

  it('取消の確認中に共有の版が変わったら、その確認では取り消さない', async () => {
    const { w } = await mountPanel(baseRecord({ id: 's1', state: 'VISIBLE', version: 5 }))
    await w.find('[data-testid="effort-share-revoke"]').trigger('click')
    await w.setProps({ record: baseRecord({ id: 's1', state: 'VISIBLE', version: 7 }) })
    await flushPromises()
    m.confirmRequire.mock.calls[0]![0].accept()
    await flushPromises()
    expect(m.revoke).not.toHaveBeenCalled()
  })

  it('定義スナップショットの取得失敗は再試行を出し、同じチーム・テンプレートで取り直せる', async () => {
    m.createDefinitionSnapshot.mockRejectedValueOnce(httpError(503))
    const { w } = await mountPanel()
    await (w.findComponent('[data-testid="effort-share-template"]') as unknown as VueWrapper).vm.$emit('update:modelValue', 11)
    await flushPromises()
    expect(w.find('[data-testid="effort-share-snapshot-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="effort-share-fields"]').exists()).toBe(false)
    await w.find('[data-testid="effort-share-snapshot-error"] button').trigger('click')
    await flushPromises()
    expect(m.createDefinitionSnapshot).toHaveBeenCalledTimes(2)
    expect(m.createDefinitionSnapshot.mock.calls[1]).toEqual([5, 11])
    expect(w.find('[data-testid="effort-share-snapshot-error"]').exists()).toBe(false)
    expect(w.find('[data-testid="effort-share-fields"]').exists()).toBe(true)
  })
})
