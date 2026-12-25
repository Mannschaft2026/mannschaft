import type { components } from '~/types/generated'

/**
 * F03.6 安否確認の型。BE の応答の正本は生成型（types/generated）で、ここは別名と必須の指定だけを置く。
 */
type Schemas = components['schemas']

/**
 * BE の応答の形。K は必ず値が返る項目。それ以外は、BE が値の無い項目を省略せず null で返すので null もあり得る
 * （生成型は全項目が「省略可・null 不可」で、この区別を持たない）。
 */
type ApiResponse<T, K extends keyof T> = Required<Pick<T, K>> & { [P in Exclude<keyof T, K>]?: T[P] | null }

export type SafetyResponseStatus = 'SAFE' | 'NEED_SUPPORT' | 'OTHER'

/** 閲覧者本人の回答。未回答なら無い。 */
export type SafetyMyResponse = ApiResponse<Schemas['MySafetyResponse'], 'status'>

/** respondedCount はスコープの ADMIN / DEPUTY_ADMIN にだけ値が入る。 */
export type SafetyCheck = Omit<
  ApiResponse<
    Schemas['SafetyCheckResponse'],
    'id' | 'scopeType' | 'scopeId' | 'title' | 'status' | 'isDrill' | 'totalTargetCount' | 'createdAt'
  >,
  'myResponse'
> & { myResponse?: SafetyMyResponse | null }

/** 退会して個人情報を消した回答者の displayName は空文字で返る。 */
export type SafetyResponder = ApiResponse<
  Schemas['SafetyCheckResultItemResponse'],
  'id' | 'userId' | 'status' | 'respondedAt' | 'displayName'
>

export type SafetyCheckResults = Omit<Required<Schemas['SafetyCheckResultsResponse']>, 'responses'>
  & { responses: SafetyResponder[] }

export type SafetyUnrespondedUser = ApiResponse<Schemas['UnrespondedUserResponse'], 'userId' | 'displayName'>

export type CreateSafetyCheckRequest = Schemas['CreateSafetyCheckRequest']

export interface RespondSafetyCheckRequest {
  status: SafetyResponseStatus
  message?: string
}
