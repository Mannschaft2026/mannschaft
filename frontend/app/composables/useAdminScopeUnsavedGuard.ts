import { toValue } from 'vue'
import type { MaybeRefOrGetter } from 'vue'
import { onBeforeRouteLeave, onBeforeRouteUpdate } from 'vue-router'
import { changesAdminScopeQuery } from '~/composables/useAdminScopePageKey'

/**
 * 未保存の確認を持つ /admin/* 画面の離脱・スコープ変更ガード（CMP-260902-1016 AC-7 Codex4 P2 / Codex10 P2-b）。
 *
 * - 別ページへの離脱 … onBeforeRouteLeave
 * - 同じ画面のままスコープ（?scope・?scopeId）が変わる遷移（ページキーでフォームが作り直される）… onBeforeRouteUpdate
 *
 * **vue-router から明示 import する**。Nuxt の自動インポートの onBeforeRouteLeave / onBeforeRouteUpdate は
 * どちらもルーターの beforeEach にガードを登録する（実体: nuxt/dist/app/composables/router.js）ため、両方使うと
 * 1 回の遷移で両方が走り、最初の確認を了承した後にもう一度同じ確認が出る。vue-router 本体の 2 つは
 * 「離脱するルートレコード」と「再利用されるルートレコード」で排他に発火するので、確認は 1 回の遷移につき 1 回になる。
 * 拒否すれば遷移は中断し、ミドルウェア admin-scope-query の current の反映（遷移の確定時だけ）も行われない。
 */
export function useAdminScopeUnsavedGuard(options: {
  isDirty: MaybeRefOrGetter<boolean>
  /** 確認ダイアログ。true で遷移を許す */
  confirm: () => boolean
}): void {
  onBeforeRouteLeave(() => !toValue(options.isDirty) || options.confirm())
  onBeforeRouteUpdate((to, from) => !toValue(options.isDirty) || !changesAdminScopeQuery(to, from) || options.confirm())
}
