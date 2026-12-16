import type { RouteLocationNormalizedLoaded } from 'vue-router'
import { useScopeStore } from '~/stores/useScopeStore'

/**
 * スコープ管理者向け /admin/* 画面（管理メニューの 8 画面）のページキー（CMP-260902-1016 AC-7 Codex3 P1-b）。
 *
 * 各画面は `definePageMeta({ middleware: ['auth', 'admin-scope-query'], key: adminScopePageKey })` で使う。
 *
 * ## なぜ必要か
 * 同じパスのまま `?scope=teams&scopeId=7` → `?scope=organizations&scopeId=7` へ SPA 遷移すると、Nuxt は既定で
 * ページを再利用する。画面は current（`useScopeStore().current`）の ID しか監視していないことが多く、種別だけ
 * 変わると読み直さず、旧団体の設定を表示したまま新団体へ保存できてしまう。画面ごとに監視を足すと漏れるので、
 * 「スコープ種別＋ID の組」ごとにページを作り直す方式に統一する（フォーム・取得状態・ダイアログが初期化され、
 * 新しいスコープで取り直す。古いインスタンスの取得結果は捨てられたページに落ちる）。
 *
 * キーは current の種別＋ID と、リンクが運ぶクエリ（`scope`・`scopeId`）を含む。絞り込み・ページ番号など他の
 * クエリでは作り直さない。current はミドルウェア admin-scope-query が遷移の確定時に揃えるため、作り直しは
 * 遷移の確定と同時に 1 回で済む（確定前に古いページを新しいスコープで作り直さない）。
 */
export function adminScopePageKey(route: RouteLocationNormalizedLoaded): string {
  const current = useScopeStore().current
  const queryPart = (value: unknown) => (typeof value === 'string' ? value : JSON.stringify(value ?? null))
  return [route.path, queryPart(route.query.scope), queryPart(route.query.scopeId), `${current.type}:${current.id ?? ''}`].join('|')
}

/**
 * 同じ画面のままのクエリ遷移で、リンクが運ぶスコープ（`scope`・`scopeId`）が変わるか（＝ページキーが変わり、
 * ページが作り直されて入力中のフォームが破棄されるか）。CMP-260902-1016 AC-7 Codex4 P2。
 *
 * 同じルートレコードのクエリ変更では `onBeforeRouteLeave` が走らないため、未保存の確認を持つ画面は
 * `onBeforeRouteUpdate` でこれが true のときにも確認する。拒否すれば遷移は中断し、ミドルウェア admin-scope-query の
 * current の反映（遷移の確定時だけ）も行われない。
 */
export function changesAdminScopeQuery(
  to: Pick<RouteLocationNormalizedLoaded, 'path' | 'query'>,
  from: Pick<RouteLocationNormalizedLoaded, 'path' | 'query'>,
): boolean {
  const part = (value: unknown) => (typeof value === 'string' ? value : JSON.stringify(value ?? null))
  return to.path !== from.path
    || part(to.query.scope) !== part(from.query.scope)
    || part(to.query.scopeId) !== part(from.query.scopeId)
}
