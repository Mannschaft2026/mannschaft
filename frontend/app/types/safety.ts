import type { components } from '~/types/generated'

/**
 * F03.6 安否確認の型。BE の応答の正本は生成型（types/generated）で、ここは別名と必須の指定だけを置く。
 * 生成型は全項目が省略可なので、BE が必ず返す項目を {@link Required} で示す。
 *
 * TODO(CMP-261225-1334): `& { ... }` で足している項目（respondedCount / myResponse / displayName / avatarUrl）は、
 * BE の DTO に追加され openapi.json が再生成されるまでの暫定。再生成後はこのファイルの足し込みを外す。
 */
type Schemas = components['schemas']

export type SafetyResponseStatus = 'SAFE' | 'NEED_SUPPORT' | 'OTHER'

/** 閲覧者本人の回答。未回答なら null。 */
export interface SafetyMyResponse {
  status: string
  message?: string | null
  respondedAt?: string | null
}

export type SafetyCheck = Schemas['SafetyCheckResponse']
  & Required<Pick<Schemas['SafetyCheckResponse'], 'id' | 'scopeType' | 'scopeId' | 'title' | 'status' | 'isDrill' | 'totalTargetCount' | 'createdAt'>>
  & {
    /** 回答数。スコープの ADMIN / DEPUTY_ADMIN にだけ値が入り、それ以外は null。 */
    respondedCount?: number | null
    myResponse?: SafetyMyResponse | null
  }

export type SafetyResponder = Schemas['SafetyResponseResponse']
  & Required<Pick<Schemas['SafetyResponseResponse'], 'id' | 'userId' | 'status' | 'respondedAt'>>
  & { displayName: string, avatarUrl?: string | null }

export type SafetyCheckResults = Omit<Required<Schemas['SafetyCheckResultsResponse']>, 'responses'>
  & { responses: SafetyResponder[] }

export type SafetyUnrespondedUser = Required<Pick<Schemas['UnrespondedUserResponse'], 'userId' | 'displayName'>>
  & { avatarUrl?: string | null }

export type CreateSafetyCheckRequest = Schemas['CreateSafetyCheckRequest']

export interface RespondSafetyCheckRequest {
  status: SafetyResponseStatus
  message?: string
}
