/**
 * F09.8 コルクボード フロントエンド型定義。
 *
 * 既存 (`CorkboardResponse` / `CorkboardCard` / `CorkboardSection`) は Phase 5 までに
 * 作られた古い予想モデルで、`/corkboard` 一覧ページが依存しているため互換維持目的で残置する。
 *
 * Phase B 以降は Phase A バックエンド DTO に厳密整合した下記の型を使うこと:
 *  - {@link CorkboardScope}
 *  - {@link CorkboardSummary}
 *  - {@link CorkboardCardDetail}
 *  - {@link CorkboardGroupDetail}
 *  - {@link CorkboardDetail}
 *
 * バックエンド DTO との 1:1 対応:
 *  - {@link com.mannschaft.app.corkboard.dto.CorkboardResponse} → {@link CorkboardSummary}
 *  - {@link com.mannschaft.app.corkboard.dto.CorkboardDetailResponse} → {@link CorkboardDetail}
 *  - {@link com.mannschaft.app.corkboard.dto.CorkboardCardResponse} → {@link CorkboardCardDetail}
 *  - {@link com.mannschaft.app.corkboard.dto.CorkboardGroupResponse} → {@link CorkboardGroupDetail}
 */

// ===== 旧型（Phase 5 互換のため残置。新規実装では使わない） =====

export type CardType = 'NOTE' | 'IMAGE' | 'LINK' | 'CHECKLIST' | 'FILE'

/**
 * バックエンド `CorkboardResponse` (Java) に対応する TS 型。
 * F09.8 Phase A2: 旧フィールド (`title` / `description` / `cardCount` / `isArchived` / `sections`) は
 * バックエンド実体に存在しないため除去し、実フィールド (`name` / `backgroundStyle` / `editPolicy` /
 * `isDefault` / `version` / `ownerId`) に揃える。
 */
export interface CorkboardResponse {
  id: number
  scope: { scopeType: CorkboardScope; scopeId: number | null }
  ownerId: number | null
  name: string
  settings: { backgroundStyle: string | null; editPolicy: string | null; isDefault: boolean }
  version: number | null
  audit: { createdAt: string; updatedAt: string | null }
}

export interface CorkboardCard {
  id: number
  boardId: number
  sectionId: number | null
  cardType: CardType
  title: string
  content: string | null
  color: string | null
  positionX: number
  positionY: number
  width: number
  height: number
  isPinned: boolean
  isArchived: boolean
  imageUrl: string | null
  linkUrl: string | null
  checklistItems: Array<{ text: string; checked: boolean }> | null
  createdBy: { id: number; displayName: string } | null
  createdAt: string
  updatedAt: string
}

// ===== 新型（Phase A バックエンド DTO 整合） =====

/** ボードのスコープ種別 */
export type CorkboardScope = 'PERSONAL' | 'TEAM' | 'ORGANIZATION'

/** ボードの編集ポリシー */
export type CorkboardEditPolicy = 'ADMIN_ONLY' | 'ALL_MEMBERS'

/** ボードの背景スタイル */
export type CorkboardBackgroundStyle = 'CORK' | 'WHITE' | 'DARK'

/** カード本体の種別（バックエンド `card_type` と同一表記） */
export type CorkboardCardType = 'REFERENCE' | 'MEMO' | 'URL' | 'SECTION_HEADER'

/**
 * 参照カードの参照先種別。
 *
 * 設計書 §4 で公式に列挙されているのは `CHAT_MESSAGE` / `TIMELINE_POST` / `BULLETIN_THREAD`
 * / `BLOG_POST` / `FILE` の 5 種だが、Phase C のフォームでは将来拡張枠として
 * `TEAM` / `ORGANIZATION` / `EVENT` / `DOCUMENT` / `URL` も選べるようにする
 * （バックエンドの `referenceType` は `Size(max=30)` の自由文字列で受ける）。
 */
export type CorkboardReferenceType =
  | 'CHAT_MESSAGE'
  | 'TIMELINE_POST'
  | 'BULLETIN_THREAD'
  | 'BLOG_POST'
  | 'FILE'
  | 'TEAM'
  | 'ORGANIZATION'
  | 'EVENT'
  | 'DOCUMENT'
  | 'URL'

/** カードのカラーラベル（設計書 §3 corkboard_cards.color） */
export type CorkboardColor = 'WHITE' | 'YELLOW' | 'RED' | 'BLUE' | 'GREEN' | 'PURPLE' | 'GRAY'

/** カードのサイズプリセット */
export type CorkboardCardSize = 'SMALL' | 'MEDIUM' | 'LARGE'

/**
 * ボード一覧レスポンス（{@link com.mannschaft.app.corkboard.dto.CorkboardResponse} と 1:1）。
 */
export type CorkboardSummary = CorkboardResponse

// ===== CorkboardCardDetail のネスト化 DTO =====

export interface CardReferenceDto {
  sectionId: number | null
  cardType: CorkboardCardType | string
  referenceType: CorkboardReferenceType | string | null
  referenceId: number | null
  contentSnapshot: string | null
}

