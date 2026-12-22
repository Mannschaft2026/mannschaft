/**
 * SYSTEM_ADMIN 兼任時だけ、実スコープ権限を検証するカタログ応答を利用する。
 *
 * ロイヤルティは先行リリースの範囲外（陣 A4-5 T8）。閉鎖中・閉鎖状態が未取得・取得失敗（fail-closed）の間は、
 * チーム取得もカタログ取得も行わず、SYSTEM_ADMIN 経由の導線を許可しない。開放が確定したら取り直し、
 * 開放→閉鎖になったら許可を捨てる（飛行中の応答は世代で無効化する）。
 */
export function useLoyaltyStaffAccess(
  scopeId: Ref<string>,
  roleName: Ref<string | null>,
  isScopeAdmin: Ref<boolean>,
  can: (permission: string) => boolean,
) {
  const teams = useTeamApi()
  const api = useTeamLoyaltyApi()
  const scopeOpen = useExtendedScopeOpen()
  const systemAllowed = ref(false)
  const error = shallowRef<unknown>(null)
  let sequence = 0
  const allowed = computed(
    () =>
      isScopeAdmin.value ||
      (roleName.value === 'DEPUTY_ADMIN' && can('TEAM_LOYALTY_OPERATE')) ||
      (roleName.value === 'SYSTEM_ADMIN' && scopeOpen.value && systemAllowed.value),
  )
  async function refresh() {
    const seq = ++sequence
    systemAllowed.value = false
    error.value = null
    if (!scopeOpen.value || roleName.value !== 'SYSTEM_ADMIN' || isScopeAdmin.value) return
    try {
      const team = await teams.getTeam(scopeId.value)
      // チーム取得の応答待ちで閉鎖・再取得に変わったら、範囲外のカタログ取得へ進まない
      if (seq !== sequence || !scopeOpen.value) return
      if (!team.data.numericId) throw new Error('Team numericId missing')
      await api.catalog(team.data.numericId)
      if (seq === sequence) systemAllowed.value = true
    } catch (e) {
      if (seq !== sequence) return
      const status =
        (e as { statusCode?: number; status?: number }).statusCode ??
        (e as { status?: number }).status
      if (status !== 403 && status !== 404) error.value = e
    }
  }
  watch([scopeId, roleName, isScopeAdmin, scopeOpen], refresh, { immediate: true })
  onUnmounted(() => {
    sequence++
  })
  return { allowed, error, refresh }
}
