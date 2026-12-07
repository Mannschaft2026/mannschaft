/**
 * F01.5 チーム間フレンド関係 型定義（フォロー・フレンド関係・公開設定）。
 *
 * バックエンド DTO（{@code com.mannschaft.app.social.dto}）に対応する
 * TypeScript 型。JSON プロパティ名は camelCase 記法で統一する
 * （バックエンド側 {@code @JsonProperty(camelCase)} および Jackson デフォルト設定と整合）。
 */

import type { components } from '~/types/generated'

/** 新規APIはOpenAPI生成型を正本にする。 */
export type PendingTeamFollowView = components['schemas']['PendingTeamFollowView']
export type PendingTeamFollowListResponse = components['schemas']['PendingTeamFollowListResponse']

/** 過去転送投稿の扱い（フォロー解除時） */
export type PastForwardHandling = 'KEEP' | 'SOFT_DELETE' | 'ARCHIVE'

/** 一覧系の共通ページネーションメタ情報（オフセットベース） */
export interface FriendsPagination {
  /** 現在のページ番号（0 始まり） */
  page: number
  /** 1 ページあたりの件数 */
  size: number
  /** 総件数 */
  totalElements: number
  /** 総ページ数 */
  totalPages: number
  /** 次ページが存在するか */
  hasNext: boolean
}

/** フレンドチーム一覧の 1 エントリ */
export interface TeamFriendView {
  /** team_friends.id */
  teamFriendId: number
  /** 相手チーム ID（閲覧者視点） */
  friendTeamId: number
  /** 相手チーム名（非公開時は空になり得る） */
  friendTeamName: string | null
  /**
   * フレンド関係の公開フラグ。
   * API の JSON キーは "public"（BE TeamFriendView の @JsonProperty("public")、生成型 TeamFriendView.public）。
   * isPublic ではない点に注意（リクエスト SetVisibilityRequest は isPublic）。
   */
  public: boolean
  /** フレンド関係成立日時（ISO 8601） */
  establishedAt: string
}

/** フレンドチーム一覧レスポンス */
export interface TeamFriendListResponse {
  /** フレンドチーム一覧 */
  data: TeamFriendView[]
  /** ページング情報 */
  pagination: FriendsPagination
}

/** フォロー先はチーム ID と slug のどちらか一方を指定する。 */
export type FollowTeamTarget =
  | { targetTeamId: number, targetTeamSlug?: never }
  | { targetTeamSlug: string, targetTeamId?: never }

/** 操作発行 API が返す、サーバーで管理する操作情報。 */
export interface FriendFollowOperation {
  operationId: string
  expiresAt: string
  targetTeamId: number
}

export type FollowTeamRequest = FollowTeamTarget & {
  /** 挨拶コメント（任意、最大 300 文字） */
  comment?: string
  /** 操作発行 API から受け取った ID */
  operationId: string
}

interface FollowPair {
  followerTeamId: number
  followedTeamId: number
}

/** 201 確定応答。 */
export interface FollowTeamSuccess extends FollowPair {
  followId: number
  mutual: boolean
  teamFriendId?: number | null
  establishedAt?: string | null
  isPublic?: boolean | null
  createdAt: string
  retryAfterSeconds?: null
}

/** 202 待機応答。フォロー行は未確定。 */
export interface FollowTeamPending extends FollowPair {
  followId: null
  createdAt: null
  mutual: false
  retryAfterSeconds: number
}

export type FollowTeamResponse = FollowTeamSuccess | FollowTeamPending

/** フォロー解除リクエスト */
export interface UnfollowRequest {
  /** 過去転送投稿の扱い */
  pastForwardHandling: PastForwardHandling
  /** 待機中の指定操作だけを取り消す場合に送る */
  operationId?: string
}

/** フレンド関係の公開設定変更リクエスト */
export interface SetVisibilityRequest {
  /** 公開フラグ（true で公開、false で非公開） */
  isPublic: boolean
}

/** 申請ダイアログで固定するチーム情報。 */
export type FriendRequestSource = components['schemas']['FriendRequestSourceTeam']
export interface FriendRequestTarget { teamSlug: string; teamName: string }
/** 申請APIのレスポンスはOpenAPI生成型を正本にする。 */
export type FriendRequestSourceTeamListResponse = components['schemas']['FriendRequestSourceTeamListResponse']
export type IncomingTeamFollowView = components['schemas']['IncomingTeamFollowView']
export type IncomingTeamFollowListResponse = components['schemas']['IncomingTeamFollowListResponse']
