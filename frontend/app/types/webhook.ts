export type WebhookScopeType = 'ORGANIZATION' | 'TEAM'

/** 送信形式。GENERIC は共通の JSON、SLACK は Slack の Incoming Webhook 用。 */
export type WebhookDeliveryFormat = 'GENERIC' | 'SLACK'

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
  deliveryFormat: WebhookDeliveryFormat
  lastDeliveredAt: string | null
  /** 連続失敗回数。 */
  failureCount: number
  /** 失敗の連続で自動停止した日時。自動停止していなければ null。 */
  autoDisabledAt: string | null
}

/** 作成の応答。配信の実績（最終配信・失敗回数・自動停止）は含まない。 */
export interface WebhookEndpointCreatedResponse
  extends Omit<WebhookEndpointResponse, 'lastDeliveredAt' | 'failureCount' | 'autoDisabledAt'> {
  /** 署名用の鍵。このときだけ返る。 */
  signingSecret: string
}

/** PENDING は初回の送信待ち、RETRYING は失敗して再送待ち、FAILED は再送し尽くした失敗。 */
export type WebhookDeliveryStatus = 'PENDING' | 'SENDING' | 'SUCCESS' | 'FAILED' | 'RETRYING'

/** 届けられなかった理由。EXPIRED 以降は、送らずに終えた理由。 */
export type WebhookDeliveryFailureReason =
  | 'HTTP_STATUS'
  | 'TIMEOUT'
  | 'INVALID_URL'
  | 'UNRESOLVED_HOST'
  | 'BLOCKED_ADDRESS'
  | 'TLS'
  | 'CONNECTION'
  | 'EXPIRED'
  | 'ENDPOINT_STOPPED'
  | 'NO_LONGER_DELIVERABLE'

export interface WebhookDelivery {
  id: number
  endpointId: number
  eventType: string
  /** 応答コード。応答を得られなかったとき・送信待ち・送信中は null。 */
  statusCode: number | null
  status: WebhookDeliveryStatus
  /** 直近の失敗の理由。まだ失敗していない・成功した・理由が分からないときは null。 */
  failureReason: WebhookDeliveryFailureReason | null
  /** これまでに予約した自動再送の回数（0〜3）。まだ終わっていない再送も含む。 */
  retryCount: number
  /** 次に送る時刻。PENDING・RETRYING のときだけ意味を持つ。 */
  nextAttemptAt: string | null
  durationMs: number | null
  sentAt: string
}

/** テスト送信の結果。届かなくても 200 で返る。 */
export interface WebhookTestResult {
  success: boolean
  /** 応答コード。応答を得られなかったときは null。 */
  statusCode: number | null
  failureReason: WebhookDeliveryFailureReason | null
  deliveryFormat: WebhookDeliveryFormat
}

export interface IncomingWebhook extends WebhookScoped {
  token: string
  isActive: boolean
  description: string | null
}

/** 作成の応答。伏せていない token と受信 URL は、このときだけ返る。 */
export interface IncomingWebhookCreatedResponse extends IncomingWebhook {
  webhookUrl: string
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
  deliveryFormat?: WebhookDeliveryFormat
}

export interface UpdateEndpointBody {
  name?: string
  url?: string
  description?: string
  timeoutMs?: number
  isActive?: boolean
  eventTypes?: string[]
  deliveryFormat?: WebhookDeliveryFormat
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
