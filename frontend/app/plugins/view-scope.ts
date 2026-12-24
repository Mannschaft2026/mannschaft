/**
 * 見ているスコープ（URL のチーム・組織）の切り替わりを、アプリ全体で 1 か所で監視する（陣 A4-7 T8a。CMP-261217-2355）。
 * 書き込みの応答が別のスコープへ移った後に届いても、移った先に成功・失敗を出さないため（`useViewWriteOperations`）。
 * 移った先の画面がその部品を使わなくても効く。スコープを持たない画面へ移っただけでは、切り替えと数えない。
 */
import type { RouteLocationNormalizedLoaded } from 'vue-router'
import { noteViewScope } from '~/composables/useViewWriteOperations'

function routeScope({ path, params }: RouteLocationNormalizedLoaded): string | null {
  const type = path.match(/^\/(teams|organizations)\//)?.[1]
  const id = params.slug ?? params.id ?? params.teamId ?? params.orgId
  return type && id ? `${type}/${String(id)}` : null
}

export default defineNuxtPlugin(() => {
  const router = useRouter()
  const note = (route: RouteLocationNormalizedLoaded) => {
    const scope = routeScope(route)
    if (scope) noteViewScope('route', scope)
  }
  note(router.currentRoute.value)
  // 中断・取り消しされた遷移（failure あり）は、画面が移っていないので数えない。
  router.afterEach((to, _from, failure) => { if (!failure) note(to) })
  // 管理画面の切り替えは URL に出ないので、選択中のスコープも見る。個人への切り替えは数えない
  // （画面を開いた後にチーム・組織が選ばれるだけの場合に、通知を落とさないため）。
  const scopeStore = useScopeStore()
  watch(() => scopeStore.current.type === 'personal' ? null : `${scopeStore.current.type}:${scopeStore.current.id}`,
    (scope) => { if (scope) noteViewScope('store', scope) }, { immediate: true, flush: 'sync' })
})
