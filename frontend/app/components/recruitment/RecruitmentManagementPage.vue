<script setup lang="ts">
import type { RecruitmentManagementScope } from '~/types/recruitment'
import { isScopeNotFound } from '~/utils/loadError'

const props = defineProps<{
  scope: RecruitmentManagementScope
  slug: string
  teamNumericId?: number
  kind: 'templates' | 'policies'
}>()
const { t } = useI18n()
const scopeType = props.scope === 'TEAM' ? 'team' : 'organization'
const { canManageScope, loadPermissions } = useRoleAccess(scopeType, props.slug)
const { resolveOrganizationNumericId } = useOrganizationNumericId()
const loading = ref(true)
const denied = ref(false)
const loadError = shallowRef<unknown>(null)
const numericId = ref<string>()
const title = computed(() => t(props.kind === 'templates' ? 'recruitment.management.templates' : 'recruitment.management.policies'))
const listPath = computed(() => `/${props.scope === 'TEAM' ? 'teams' : 'organizations'}/${props.slug}/recruitment-listings`)

async function load() {
  loading.value = true
  denied.value = false
  loadError.value = null
  numericId.value = undefined
  try {
    const permission = await loadPermissions()
    if (!permission.ok) throw permission.error
    if (!canManageScope.value) {
      denied.value = true
      return
    }
    if (props.scope === 'TEAM') {
      if (!props.teamNumericId) throw new Error('Team numericId missing')
      numericId.value = String(props.teamNumericId)
    } else {
      numericId.value = await resolveOrganizationNumericId(props.slug)
    }
  } catch (e) {
    if (isScopeNotFound(e)) denied.value = true
    else loadError.value = e
  } finally {
    loading.value = false
  }
}

onMounted(load)
</script>

<template>
  <ScopeNotFound v-if="denied" />
  <div v-else class="mx-auto max-w-4xl space-y-4 p-4">
    <NuxtLink :to="listPath" class="inline-flex min-h-11 items-center gap-2 text-primary hover:underline">
      <i class="pi pi-arrow-left" aria-hidden="true" />
      {{ t('recruitment.page.teamRecruitmentListings') }}
    </NuxtLink>
    <PageHeader :title="title" />
    <PageLoading v-if="loading" />
    <DashboardErrorState v-else-if="loadError" :error="loadError" @retry="load" />
    <template v-else-if="numericId && canManageScope">
      <RecruitmentTemplateManagement v-if="kind === 'templates'" :scope="scope" :scope-id="numericId" />
      <RecruitmentCancellationPolicyManagement v-else-if="scope === 'TEAM'" :scope-id="numericId" />
    </template>
  </div>
</template>
