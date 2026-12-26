export type WebhookScopeType = 'ORGANIZATION' | 'TEAM'

interface WebhookScoped {
  id: number
  scopeType: WebhookScopeType
  scopeId: number
  name: string
  createdAt: string
}

export interface WebhookEndpointResponse extends WebhookScoped {
  url: string
  isActive: boolean
  description: string | null
  timeoutMs: number
  eventTypes: string[]
  lastDeliveredAt: string | null
  failureCount: number
}

/** 作成の応答。配信の実績（最終配信・失敗回数）は含まない。 */
export interface WebhookEndpointCreatedResponse
  extends Omit<WebhookEndpointResponse, 'lastDeliveredAt' | 'failureCount'> {
  signingSecret: string
}

/** RETRYING は、BE では「送信中」の扱い。 */
export type WebhookDeliveryStatus = 'SUCCESS' | 'FAILED' | 'RETRYING'

export interface WebhookDelivery {
  id: number
  endpointId: number
  eventType: string
  /** 応答コード。応答を得られなかったとき・送信中は null。 */
  statusCode: number | null
  status: WebhookDeliveryStatus
  durationMs: number | null
  sentAt: string
}

export interface IncomingWebhook extends WebhookScoped {
  token: string
  isActive: boolean
  description: string | null
}

export type ApiKeyScopePermission = 'READ_ONLY' | 'READ_WRITE'

export interface ApiKeyResponse extends WebhookScoped {
  keyPrefix: string
  description: string | null
  scopePermission: ApiKeyScopePermission
  isActive: boolean
  lastUsedAt: string | null
  expiresAt: string | null
}

/** 発行の応答。キーの値（rawKey）は、このときだけ返る。 */
export interface ApiKeyIssuedResponse extends ApiKeyResponse {
  rawKey: string
}

export interface CreateEndpointBody {
  scopeType: WebhookScopeType
  scopeId: number
  name: string
  url: string
  description?: string
  timeoutMs?: number
  eventTypes: string[]
}

export interface UpdateEndpointBody {
  name?: string
  url?: string
  description?: string
  timeoutMs?: number
  isActive?: boolean
  eventTypes?: string[]
}

export interface CreateIncomingWebhookBody {
  scopeType: WebhookScopeType
  scopeId: number
  name: string
  description?: string
  allowedIps?: string[]
}

export interface IssueApiKeyBody {
  scopeType: WebhookScopeType
  scopeId: number
  name: string
  description?: string
  scopePermission: ApiKeyScopePermission
  expiresAt?: string
}
