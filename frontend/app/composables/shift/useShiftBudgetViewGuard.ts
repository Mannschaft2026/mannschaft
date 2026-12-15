/**
 * 予算管理（`/admin/shift-budget/*`）の入口ガード（CMP-261121-2127）。
 *
 * BE の閲覧系 API（ShiftBudgetSummaryService#hasOrgPermission）は「組織に在籍し BUDGET_VIEW を持つ」
 * 利用者を通す。組織の ADMIN / DEPUTY_ADMIN というロールでは判定しない（DEPUTY_ADMIN でも BUDGET_VIEW が
 * 無ければ BE が 403、逆にロールが MEMBER でも BUDGET_VIEW があれば通る）ため、導線の出し分けと同じ
 * `useShiftBudgetAdminAccess` の権限（BUDGET_VIEW）で判定する。
 *
 * 判定が済むまで API を呼ばせないため、戻り値の `ready`（通った、または組織スコープ以外＝対象外のときだけ true）
 * を返す。権限の取得失敗は権限ありに倒さない（fail closed）。権限不足はトースト付きでダッシュボードへ戻す。
 * これは UX（誤遷移の早期遮断）であり、認可の最終判断は BE が担う。
 */
export interface ShiftBudgetViewAccess {
  canViewBudget: Ref<boolean> | ComputedRef<boolean>
  ensureLoaded: () => Promise<void>
}

export function useShiftBudgetViewGuard(access: ShiftBudgetViewAccess) {
  const scopeStore = useScopeStore()
  const nuxtApp = useNuxtApp()
  const { t } = useI18n()

  const organizationId = computed(() =>
    scopeStore.current.type === 'organization' ? (scopeStore.current.id ?? '') : '',
  )

  const ready = ref(false)
  /** 最後に始めた判定の通し番号。古い判定の結果で ready を立てない。 */
  let latestCheck = 0

  function deny() {
    const toast = nuxtApp.$toast as { add: (opts: Record<string, unknown>) => void } | undefined
    if (toast) {
      toast.add({
        severity: 'error',
        summary: t('adminConsole.middleware.accessDeniedTitle'),
        detail: t('adminConsole.middleware.accessDeniedBody'),
        life: 5000,
      })
    }
    navigateTo('/dashboard')
  }

  async function check() {
    const request = ++latestCheck
    ready.value = false
    // 組織スコープ以外はこのガードの対象外（ページ自身の「組織を選択」案内に任せる）。
    if (!organizationId.value) {
      ready.value = true
      return
    }
    let allowed = false
    try {
      await access.ensureLoaded()
      allowed = access.canViewBudget.value
    }
    catch {
      allowed = false
    }
    if (request !== latestCheck) return
    if (allowed) ready.value = true
    else deny()
  }

  onMounted(() => {
    void check()
  })
  watch(organizationId, () => { void check() })
  return { ready }
}
