import { describe, expect, it } from 'vitest'
import { emptyAnswerDraft, isFieldAnswered, toAnswerDraft, toValueRequest, type AnswerDraft } from '~/utils/formAnswer'
import { SUBMISSION_STATUSES, submissionStatusSeverity } from '~/utils/formSubmissionStatus'
import type { FormFieldType, SubmissionValueResponse } from '~/types/form'

/** CMP-261226-0551: 必須の判定は BE の B7（Answer#isFilledAs）と同じ規則。 */
const draft = (patch: Partial<AnswerDraft> = {}): AnswerDraft => ({ ...emptyAnswerDraft(), ...patch })

describe('isFieldAnswered', () => {
  it.each(['TEXT', 'TEXTAREA', 'SELECT', 'RADIO', 'MULTI_SELECT', 'SEAL'] as FormFieldType[])(
    '%s は空白以外の文字', (type) => {
      expect(isFieldAnswered(type, draft())).toBe(false)
      expect(isFieldAnswered(type, draft({ textValue: ' 　' }))).toBe(false)
      expect(isFieldAnswered(type, draft({ textValue: 'x' }))).toBe(true)
    })

  it('NUMBER は 0 も入力済み', () => {
    expect(isFieldAnswered('NUMBER', draft())).toBe(false)
    expect(isFieldAnswered('NUMBER', draft({ numberValue: 0 }))).toBe(true)
  })

  it('DATE', () => {
    expect(isFieldAnswered('DATE', draft())).toBe(false)
    expect(isFieldAnswered('DATE', draft({ dateValue: new Date(2026, 0, 2) }))).toBe(true)
  })

  it('CHECKBOX はオンだけ', () => {
    expect(isFieldAnswered('CHECKBOX', draft({ textValue: 'false' }))).toBe(false)
    expect(isFieldAnswered('CHECKBOX', draft({ textValue: 'true' }))).toBe(true)
  })

  it.each(['FILE', 'SIGNATURE'] as FormFieldType[])('%s は fileKey', (type) => {
    expect(isFieldAnswered(type, draft({ textValue: 'x' }))).toBe(false)
    expect(isFieldAnswered(type, draft({ fileKey: 'k' }))).toBe(true)
  })

  it('LABEL は検査しない', () => {
    expect(isFieldAnswered('LABEL', draft())).toBe(true)
  })
})

const saved = (patch: Partial<SubmissionValueResponse>): SubmissionValueResponse => ({
  id: 1, submissionId: 2, fieldKey: 'k', fieldType: 'TEXT', textValue: null, numberValue: null,
  dateValue: null, fileKey: null, isAutoFilled: false, createdAt: '2026-01-01T00:00:00', ...patch,
})

describe('toAnswerDraft / toValueRequest', () => {
  it('保存値を入力の形にする（日付は地方時の暦日、fileKey と自動入力の印を保つ）', () => {
    expect(toAnswerDraft(saved({ dateValue: '2026-03-04', fileKey: 'f', isAutoFilled: true }))).toEqual({
      textValue: '', numberValue: null, dateValue: new Date(2026, 2, 4), fileKey: 'f', isAutoFilled: true,
    })
    expect(toAnswerDraft(undefined)).toEqual(emptyAnswerDraft())
  })

  it('CHECKBOX は "true" / "false" を送る', () => {
    const field = { fieldKey: 'c', fieldType: 'CHECKBOX' as const }
    expect(toValueRequest(field, draft())).toEqual({ fieldKey: 'c', fieldType: 'CHECKBOX', textValue: 'false', isAutoFilled: false })
    expect(toValueRequest(field, draft({ textValue: 'true' })).textValue).toBe('true')
  })

  it('種類ごとの列だけを送る', () => {
    const all = draft({ textValue: 't', numberValue: 0, dateValue: new Date(2026, 2, 4), fileKey: 'f' })
    const request = (fieldType: FormFieldType) => toValueRequest({ fieldKey: 'k', fieldType }, all)
    const base = (fieldType: FormFieldType) => ({ fieldKey: 'k', fieldType, isAutoFilled: false })
    expect(request('TEXT')).toEqual({ ...base('TEXT'), textValue: 't' })
    expect(request('NUMBER')).toEqual({ ...base('NUMBER'), numberValue: 0 })
    expect(request('DATE')).toEqual({ ...base('DATE'), dateValue: '2026-03-04' })
    expect(request('FILE')).toEqual({ ...base('FILE'), fileKey: 'f' })
    expect(request('SIGNATURE')).toEqual({ ...base('SIGNATURE'), fileKey: 'f' })
  })

  it('外したファイル・未入力は値を持たない', () => {
    expect(toValueRequest({ fieldKey: 'k', fieldType: 'FILE' }, draft())).toEqual({ fieldKey: 'k', fieldType: 'FILE', isAutoFilled: false })
    expect(toValueRequest({ fieldKey: 'k', fieldType: 'NUMBER' }, draft())).toEqual({ fieldKey: 'k', fieldType: 'NUMBER', isAutoFilled: false })
  })
})

describe('提出の状態', () => {
  it('BE の SubmissionStatus と同じ5種と色', () => {
    expect(SUBMISSION_STATUSES).toEqual(['DRAFT', 'SUBMITTED', 'APPROVED', 'REJECTED', 'RETURNED'])
    expect([...SUBMISSION_STATUSES, 'NEW_CODE'].map(submissionStatusSeverity))
      .toEqual(['secondary', 'info', 'success', 'danger', 'warn', 'info'])
  })
})