export interface CardContentDto {
  title: string | null
  body: string | null
  url: string | null
  ogTitle: string | null
  ogImageUrl: string | null
  ogDescription: string | null
}

export interface CardLayoutDto {
  positionX: number
  positionY: number
  zIndex: number | null
  cardSize: CorkboardCardSize | string | null
}

export interface CardStyleDto {
  colorLabel: CorkboardColor | string | null
  noteColor: string | null
}

export interface CardStateDto {
  isArchived: boolean
  isPinned: boolean
  pinnedAt: string | null
  autoArchiveAt: string | null
  isRefDeleted: boolean
}

export interface CardAuditDto {
  userNote: string | null
  createdBy: number | null
  createdAt: string
  updatedAt: string
}

/**
 * カード詳細（{@link com.mannschaft.app.corkboard.dto.CorkboardCardResponse} と 1:1）。
 *
 * Wave 2-A でネスト化:
 *  - reference: sectionId / cardType / referenceType / referenceId / contentSnapshot
 *  - content:   title / body / url / ogTitle / ogImageUrl / ogDescription
 *  - layout:    positionX / positionY / zIndex / cardSize
 *  - style:     colorLabel / noteColor
 *  - state:     isArchived / isPinned / pinnedAt / autoArchiveAt / isRefDeleted
 *  - audit:     userNote / createdBy / createdAt / updatedAt
 */
export interface CorkboardCardDetail {
  id: number
  corkboardId: number
  reference: CardReferenceDto
  content: CardContentDto
  layout: CardLayoutDto
  style: CardStyleDto
  state: CardStateDto
  audit: CardAuditDto
}

/**
 * セクション詳細（{@link com.mannschaft.app.corkboard.dto.CorkboardGroupResponse} と 1:1）。
 */
export interface CorkboardGroupDetail {
  id: number
  corkboardId: number
  name: string
  isCollapsed: boolean
  positionX: number
  positionY: number
  width: number
  height: number
  displayOrder: number
  createdAt: string
  updatedAt: string
}

/**
 * カード作成リクエスト（{@link com.mannschaft.app.corkboard.dto.CreateCardRequest} と 1:1）。
 *
 * - JSON は camelCase（バックエンド DTO と完全整合）。
 * - `cardType` は必須。`REFERENCE` の場合は `referenceType` + `referenceId` 必須、
 *   `URL` の場合は `url` 必須、`MEMO` / `SECTION_HEADER` の場合は `title` または `body` を使う。
 * - `positionX` / `positionY` はバックエンド側で 0 デフォルト扱い。フロントから明示送信する。
 */
export interface CreateCardRequest {
  cardType: CorkboardCardType
  referenceType?: CorkboardReferenceType | string | null
  referenceId?: number | null
  title?: string | null
  body?: string | null
  url?: string | null
  colorLabel?: CorkboardColor | null
  cardSize?: CorkboardCardSize | null
  positionX?: number | null
  positionY?: number | null
  zIndex?: number | null
  userNote?: string | null
  /** ISO 8601 (`yyyy-MM-ddTHH:mm:ss`) 形式の自動アーカイブ日時 */
  autoArchiveAt?: string | null
}

/**
 * カード更新リクエスト（{@link com.mannschaft.app.corkboard.dto.UpdateCardRequest} と 1:1）。
 *
 * カード種別 (`cardType`) と参照先 (`referenceType` / `referenceId`) は変更不可。
 * 必要なフィールドのみを送る部分更新を許容する（null は明示クリア、undefined は無変更）。
 */
export interface UpdateCardRequest {
  title?: string | null
  body?: string | null
  url?: string | null
  colorLabel?: CorkboardColor | null
  cardSize?: CorkboardCardSize | null
  positionX?: number | null
  positionY?: number | null
  zIndex?: number | null
  userNote?: string | null
  autoArchiveAt?: string | null
}

/**
 * F09.8.1 / F09.8 件3': カードピン止めトグルリクエスト
 * （{@link com.mannschaft.app.corkboard.dto.PinCardRequest} と 1:1）。
 *
 * - `isPinned` のみ必須。
 * - `userNote` / `noteColor` は pin 時のみ書き込まれる任意フィールド（後方互換のため optional）。
 *   アンピン時 (`isPinned=false`) に渡しても無視される（既存値が残る付箋メタファ）。
 */
export interface PinCardRequest {
  isPinned: boolean
  /** 付箋メモ本文（任意）。null/undefined のときは既存値を変更しない */
  userNote?: string | null
  /** 付箋色（任意。CorkboardColor と同じ列挙）。null/undefined のときはカラーラベルと同色扱い */
  noteColor?: CorkboardColor | string | null
}

/**
 * セクション作成リクエスト（{@link com.mannschaft.app.corkboard.dto.CreateGroupRequest} と 1:1）。
 *
 * - `name` のみ必須（最大 100 文字）。
 * - `isCollapsed` / 位置・サイズ / `displayOrder` は任意（バックエンド側でデフォルト値補完）。
 *
 * 注: バックエンド DTO に `description` フィールドは存在しないため Phase E では扱わない。
 * 将来 DDL 追加時に併せて追加する。
 */
