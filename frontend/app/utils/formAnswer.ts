import type { FormFieldResponse, FormFieldType, SubmissionValueRequest, SubmissionValueResponse } from '~/types/form'
import { parseOptionsJson, serializeOptions } from '~/utils/formOptions'
import { parseDatePickerDate, toLocalDateString } from '~/utils/localDate'

/** 1項目ぶんの入力中の回答。 */
export interface AnswerDraft {
  textValue: string
  numberValue: number | null
  dateValue: Date | null
  /** FILE / SIGNATURE の保存済みキー。外したら null。 */
  fileKey: string | null
  isAutoFilled: boolean
}

export function emptyAnswerDraft(): AnswerDraft {
  return { textValue: '', numberValue: null, dateValue: null, fileKey: null, isAutoFilled: false }
}

export function toAnswerDraft(value: SubmissionValueResponse | undefined): AnswerDraft {
  if (!value) return emptyAnswerDraft()
  return {
    textValue: value.textValue ?? '',
    numberValue: value.numberValue,
    dateValue: parseDatePickerDate(value.dateValue),
    fileKey: value.fileKey,
    isAutoFilled: value.isAutoFilled,
  }
}

/** 複数選択の保存値（JSON の文字列配列）が「何も選んでいない」か。読めない値は、空とはみなさない。 */
function isEmptySelection(textValue: string): boolean {
  const parsed = parseOptionsJson(textValue)
  return !parsed.broken && parsed.options.length === 0
}

/** 複数選択で選んでいる値。読めない保存値は 0 件（原文は textValue に残る）。 */
export function selectedOptions(textValue: string): string[] {
  return parseOptionsJson(textValue).options
}

/** 選び直した内容を保存値にする。空の選択は空文字（未回答）。 */
export function toMultiSelectValue(selected: readonly string[] | null): string {
  return selected?.length ? serializeOptions(selected) : ''
}

/** 必須の判定に使う「入力済みか」。規則は BE の B7 と同じ（LABEL は検査しないので常に true）。 */
export function isFieldAnswered(fieldType: FormFieldType, answer: AnswerDraft): boolean {
  switch (fieldType) {
    case 'NUMBER':
      return answer.numberValue !== null
    case 'DATE':
      return answer.dateValue !== null
    case 'CHECKBOX':
      return answer.textValue === 'true'
    case 'FILE':
    case 'SIGNATURE':
      return !!answer.fileKey?.trim()
    case 'LABEL':
      return true
    case 'MULTI_SELECT':
      return !isEmptySelection(answer.textValue)
    default:
      return answer.textValue.trim() !== ''
  }
}

/**
 * 送信する形にする。種類に対応する列だけを持たせる
 * （FILE / SIGNATURE 以外に fileKey があると BE が 400 にする）。
 */
export function toValueRequest(
  field: Pick<FormFieldResponse, 'fieldKey' | 'fieldType'>,
  answer: AnswerDraft,
): SubmissionValueRequest {
  const request: SubmissionValueRequest = {
    fieldKey: field.fieldKey,
    fieldType: field.fieldType,
    isAutoFilled: answer.isAutoFilled,
  }
  switch (field.fieldType) {
    case 'NUMBER':
      if (answer.numberValue !== null) request.numberValue = answer.numberValue
      break
    case 'DATE':
      if (answer.dateValue) request.dateValue = toLocalDateString(answer.dateValue)
      break
    case 'CHECKBOX':
      request.textValue = answer.textValue === 'true' ? 'true' : 'false'
      break
    case 'FILE':
    case 'SIGNATURE':
      if (answer.fileKey) request.fileKey = answer.fileKey
      break
    case 'LABEL':
      break
    case 'MULTI_SELECT':
      // "[]" は BE が入力済みと数えるので、空文字にして送る。
      request.textValue = isEmptySelection(answer.textValue) ? '' : answer.textValue
      break
    default:
      request.textValue = answer.textValue
  }
  return request
}


/**
 * テンプレートから外れた項目の保存済み回答を、そのまま送り返せる形にする。
 * BE は同じ fieldKey の重複と、FILE / SIGNATURE 以外の fileKey を 400 にするので、
 * キーごとに最後の1件を残し、余分な fileKey は落とす。
 */
export function toDetachedValues(
  values: SubmissionValueResponse[],
  templateKeys: ReadonlySet<string>,
): SubmissionValueRequest[] {
  const latest = new Map(values.filter(v => !templateKeys.has(v.fieldKey)).map(v => [v.fieldKey, v]))
  return [...latest.values()].map(value => ({
    fieldKey: value.fieldKey,
    fieldType: value.fieldType,
    textValue: value.textValue ?? undefined,
    numberValue: value.numberValue ?? undefined,
    dateValue: value.dateValue ?? undefined,
    fileKey: value.fieldType === 'FILE' || value.fieldType === 'SIGNATURE' ? value.fileKey ?? undefined : undefined,
    isAutoFilled: value.isAutoFilled,
  }))
}
