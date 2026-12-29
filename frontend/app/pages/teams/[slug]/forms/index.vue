<script setup lang="ts">
definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const { team, state: gateState, error: gateError, load: reloadGate, onOk } = useTeamAccessGate(teamSlug)
const { canManageScope, loadPermissions } = useRoleAccess('team', teamSlug, { watchScope: false })
const { resolveTeamNumericId } = useScopeNumericId()
const scopeId = ref<number | null>(null)
const setupError = shallowRef<unknown>(null)
const preparing = ref(true)
let generation = 0
onBeforeUnmount(() => { generation++ })

/** API へは slug でなく数値 ID を渡す。解決と権限の取得が済んでから本文を描く。 */
async function prepare() {
  const request = ++generation
  const slug = teamSlug.value
  preparing.value = true
  setupError.value = null
  scopeId.value = null
  try {
    const numericId = team.value?.numericId ?? await resolveTeamNumericId(slug)
    const role = await loadPermissions()
    if (!role.ok) throw role.error
    if (request === generation) scopeId.value = numericId
  } catch (error) {
    if (request === generation) setupError.value = error
  } finally {
    if (request === generation) preparing.value = false
  }
}
watch(teamSlug, () => { generation++ })
onOk(() => prepare())
</script>

<template>
  <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
  <PageLoading v-else-if="gateState === 'loading' || (gateState === 'ok' && preparing)" />
  <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
  <DashboardErrorState v-else-if="setupError" :error="setupError" @retry="prepare" />
  <FormAnswerWorkspace
    v-else-if="scopeId"
    :key="scopeId"
    scope-type="team"
    :scope-id="scopeId"
    :manage-to="canManageScope ? `/teams/${teamSlug}/forms/templates` : undefined"
  />
</template>
