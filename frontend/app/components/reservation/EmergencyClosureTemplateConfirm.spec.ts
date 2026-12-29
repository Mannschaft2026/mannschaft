import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import EmergencyClosureForm from './EmergencyClosureForm.vue'

const confirmAction = vi.fn()
const closeConfirm = vi.fn()
mockNuxtImport('useConfirmDialog', () => () => ({ confirmAction, closeConfirm }))
mockNuxtImport('useReservationPermission', () => () => ({ canManageReservation: computed(() => true), loadPermissions: vi.fn() }))
mockNuxtImport('useApi', () => () => vi.fn().mockResolvedValue({ data: [] }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), info: vi.fn(), warn: vi.fn(), error: vi.fn() }))

type ConfirmOptions = { message: string, header: string, acceptLabel: string, rejectLabel: string, onAccept: () => void }
const value = (wrapper: Awaited<ReturnType<typeof mountSuspended>>, field: string) => (wrapper.get(`[data-testid="closure-${field}"]`).element as HTMLInputElement).value

beforeEach(() => {
  confirmAction.mockReset()
  closeConfirm.mockReset()
})

describe('緊急休業テンプレートの上書き確認', () => {
  it.each(['reason', 'subject', 'body'])('%s の入力を取消時に保持し、承諾で上書きする', async (field) => {
    const wrapper = await mountSuspended(EmergencyClosureForm, { props: { teamId: 'team' } })
    await wrapper.get(`[data-testid="closure-${field}"]`).setValue('入力済み')
    await wrapper.get('[data-testid="closure-template-0"]').trigger('click')
    expect(confirmAction).toHaveBeenCalledTimes(1)
    expect(value(wrapper, field)).toBe('入力済み')
    // 共通確認を拒否した場合、onAccept は呼ばれない。
    await wrapper.get('[data-testid="closure-template-0"]').trigger('click')
    const options = confirmAction.mock.calls[1]![0] as ConfirmOptions
    expect(value(wrapper, field)).toBe('入力済み')
    options.onAccept()
    await wrapper.vm.$nextTick()
    expect(value(wrapper, field)).not.toBe('入力済み')
  }, 60000)

  it('選択済みからカスタムへの変更を取り消すと入力と選択を保つ', async () => {
    const wrapper = await mountSuspended(EmergencyClosureForm, { props: { teamId: 'team' } })
    await wrapper.get('[data-testid="closure-template-0"]').trigger('click')
    expect(confirmAction).not.toHaveBeenCalled()
    await wrapper.get('[data-testid="closure-body"]').setValue('編集した本文')
    await wrapper.get('[data-testid="closure-template-3"]').trigger('click')
    expect(confirmAction).toHaveBeenCalledTimes(1)
    expect(value(wrapper, 'body')).toBe('編集した本文')
    expect((wrapper.vm as unknown as { selectedTemplateIndex: number | null }).selectedTemplateIndex).toBe(0)
    ;(confirmAction.mock.calls[0]![0] as ConfirmOptions).onAccept()
    await wrapper.vm.$nextTick()
    expect(value(wrapper, 'body')).toBe('')
  }, 60000)

  it.each(['ja', 'en', 'zh', 'ko', 'es', 'de'])('%s の確認文を共通確認へ渡す', async (locale) => {
    const messages = JSON.parse(readFileSync(resolve(process.cwd(), 'app/locales', locale, 'reservation.json'), 'utf8').replace(/^\uFEFF/, ''))
    const dialog = messages.emergency_closure.dialog
    expect(dialog.template_title).toBeTruthy()
    expect(dialog.template_confirm).toBeTruthy()
    expect(dialog.template_apply).toBeTruthy()
    if (locale !== 'ja') expect(dialog.template_title + dialog.template_confirm + dialog.template_apply).not.toMatch(/[\u3040-\u30ff]/)
    const wrapper = await mountSuspended(EmergencyClosureForm, { props: { teamId: 'team' } })
    const { $i18n } = useNuxtApp() as unknown as { $i18n: { locale: { value: string }, setLocale: (lang: string) => Promise<void> } }
    const previous = $i18n.locale.value
    try {
      await $i18n.setLocale(locale)
      expect($i18n.locale.value).toBe(locale)
      await wrapper.get('[data-testid="closure-reason"]').setValue('x')
      await wrapper.get('[data-testid="closure-template-0"]').trigger('click')
      expect(confirmAction).toHaveBeenCalledWith(expect.objectContaining({ header: dialog.template_title, message: dialog.template_confirm, acceptLabel: dialog.template_apply }))
    }
    finally {
      await $i18n.setLocale(previous)
    }
  }, 60000)

  it('空欄なら確認せず適用する', async () => {
    const wrapper = await mountSuspended(EmergencyClosureForm, { props: { teamId: 'team' } })
    await wrapper.get('[data-testid="closure-template-0"]').trigger('click')
    expect(confirmAction).not.toHaveBeenCalled()
    expect(value(wrapper, 'reason')).not.toBe('')
  }, 60000)
})
