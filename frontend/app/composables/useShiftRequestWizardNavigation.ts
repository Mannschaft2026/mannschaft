import type { LocationQueryRaw } from 'vue-router'

/**
 * シフト希望提出ウィザード（/my/shift-request）の段階移動を、ブラウザ履歴に載せる（CMP-260905-1631）。
 *
 * <p>段階はクエリ（{@link shiftRequestWizardQuery}）で表し、同じページ内のクエリ変更として遷移する。</p>
 * <ul>
 *   <li>{@code push}: 利用者が次の段階へ進む操作。履歴に1段積む（戻った先で別対象を選べば進む履歴が分岐する）</li>
 *   <li>{@code replace}: 自動選択・不正な URL の正規化など、利用者が訪れていない段階。履歴を増やさない</li>
 * </ul>
 * <p>戻る操作は専用の関数を持たない。画面上部の戻る（PageHeader の router.back()）とブラウザの戻るが
 * 同じ履歴をたどるため、画面内の戻るボタンと履歴が食い違わない。</p>
 */
export function useShiftRequestWizardNavigation() {
  const router = useRouter()
  return {
    push: (query: LocationQueryRaw) => router.push({ query }),
    replace: (query: LocationQueryRaw) => router.replace({ query }),
  }
}
