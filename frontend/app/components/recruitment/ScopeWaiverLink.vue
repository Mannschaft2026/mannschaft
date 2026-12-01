<script setup lang="ts">
const props = defineProps<{ scopeType: string; scopeId: string }>()
const { t } = useI18n()
const teams = useTeamStore()
const organizations = useOrganizationStore()
const auth = useAuthStore()
const flags = useFeatureFlagStore()
const gateOn = computed(() => flags.publicLoaded && flags.isEnabled('FEATURE_RECRUITMENT_ENABLED'))
const missing = ref(false)
const loading = ref(false)
let sequence = 0
const validId = computed(() => /^[1-9]\d*$/.test(props.scopeId))
const teamSlug = computed(() => !auth.isSystemAdmin && gateOn.value && props.scopeType === 'TEAM' && validId.value
  ? teams.myTeams.find(team => String(team.id) === props.scopeId)?.slug ?? '' : '')
const orgSlug = computed(() => !auth.isSystemAdmin && gateOn.value && props.scopeType === 'ORGANIZATION' && validId.value
  ? organizations.myOrganizations.find(org => String(org.id) === props.scopeId)?.slug ?? '' : '')
const teamEnabled = computed(() => !auth.isSystemAdmin && gateOn.value && props.scopeType === 'TEAM' && !!teamSlug.value)
const orgEnabled = computed(() => !auth.isSystemAdmin && gateOn.value && props.scopeType === 'ORGANIZATION' && !!orgSlug.value)
const teamAccess = useNoShowWaiverHeader('team', teamSlug, teamEnabled)
const orgAccess = useNoShowWaiverHeader('organization', orgSlug, orgEnabled)
const allowed = computed(() => props.scopeType === 'TEAM' ? teamAccess.allowed.value : props.scopeType === 'ORGANIZATION' && orgAccess.allowed.value)
const accessError = computed(() => props.scopeType === 'TEAM' ? teamAccess.moduleState.value === 'error' : orgAccess.moduleState.value === 'error')
function retryAccess() { if (props.scopeType === 'TEAM') void teamAccess.retry(); else void orgAccess.retry() }
async function resolveScope() {
  const token = ++sequence
  missing.value = false
  if (auth.isSystemAdmin || !gateOn.value || !validId.value || !['TEAM', 'ORGANIZATION'].includes(props.scopeType)) { loading.value = false; return }
  loading.value = true
  try {
    if (props.scopeType === 'TEAM' && !teamSlug.value) await teams.fetchMyTeamsWithResult()
    else if (props.scopeType === 'ORGANIZATION' && !orgSlug.value) await organizations.fetchMyOrganizations()
    if (token === sequence) missing.value = props.scopeType === 'TEAM' ? !teamSlug.value : !orgSlug.value
  } catch { if (token === sequence) missing.value = true }
  finally { if (token === sequence) loading.value = false }
}
watch(() => [props.scopeType, props.scopeId, auth.isSystemAdmin, gateOn.value], () => { void resolveScope() }, { immediate: true })
onBeforeUnmount(() => { sequence++ })
</script>
<template>
  <NuxtLink v-if="allowed" class="max-md:inline-flex max-md:min-h-11 max-md:min-w-11 max-md:items-center" :to="`/scopes/${scopeType}/${scopeId}/no-show-waivers`">{{ t('recruitment.waiver.title') }}</NuxtLink>
  <NuxtLink v-else-if="auth.isSystemAdmin && gateOn" class="max-md:inline-flex max-md:min-h-11 max-md:min-w-11 max-md:items-center" to="/system-admin/recruitment-waivers">{{ t('recruitment.waiver.title') }}</NuxtLink>
  <div v-else-if="accessError" role="alert">{{ t('recruitment.waiver.loadError') }} <Button :label="t('recruitment.waiver.retry')" class="min-h-11" @click="retryAccess" /></div>
  <div v-else-if="missing && !loading" role="status">{{ t('recruitment.waiver.loadError') }} <Button :label="t('recruitment.waiver.retry')" class="min-h-11" @click="resolveScope" /></div>
</template>
