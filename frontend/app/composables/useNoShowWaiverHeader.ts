import type { Ref } from 'vue'

/** 所属scopeの募集機能と免除権限を独立に確認する。 */
export function useNoShowWaiverHeader(scopeType: 'team' | 'organization', slug: Ref<string>, enabled: Ref<boolean> = ref(true)) {
  const access = useRoleAccess(scopeType, slug, { watchScope: false })
  const flags = useFeatureFlagStore()
  const teamApi = useModuleApi()
  const orgApi = useOrganizationModuleApi()
  const moduleState = ref<'loading' | 'on' | 'off' | 'error'>('loading')
  const eligible = computed(() => enabled.value && access.roleResolved.value && !access.roleLoadFailed.value &&
    (access.isScopeAdmin.value || (access.roleName.value === 'DEPUTY_ADMIN' && access.can('MANAGE_RECRUITMENT_PENALTIES'))))
  let sequence = 0
  let permissionPending: number | null = null
  async function loadModule() {
    const current = ++sequence
    const requestedSlug = slug.value
    if (!eligible.value) { moduleState.value = 'off'; return }
    moduleState.value = 'loading'
    try {
      const modules = scopeType === 'team'
        ? (await teamApi.getTeamModules(requestedSlug)).data
        : await orgApi.getOrganizationModules(requestedSlug)
      if (current !== sequence || requestedSlug !== slug.value || !eligible.value) return
      moduleState.value = modules.some(m => m.moduleSlug === 'recruitment' && m.isEnabled) ? 'on' : 'off'
    } catch {
      if (current === sequence && requestedSlug === slug.value && eligible.value) moduleState.value = 'error'
    }
  }
  async function load() {
    const current = ++sequence
    const requestedSlug = slug.value
    moduleState.value = 'loading'
    if (!enabled.value) { moduleState.value = 'off'; return }
    permissionPending = current
    try {
      const permissionResult = await access.loadPermissions()
      if (current !== sequence || requestedSlug !== slug.value) return
      if (!permissionResult.ok) { moduleState.value = 'error'; return }
      permissionPending = null
      await loadModule()
    } catch {
      if (current === sequence && requestedSlug === slug.value) moduleState.value = 'error'
    } finally {
      if (permissionPending === current) permissionPending = null
    }
  }
  watch(eligible, (allowed) => {
    if (permissionPending !== null) return
    if (allowed) void loadModule()
    else { ++sequence; moduleState.value = 'off' }
  }, { flush: 'sync' })
  watch([slug, enabled], () => { void load() }, { immediate: true, flush: 'sync' })
  onBeforeUnmount(() => { sequence++ })
  const allowed = computed(() => moduleState.value === 'on' && eligible.value && flags.publicLoaded && flags.isEnabled('FEATURE_RECRUITMENT_ENABLED'))
  return { allowed, moduleState, retry: load }
}
