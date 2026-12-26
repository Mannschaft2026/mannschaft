import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import FormSubmissionDetailDialog from '~/components/form/FormSubmissionDetailDialog.vue'

/**
 * CMP-261226-0551: 差戻しの確認文。受付が終わったフォーム（締切超過・公開終了）は
 * BE が差戻しの再提出も断るので、「再提出できます」と案内しない。
 */
const api = vi.hoisted(() => ({
  getSubmission: vi.fn(), approveSubmission: vi.fn(), rejectSubmission: vi.fn(), returnSubmission: vi.fn(),
}))
const confirmAction = vi.hoisted(() => vi.fn())
mockNuxtImport('useFormApi', () => () => api)
mockNuxtImport('useConfirmDialog', () => () => ({ confirmAction }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn(), getFieldErrors: () => ({}) }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, locale: ref('ja') }))

const stubs = {
  Dialog: { props: ['visible'], template: '<section v-if="visible"><slot /><slot name="footer" /></section>' },
}
const NOW = new Date('2026-12-01T12:00:00Z')

async function pressReturn(status: string, deadline: string | null, beforePress?: () => void) {
  const wrapper = await mountSuspended(FormSubmissionDetailDialog, {
    props: {
      scopeType: 'team', scopeId: 7, submissionId: 5, visible: true,
      template: { id: 1, status, timeline: { deadline }, workflow: { requiresApproval: true }, fields: [] },
    },
    global: { stubs },
  })
  await flushPromises()
  beforePress?.()
  await wrapper.find('.pi-replay').element.closest('button')!.click()
  await flushPromises()
  wrapper.unmount()
  return confirmAction.mock.calls[0]![0].message as string
}

beforeEach(() => {
  vi.useFakeTimers({ toFake: ['Date'] })
  vi.setSystemTime(NOW)
  confirmAction.mockReset()
  api.getSubmission.mockReset().mockResolvedValue({
    data: {
      id: 5, status: 'SUBMITTED', values: [],
      meta: { templateId: 1, submittedBy: 3, submissionCountForUser: 1 },
      audit: { createdAt: NOW.toISOString(), updatedAt: NOW.toISOString() },
    },
  })
})
afterEach(() => { vi.useRealTimers() })

describe('差戻しの確認文', () => {
  it.each([
    ['締切なし', null],
    ['締切前', '2026-12-02T00:00:00Z'],
  ])('公開中で%sなら、再提出できると案内する', async (_, deadline) => {
    expect(await pressReturn('PUBLISHED', deadline)).toBe('forms.submission.return_confirm')
  })

  it('締切を過ぎていたら、再提出できないと案内する', async () => {
    expect(await pressReturn('PUBLISHED', '2026-11-30T00:00:00Z')).toBe('forms.submission.return_confirm_closed')
  })

  it('公開を終了していたら、再提出できないと案内する', async () => {
    expect(await pressReturn('CLOSED', null)).toBe('forms.submission.return_confirm_closed')
  })

  it('開いた後に締切を過ぎたら、押した時点で判定する', async () => {
    const message = await pressReturn('PUBLISHED', '2026-12-01T12:05:00Z', () => vi.setSystemTime(new Date('2026-12-01T12:10:00Z')))
    expect(message).toBe('forms.submission.return_confirm_closed')
  })
})
