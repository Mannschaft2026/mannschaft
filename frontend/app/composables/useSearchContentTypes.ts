import type { ContentType } from '~/types/search'
import { CONTENT_TYPES, EXTENDED_SCOPE_CONTENT_TYPES } from '~/types/search'

/**
 * 横断検索で出してよい種別（陣 A4-7 T14。CMP-261217-2355）。
 *
 * 範囲外の種別（{@link EXTENDED_SCOPE_CONTENT_TYPES}）は、閉鎖状態が開放と確かめられたとき（`useExtendedScopeOpen()` が true）だけ含める。
 * 閉鎖中・未取得・取得失敗は含めない（BE のフェイルクローズと同じ向き）。種別タブ・結果カード・タイムアウトの警告・URL の
 * `type` の解釈は、すべてこの一覧で出し分ける。
 */
export function useSearchContentTypes() {
  // 範囲外の要素の出し分けは useExtendedScopeOpen に揃える（FRONTEND_CODING_CONVENTION §3a）
  const extendedScopeOpen = useExtendedScopeOpen()

  const contentTypes = computed<readonly ContentType[]>(() =>
    extendedScopeOpen.value
      ? CONTENT_TYPES
      : CONTENT_TYPES.filter(type => !EXTENDED_SCOPE_CONTENT_TYPES.includes(type)),
  )

  function isAvailable(type: ContentType): boolean {
    return contentTypes.value.includes(type)
  }

  return { contentTypes, isAvailable }
}
