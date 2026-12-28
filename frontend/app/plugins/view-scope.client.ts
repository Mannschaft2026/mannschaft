/**
 * 利用者が今いるスコープを、アプリ全体で 1 か所で定める（陣 A4-7 T8a。CMP-261217-2355）。
 * 書き込みの応答が別のスコープへ移った後に届いても、移った先に成功・失敗を出さないため（`useViewWriteOperations`）。
 * 移った先の画面がその部品を使わなくても効く。中断された遷移は現在のルートを変えないので、移ったことにならない。
 */
import type { RouteLocationNormalizedLoaded } from 'vue-router'
import { setPageScopeResolver } from '~/composables/useViewWriteOperations'

/** URL にチーム・組織があればそれ。管理画面と、スコープを持たないページは選択中のスコープで区別する。 */
function currentPageScope({ path, params }: RouteLocationNormalizedLoaded, selected: string): string {
  const type = path.match(/^\/(teams|organizations)\//)?.[1]
  const id = params.slug ?? params.id ?? params.teamId ?? params.orgId
  if (type && id) return `${type}/${String(id)}`
  return `${path.startsWith('/admin') ? 'admin' : 'none'}:${selected}`
}

export default defineNuxtPlugin(() => {
  const router = useRouter()
  const scopeStore = useScopeStore()
  setPageScopeResolver(() =>
    currentPageScope(router.currentRoute.value, `${scopeStore.current.type}:${scopeStore.current.id}`))
})
