import type { components } from '~/types/generated'

/**
 * F03.6 安否確認の型。BE の応答の正本は生成型（types/generated）で、ここは別名と必須の指定だけを置く。
 * 生成型は全項目が省略可なので、BE が必ず返す項目を {@link Required} で示す。
 */
type Schemas = components['schemas']
type WithRequired<T, K extends keyof T> = T & Required<Pick<T, K>>

export type SafetyResponseStatus = 'SAFE' | 'NEED_SUPPORT' | 'OTHER'

/** 閲覧者本人の回答。未回答なら無い。 */
export type SafetyMyResponse = WithRequired<Schemas['MySafetyResponse'], 'status'>

/** respondedCount はスコープの ADMIN / DEPUTY_ADMIN にだけ値が入る。 */
export type SafetyCheck = Omit<
  WithRequired<
    Schemas['SafetyCheckResponse'],
    'id' | 'scopeType' | 'scopeId' | 'title' | 'status' | 'isDrill' | 'totalTargetCount' | 'createdAt'
  >,
  'myResponse'
> & { myResponse?: SafetyMyResponse | null }

export type SafetyResponder = WithRequired<
  Schemas['SafetyCheckResultItemResponse'],
  'id' | 'userId' | 'status' | 'respondedAt' | 'displayName'
>

export type SafetyCheckResults = Omit<Required<Schemas['SafetyCheckResultsResponse']>, 'responses'>
  & { responses: SafetyResponder[] }

export type SafetyUnrespondedUser = WithRequired<Schemas['UnrespondedUserResponse'], 'userId' | 'displayName'>

export type CreateSafetyCheckRequest = Schemas['CreateSafetyCheckRequest']

export interface RespondSafetyCheckRequest {
  status: SafetyResponseStatus
  message?: string
}
