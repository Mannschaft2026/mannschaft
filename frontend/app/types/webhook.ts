/** 配信ログ1件（BE の DeliveryLogResponse）。 */
export interface WebhookDelivery {
  id: number
  endpointId: number
  eventType: string
  /** 宛先が応答しなかったとき（タイムアウト・接続失敗）は null。 */
  statusCode: number | null
  /** RETRYING は送信中（結果がまだ出ていない）。 */
  status: 'SUCCESS' | 'FAILED' | 'RETRYING'
  durationMs: number | null
  sentAt: string
}

export interface IncomingWebhook {
  id: number
  teamId: number
  name: string
  description: string | null
  token: string
  allowedIps: string[]
  targetChannel: string | null
  isActive: boolean
  createdAt: string
}

/** API キー一覧の1件（BE の ApiKeyResponse）。 */
export interface ApiKeyResponse {
  id: number
  scopeType: string
  scopeId: number
  name: string
  description: string | null
  keyPrefix: string
  /** 発行時に選んだ権限。記録を始める前に発行したキーは空。 */
  permissions: string[]
  expiresAt: string | null
  lastUsedAt: string | null
  isActive: boolean
  createdAt: string
}

/** 発行直後の応答（BE の ApiKeyIssuedResponse）。rawKey はこの1回しか返らない。 */
export interface ApiKeyIssueResult extends Omit<ApiKeyResponse, 'isActive' | 'lastUsedAt'> {
  rawKey: string
}

/** 作成・発行の本文の scopeId は BE が Long で受ける。slug は useScopeNumericId で数値 ID にしてから渡す。 */
export interface CreateEndpointBody {
  scopeType: string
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
  scopeType: string
  scopeId: number
  name: string
  description?: string
  allowedIps?: string[]
}

export interface IssueApiKeyBody {
  scopeType: string
  scopeId: number
  name: string
  description?: string
  permissions: string[]
  expiresAt?: string
}
