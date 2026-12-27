import type { TemplateStepRequest, TemplateStepResponse } from '~/types/workflow'

/** 承認ステップの入力中の値。 */
export interface StepDraft {
  key: number
  name: string
  /** 空文字は未選択（既存のステップに値が無い場合。黙って補わず選ばせる）。 */
  approvalType: 'ALL' | 'ANY' | ''
  approverUserIds: number[]
  /** 既存ステップがユーザー指定でない（ロール指定など）。承認者を選び直すまで保存しない。 */
  roleBased: boolean
  autoApproveDays: number | null
}

export interface StepErrors {
  name?: string
  approvers?: string
  condition?: string
}

export const MAX_STEPS = 3
export const STEP_NAME_MAX = 100

let nextKey = 0

export function newStepDraft(): StepDraft {
  return { key: ++nextKey, name: '', approvalType: 'ALL', approverUserIds: [], roleBased: false, autoApproveDays: null }
}

/** `'[1,2]'` を ID の配列にする。この形でない古い値は空にして、選び直すまで保存させない（承認者は必須）。 */
function parseUserIds(value: string | null): number[] {
  if (!value || !/^\s*\[\s*(\d+(\s*,\s*\d+)*)?\s*\]\s*$/.test(value)) return []
  return JSON.parse(value) as number[]
}

export function toStepDraft(step: TemplateStepResponse): StepDraft {
  const roleBased = step.approverType !== 'USER'
  return {
    key: ++nextKey,
    name: step.name ?? '',
    approvalType: step.approvalType === 'ALL' || step.approvalType === 'ANY' ? step.approvalType : '',
    approverUserIds: roleBased ? [] : parseUserIds(step.approverUserIds),
    roleBased,
    autoApproveDays: step.autoApproveDays,
  }
}

export function toStepRequest(step: StepDraft, index: number): TemplateStepRequest {
  return {
    stepOrder: index + 1,
    name: step.name.trim(),
    approvalType: step.approvalType,
    approverType: 'USER',
    approverUserIds: JSON.stringify(step.approverUserIds),
    autoApproveDays: step.autoApproveDays ?? undefined,
  }
}
