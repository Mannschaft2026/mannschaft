<script setup lang="ts">
definePageMeta({ layout: 'organization', middleware: 'auth' })
const route = useRoute()
const orgSlug = computed(() => String(route.params.slug))
const { canManageScope, roleName, loadPermissions } = useRoleAccess('organization', orgSlug, { watchScope: false })
const { resolveOrgNumericId } = useScopeNumericId()
const { markIfDenied } = useScopeNotFound()
const scopeId = ref<string | null>(null)
const denied = ref(false)
const setupError = shallowRef<unknown>(null)
const preparing = ref(true)
let generation = 0
onBeforeUnmount(() => { generation++ })
async function prepare() {
  const request = ++generation
  const slug = orgSlug.value
  preparing.value = true
  setupError.value = null
  denied.value = false
  scopeId.value = null
  try {
    const numericId = await resolveOrgNumericId(slug)
    const role = await loadPermissions()
    if (!role.ok) throw role.error
    if (request === generation) scopeId.value = String(numericId)
  } catch (error) {
    if (request !== generation) return
    if (markIfDenied(error)) denied.value = true
    else setupError.value = error
  } finally { if (request === generation) preparing.value = false }
}
watch(orgSlug, () => { void prepare() })
onMounted(() => { void prepare() })
</script>
<template>
  <ScopeNotFound v-if="denied" />
  <PageLoading v-else-if="preparing" />
  <DashboardErrorState v-else-if="setupError" :error="setupError" @retry="prepare" />
  <FacilityWorkspace v-else-if="scopeId" :key="scopeId" scope-type="organization" :scope-id="scopeId" :can-manage="canManageScope" :can-book="canManageScope || roleName === 'MEMBER'" />
</template>
