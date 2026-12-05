/**
 * 重要事項説明書画面のクエリ `?organizationId=` を、API へ渡す数値の組織 ID へ解決する（CMP-261126-1100）。
 *
 * クエリは数値が通常だが、組織 slug で開かれても `Number(slug)` = NaN を API パスへ流さないよう、
 * 数値以外は `useScopeNumericId` で組織の numericId へ解決する。数値なら同期的に確定する（API 往復なし）。
 * 解決に失敗したときは null を返す（呼び出し側が画面のエラー表示にする）。
 */
export function useDisclosureOrgScope(orgRef: Ref<string>) {
  const { resolveScopeNumericId } = useScopeNumericId()

  function initial(raw: string): number | null {
    return /^\d+$/.test(raw) && Number.isSafeInteger(Number(raw)) && Number(raw) > 0 ? Number(raw) : null
  }

  const numericOrgId = ref<number | null>(initial(orgRef.value))

  async function resolve(): Promise<number | null> {
    const raw = orgRef.value
    if (!raw) {
      numericOrgId.value = null
      return null
    }
    try {
      numericOrgId.value = await resolveScopeNumericId('ORGANIZATION', raw)
    }
    catch (e) {
      console.warn('[disclosure] 組織 ID の解決に失敗しました', e)
      numericOrgId.value = null
    }
    return numericOrgId.value
  }

  watch(orgRef, (raw) => {
    numericOrgId.value = initial(raw)
  })

  return { numericOrgId, resolve }
}