export interface CreateGroupRequest {
  name: string
  isCollapsed?: boolean | null
  positionX?: number | null
  positionY?: number | null
  width?: number | null
  height?: number | null
  displayOrder?: number | null
}

/**
 * セクション更新リクエスト（{@link com.mannschaft.app.corkboard.dto.UpdateGroupRequest} と 1:1）。
 *
 * バックエンド DTO のフィールドは {@link CreateGroupRequest} と同一。
 */
export interface UpdateGroupRequest {
  name: string
  isCollapsed?: boolean | null
  positionX?: number | null
  positionY?: number | null
  width?: number | null
  height?: number | null
  displayOrder?: number | null
}

// ===== F09.8 Phase F: WebSocket リアルタイム同期 =====

/**
 * バックエンド `CorkboardEvent.Type` と 1:1 対応するイベント種別。
 *
 * Jackson は enum を name() (大文字スネークケース) で出力するため、
 * 受信ペイロードの `eventType` フィールドは下記いずれかの文字列となる。
 *
 * 参照: {@code com.mannschaft.app.corkboard.event.CorkboardEvent.Type}
 */
export type CorkboardEventType =
  | 'CARD_CREATED'
  | 'CARD_MOVED'
  | 'CARD_UPDATED'
  | 'CARD_DELETED'
  | 'CARD_ARCHIVED'
  | 'SECTION_CREATED'
  | 'SECTION_UPDATED'
  | 'SECTION_DELETED'
  | 'CARD_SECTION_CHANGED'
  | 'BOARD_DELETED'

/**
 * STOMP `/topic/corkboard/{boardId}` で受信する WebSocket イベントのペイロード。
 *
 * バックエンド record `CorkboardEvent(boardId, eventType, cardId, sectionId, card, section)`
 * に厳密整合。Jackson のデフォルト挙動で record フィールドは camelCase そのままシリアライズされる。
 *
 *  - `CARD_*` / `CARD_SECTION_CHANGED` : `cardId` 設定（`sectionId` は CARD_SECTION_CHANGED のみ）
 *  - `SECTION_*`                       : `sectionId` 設定
 *  - `BOARD_DELETED`                   : `cardId` / `sectionId` ともに null
 *
 * 件B 拡張 (2026-05-03): フロント局所更新のために以下のペイロードも配信される。
 *  - `card`    : CARD_CREATED / CARD_UPDATED / CARD_MOVED / CARD_ARCHIVED /
 *                CARD_SECTION_CHANGED 時に同梱される完成 DTO。
 *                CARD_DELETED 時は同梱しない（フロントは cardId で filter）。
 *  - `section` : SECTION_CREATED / SECTION_UPDATED 時に同梱される完成 DTO。
 *                SECTION_DELETED 時は同梱しない（フロントは sectionId で filter）。
 *  - 旧バックエンド（payload なし）からの受信時は `card` / `section` ともに `undefined` で
 *    届くため、フロントは `null` フォールバックでフルリロードする実装にする。
 */
export interface CorkboardEventPayload {
  boardId: number
  eventType: CorkboardEventType
  cardId: number | null
  sectionId: number | null
  /**
   * 件B: CARD_* イベント時に同梱されるカード DTO。
   * 旧 BE / CARD_DELETED では `undefined` または `null`。
   */
  card?: CorkboardCardDetail | null
  /**
   * 件B: SECTION_* イベント時に同梱されるセクション DTO。
   * 旧 BE / SECTION_DELETED では `undefined` または `null`。
   */
  section?: CorkboardGroupDetail | null
}

/**
 * ボード詳細レスポンス（{@link com.mannschaft.app.corkboard.dto.CorkboardDetailResponse} と 1:1）。
 */
/** Wire representation returned by the board detail endpoints. */
export interface CorkboardDetailResponse {
  id: number
  scope: { scopeType: CorkboardScope; scopeId: number | null }
  ownerId: number | null
  name: string
  settings: { backgroundStyle: string; editPolicy: string; isDefault: boolean }
  version: number
  boardContent: { cards: CorkboardCardDetail[]; groups: CorkboardGroupDetail[]; createdAt: string; updatedAt: string }
  viewerCanEdit: boolean
}

export interface CorkboardDetail {
  id: number
  scopeType: CorkboardScope
  scopeId: string | null
  ownerId: number | null
  name: string
  backgroundStyle: CorkboardBackgroundStyle | string
  editPolicy: CorkboardEditPolicy | string
  isDefault: boolean
  version: number
  cards: CorkboardCardDetail[]
  groups: CorkboardGroupDetail[]
  createdAt: string
  updatedAt: string
  /**
   * F09.8 件A: 現在の閲覧ユーザーがこのボードを編集可能か。
   *
   * バックエンド `CorkboardPermissionService#canEdit` と同じロジックで判定済み。
   * フロントは編集ボタンの disabled 制御にこの値をそのまま使う。
   *
   * - PERSONAL: 所有者のみ true
   * - 共有 ADMIN_ONLY: ADMIN/DEPUTY_ADMIN のみ true
   * - 共有 ALL_MEMBERS: メンバー全員 true
   */
  viewerCanEdit: boolean
}
