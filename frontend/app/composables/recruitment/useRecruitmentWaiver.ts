import type { components } from '~/types/generated'

type Schema = components['schemas']
type AnchorDto = Schema['RecruitmentNoShowWaiverAnchorResponse']
type CandidateDto = Schema['RecruitmentNoShowWaiverCandidateResponse']
type PreviewDto = Schema['RecruitmentNoShowWaiverPreviewResponse']
type ResultDto = Schema['RecruitmentNoShowWaiverResponse']
export type RecruitmentWaiverOutcome = NonNullable<PreviewDto['outcome']>
export type RecruitmentWaiverAnchor = AnchorDto & { anchorRecordId: number; recordedAt: string }
export type RecruitmentWaiverCandidate = CandidateDto & { noShowRecordId: number; recordedAt: string }
export type RecruitmentWaiverPreview = PreviewDto & { selectedCount: number; outcome: RecruitmentWaiverOutcome; previewFingerprint: string }
export type RecruitmentWaiverResult = ResultDto & { operationId: string; selectedCount: number; outcome: RecruitmentWaiverOutcome }
const validId = (value: unknown): value is number => typeof value === 'number' && Number.isSafeInteger(value) && value > 0
const validCount = (value: unknown): value is number => typeof value === 'number' && Number.isSafeInteger(value) && value >= 0
const textPresent = (value: unknown): value is string => typeof value === 'string' && value.length > 0
const validOutcome = (value: unknown): value is RecruitmentWaiverOutcome => value === 'LIFTED' || value === 'CONTINUES' || value === 'LIFTED_WITH_REMAINING_RESTRICTION'
function validAnchor(value: AnchorDto): value is RecruitmentWaiverAnchor { return validId(value.anchorRecordId) && textPresent(value.recordedAt) }
function validCandidate(value: CandidateDto): value is RecruitmentWaiverCandidate { return validId(value.noShowRecordId) && textPresent(value.recordedAt) }
function validPreview(value: PreviewDto): value is RecruitmentWaiverPreview { return validCount(value.selectedCount) && validOutcome(value.outcome) && textPresent(value.previewFingerprint) }
function validResult(value: ResultDto): value is RecruitmentWaiverResult { return textPresent(value.operationId) && validCount(value.selectedCount) && validOutcome(value.outcome) }

/** 免除APIの公開レスポンスを検証し、欠落を成功や空件として扱わない。 */
export function useRecruitmentWaiver() {
  const api = useApi()
  const base = (type: string, id: string) => `/api/v1/scopes/${encodeURIComponent(type)}/${encodeURIComponent(id)}`
  return {
    async anchors(type: string, id: string, page: number) {
      const response = await api<Schema['PagedResponseRecruitmentNoShowWaiverAnchorResponse']>(`${base(type, id)}/no-show-waiver-anchors?page=${page}`)
      if (!Array.isArray(response.data) || !response.data.every(validAnchor) || !validCount(response.meta?.total)) throw new Error('募集免除の対象一覧が不完全です')
      return { data: response.data, meta: { total: response.meta.total } }
    },
    async candidates(type: string, id: string, anchor: number) {
      const response = await api<Schema['ApiResponseListRecruitmentNoShowWaiverCandidateResponse']>(`${base(type, id)}/no-shows/${anchor}/waivers/candidates`)
      if (!Array.isArray(response.data) || !response.data.every(validCandidate)) throw new Error('募集免除の欠席記録が不完全です')
      return { data: response.data }
    },
    async preview(type: string, id: string, anchor: number, selectedNoShowIds: number[]) {
      const body: Schema['RecruitmentNoShowWaiverPreviewRequest'] = { selectedNoShowIds }
      const response = await api<Schema['ApiResponseRecruitmentNoShowWaiverPreviewResponse']>(`${base(type, id)}/no-shows/${anchor}/waivers/preview`, { method: 'POST', body })
      if (!response.data || !validPreview(response.data)) throw new Error('募集免除の試算結果が不完全です')
      return { data: response.data }
    },
    async confirm(type: string, id: string, anchor: number, body: Schema['RecruitmentNoShowWaiverConfirmRequest']) {
      const response = await api<Schema['ApiResponseRecruitmentNoShowWaiverResponse']>(`${base(type, id)}/no-shows/${anchor}/waivers`, { method: 'POST', body })
      if (!response.data || !validResult(response.data)) throw new Error('募集免除の確定結果が不完全です')
      return { data: response.data }
    },
  }
}
