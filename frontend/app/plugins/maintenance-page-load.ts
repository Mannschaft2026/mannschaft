import {
  currentMaintenancePage,
  MAINTENANCE_SSR_REFUSED_KEY,
  notePageReadRefused,
  startMaintenancePage,
} from '~/composables/useMaintenancePageLoad'

/** 画面を移るたびに、読み込みの成否（`useMaintenancePageLoad`）を数え直す。 */
export default defineNuxtPlugin(() => {
  if (useState<boolean>(MAINTENANCE_SSR_REFUSED_KEY, () => false).value) {
    notePageReadRefused(currentMaintenancePage())
  }
  useRouter().beforeEach((to, from) => {
    if (to.path !== from.path) startMaintenancePage()
  })
})
