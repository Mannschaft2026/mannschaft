import {
  currentMaintenancePage,
  MAINTENANCE_SSR_FAILED_KEY,
  MAINTENANCE_SSR_SUCCEEDED_KEY,
  notePageReadFailed,
  notePageReadSucceeded,
  pageOpenedAt,
  startMaintenancePage,
  type PageReadFailure,
} from '~/composables/useMaintenancePageLoad'

/** 画面を移るたびに、読み込みの成否（`useMaintenancePageLoad`）を数え直す。 */
export default defineNuxtPlugin(() => {
  // 失敗の印は「一度も成功しないうちの失敗」なので、成功より先に反映する
  const failure = useState<PageReadFailure | null>(MAINTENANCE_SSR_FAILED_KEY, () => null).value
  if (failure) {
    notePageReadFailed(currentMaintenancePage(), failure, pageOpenedAt())
  }
  if (useState<boolean>(MAINTENANCE_SSR_SUCCEEDED_KEY, () => false).value) {
    notePageReadSucceeded(currentMaintenancePage())
  }
  useRouter().beforeEach((to, from) => {
    if (to.path !== from.path) startMaintenancePage()
  })
})
