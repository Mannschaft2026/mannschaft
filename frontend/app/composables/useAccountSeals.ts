import type { ElectronicSeal, ScopeDefault } from '~/types/seal'

/**
 * account の印鑑節（SettingsSealSection）の状態と取得。
 *
 * 先行リリース A4-5 T9（CMP-261201-2347）: 印鑑の一覧・再生成は範囲内（マスター裁可 2026-12-17 Q1）、
 * スコープ別の既定（scope-defaults）は範囲外のまま。一覧と既定は別々に取得し、既定は範囲外が開いている
 * （`useExtendedScopeOpen()` が true）ときだけ取る。閉鎖中・未取得・取得失敗は要求しない（fail-closed）。
 * 未取得のあとで開放が確定したら、既定を 1 回だけ取りに行く。
 */
export function useAccountSeals() {
  const notification = useNotification()
  const { t } = useI18n()
  const sealApi = useSealApi()
  const extendedScopeOpen = useExtendedScopeOpen()

  const seals = ref<ElectronicSeal[]>([])
  const scopeDefaults = ref<ScopeDefault[]>([])
  const regeneratingSeals = ref(false)
  const sealActiveTab = ref('0')

  /** 一覧を取得した利用者（開放の確定後に既定を取りに行く相手）。 */
  let loadedUserId: number | undefined
  /** 既定の取得を始めた利用者（同じ利用者で 2 回取らない）。 */
  let defaultsRequestedFor: number | undefined

  async function loadSealList(userId: number) {
    try {
      seals.value = await sealApi.getSeals(userId)
    } catch {
      notification.error(t('settings.seal.toast.load_error'))
    }
  }

  async function loadScopeDefaults(userId: number) {
    if (!extendedScopeOpen.value || defaultsRequestedFor === userId) return
    defaultsRequestedFor = userId
    try {
      scopeDefaults.value = await sealApi.getScopeDefaults(userId)
    } catch {
      notification.error(t('settings.seal.toast.load_defaults_error'))
    }
  }

  async function loadSeals(userId: number | undefined) {
    if (!userId) return
    loadedUserId = userId
    await Promise.all([loadSealList(userId), loadScopeDefaults(userId)])
  }

  watch(extendedScopeOpen, (open) => {
    if (open && loadedUserId !== undefined) void loadScopeDefaults(loadedUserId)
  })

  async function handleRegenerateSeals(userId: number | undefined) {
    if (!userId) return
    regeneratingSeals.value = true
    try {
      seals.value = await sealApi.regenerateSeals(userId)
      notification.success(t('settings.seal.toast.regenerate_success'))
    } catch {
      notification.error(t('settings.seal.toast.regenerate_error'))
    } finally {
      regeneratingSeals.value = false
    }
  }

  async function handleSaveDefaults(userId: number | undefined, defaults: ScopeDefault[]) {
    if (!userId) return
    try {
      scopeDefaults.value = await sealApi.updateScopeDefaults(
        userId,
        defaults.map((d) => ({ scopeType: d.scopeType, scopeId: d.scopeId, variant: d.variant })),
      )
      notification.success(t('settings.seal.toast.save_defaults_success'))
    } catch {
      notification.error(t('settings.seal.toast.save_defaults_error'))
    }
  }

  return {
    seals,
    scopeDefaults,
    regeneratingSeals,
    sealActiveTab,
    loadSeals,
    handleRegenerateSeals,
    handleSaveDefaults,
  }
}
