/**
 * F04.6 グローバル検索の型（BE `GET /api/v1/search` の応答形。camelCase・page は 0 始まり）。
 */
export type ContentType =
  | 'POST'
  | 'MESSAGE'
  | 'THREAD'
  | 'ARTICLE'
  | 'FILE'
  | 'USER'
  | 'TEAM'
  | 'ORGANIZATION'
  | 'ACTIVITY'
export type SearchAction = 'LIKE' | 'BOOKMARK' | 'MARK_READ' | 'DOWNLOAD' | 'SEND_DM'
export type SearchViewMode = 'OVERVIEW' | 'DETAIL'

/** タブ表示順（BE の SearchType 宣言順）。 */
export const CONTENT_TYPES: readonly ContentType[] = [
  'POST',
  'MESSAGE',
  'THREAD',
  'ARTICLE',
  'FILE',
  'USER',
  'TEAM',
  'ORGANIZATION',
  'ACTIVITY',
]

/**
 * 範囲外の機能の種別（先行リリース 戦役 CMP-261201-2347 陣 A4-7 T14。FILE＝ファイル共有）。BE の `SearchType#isExtendedScope`
 * と同じ集合。閉鎖中・閉鎖状態の未取得・取得失敗では、種別タブ・結果カード・タイムアウトの警告に出さない
 * （`useSearchContentTypes`）。BE も閉鎖中はこの種別を結果・件数・`typeCounts` のキーから外す。
 */
export const EXTENDED_SCOPE_CONTENT_TYPES: readonly ContentType[] = ['FILE']

export interface SearchResult {
  type: ContentType
  id: number
  /** プレーンテキスト（`<mark>` なし）。題名を持たない種別は null */
  title: string | null
  /** HTML エスケープ済みで一致箇所だけ `<mark>` 付き。無い種別は null */
  snippet: string | null
  /** 例 `{ title: [start, end] }`（プレーンテキスト基準） */
  highlights: Record<string, [number, number]>
  relevance: number | null
  /** 作者が退会者（受付中・パージ済み）のときは id・displayName・avatarUrl がすべて null（旧 ID は返らない） */
  author: { id: number | null; displayName: string | null; avatarUrl: string | null } | null
  scope: { type: string; id: number; name: string } | null
  createdAt: string | null
  /** 遷移先の FE ルート。リンク不可は null */
  url: string | null
  actions: SearchAction[]
}

export interface SearchResponse {
  data: {
    results: SearchResult[]
    /** 範囲外が閉じている間は範囲外の種別（{@link EXTENDED_SCOPE_CONTENT_TYPES}）のキーが無い */
    typeCounts: Partial<Record<ContentType, number>>
    query: string
    timedOutTypes: ContentType[]
    zeroResultsHelp: {
      didYouMean: string | null
      broaderQuery: string | null
    } | null
  }
  meta: {
    viewMode: SearchViewMode
    total: number
    page: number
    size: number
    totalPages: number
  }
}

export interface Suggestion {
  text: string
  type: 'KEYWORD' | 'USER' | 'TEAM' | 'ORGANIZATION'
  userId: number | null
  teamId: number | null
  organizationId: number | null
  url: string | null
}

export interface SavedSearch {
  id: number
  name: string
  /** `GET /search` のパラメータを JSON 文字列で保存したもの */
  queryParams: string
  createdAt: string
}

export interface RecentSearch {
  id: number
  query: string
  searchedAt: string
}
