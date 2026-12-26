/**
 * フォーム管理画面のテストの共通部品。部品は本物を描き、差し替えるのは API の境界（useApi）と通知だけ。
 */
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { vi } from 'vitest'

export interface ApiOptions { method?: string, body?: Record<string, unknown> }

export const apiMock = vi.fn<(url: string, options?: ApiOptions) => Promise<unknown>>()

export function httpError(status: number, code?: string, extra: Record<string, unknown> = {}) {
  return Object.assign(new Error(`HTTP ${status}`), {
    statusCode: status,
    data: { error: { code, message: `${code ?? status} の説明`, ...extra } },
  })
}

/** `GET /api/v1/...` の形（クエリは除く）の呼び出し一覧。 */
export function calls(): string[] {
  return apiMock.mock.calls.map(([url, options]) => `${options?.method ?? 'GET'} ${url.split('?')[0]}`)
}

export function bodyOf(method: string, path: string): Record<string, unknown> | undefined {
  return apiMock.mock.calls.findLast(([url, o]) => (o?.method ?? 'GET') === method && url.split('?')[0] === path)?.[1]?.body
}

export const paged = <T>(data: T[]) => ({ data, meta: { total: data.length, page: 0, size: 20, totalPages: 1 } })

export function fieldOf(over: Record<string, unknown> = {}) {
  return {
    id: 1, templateId: 5, fieldKey: 'field_1', fieldLabel: '項目1', fieldType: 'TEXT', isRequired: false, sortOrder: 0,
    autoFillKey: null, optionsJson: null, placeholder: null, ...over,
  }
}

export function templateOf(over: {
  id?: number, status?: string, name?: string, description?: string | null, deadline?: string | null,
  targetCount?: number, max?: number, requiresApproval?: boolean, fields?: unknown[]
} = {}) {
  return {
    id: over.id ?? 5,
    status: over.status ?? 'DRAFT',
    scope: { scopeType: 'team', scopeId: 42 },
    content: { name: over.name ?? '参加届', description: over.description ?? null, icon: null, color: null, sortOrder: 0 },
    workflow: { requiresApproval: over.requiresApproval ?? true, workflowTemplateId: null, isSealOnPdf: false },
    editPolicy: { allowEditAfterSubmit: false, autoFillEnabled: false, maxSubmissionsPerUser: over.max ?? 0 },
    stats: { submissionCount: 0, targetCount: over.targetCount ?? 0, presetId: null },
    timeline: { deadline: over.deadline ?? null, publishedAt: null, closedAt: null },
    audit: { version: 0, createdBy: 7, createdAt: '2026-03-04T10:00:00+09:00', updatedAt: '2026-03-04T10:00:00+09:00' },
    fields: over.fields ?? [fieldOf()],
  }
}

export function valueOf(over: Record<string, unknown>) {
  return {
    id: 1, submissionId: 9, fieldKey: 'field_1', fieldType: 'TEXT', textValue: null, numberValue: null,
    dateValue: null, fileKey: null, isAutoFilled: false, createdAt: '2026-03-04T10:00:00+09:00', ...over,
  }
}

export function submissionOf(over: { id?: number, status?: string, submittedBy?: number | null, values?: unknown[] } = {}) {
  return {
    id: over.id ?? 9,
    status: over.status ?? 'SUBMITTED',
    scope: { scopeType: 'team', scopeId: 42 },
    meta: {
      templateId: 5, submittedBy: over.submittedBy === undefined ? 7 : over.submittedBy, workflowRequestId: null,
      submissionCountForUser: 2, version: 0, templateName: '参加届',
    },
    pdf: { pdfFileKey: null },
    audit: { createdAt: '2026-03-05T10:00:00+09:00', updatedAt: '2026-03-06T10:00:00+09:00' },
    values: over.values ?? [],
  }
}

/** 文字が一致（前後の空白を除く）するボタン、または aria-label が一致するボタン。 */
export function buttonsOf(wrapper: VueWrapper, name: string) {
  return wrapper.findAll('button').filter(b => b.attributes('aria-label') === name || b.text().trim() === name)
}

export async function press(wrapper: VueWrapper, name: string, index = 0) {
  const button = buttonsOf(wrapper, name)[index]
  if (!button) throw new Error(`ボタンが無い: ${name}`)
  await button.trigger('click')
  await flushPromises()
}

export function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}

/** テスト環境の既定は英語なので、日本語の文言で検査できるようにする。 */
export async function useJapanese() {
  const i18n = useNuxtApp().$i18n as unknown as { setLocale: (locale: string) => Promise<void> }
  await i18n.setLocale('ja')
}

/** 表示中の確認ダイアログを承諾／取消する（実物の ConfirmDialog を操作する）。 */
export async function answerConfirm(wrapper: VueWrapper, accept: boolean) {
  const button = wrapper.find(accept ? '.p-confirmdialog-accept-button' : '.p-confirmdialog-reject-button')
  if (!button.exists()) throw new Error('確認ダイアログが出ていない')
  await button.trigger('click')
  await flushPromises()
}

export function confirmMessage(wrapper: VueWrapper): string {
  const message = wrapper.find('.p-confirmdialog-message')
  return message.exists() ? message.text() : ''
}
