<script setup lang="ts">
import type { components } from '~/types/generated'
type Schema = components['schemas']
type Target = Schema['RecruitmentNoShowWaiverTargetDetailResponse']
type Scope = Schema['RecruitmentNoShowWaiverScopeAuditDetailResponse']
type System = Schema['RecruitmentNoShowWaiverSystemAuditDetailResponse']
type Outcome = NonNullable<Target['outcome']>
type Selected = Schema['RecruitmentNoShowWaiverSelectedRecord'] & { noShowRecordId: number }
type Detail = Target & Partial<Scope & System> & { operationId: string; createdAt: string; scopeType: 'TEAM' | 'ORGANIZATION'; scopeId: number; selectedCount: number; outcome: Outcome; selectedNoShows: Selected[]; reasonErased: boolean }
const textPresent = (value: unknown): value is string => typeof value === 'string' && value.length > 0
const validId = (value: unknown): value is number => typeof value === 'number' && Number.isSafeInteger(value) && value > 0
const validCount = (value: unknown): value is number => typeof value === 'number' && Number.isSafeInteger(value) && value >= 0
function validDetail(value: Target | Scope | System, mode: 'target' | 'scope' | 'system'): value is Detail {
  if (!textPresent(value.operationId) || !textPresent(value.createdAt) || !validId(value.scopeId)
    || (value.scopeType !== 'TEAM' && value.scopeType !== 'ORGANIZATION') || !validCount(value.selectedCount)
    || (value.outcome !== 'LIFTED' && value.outcome !== 'CONTINUES' && value.outcome !== 'LIFTED_WITH_REMAINING_RESTRICTION')
    || typeof value.reasonErased !== 'boolean' || (!value.reasonErased && !textPresent(value.reason))
    || !Array.isArray(value.selectedNoShows) || !value.selectedNoShows.every(item => validId(item.noShowRecordId))) return false
  if (mode !== 'target' && (!('actorUserId' in value) || !validId(value.actorUserId) || !('targetUserId' in value) || !validId(value.targetUserId))) return false
  if (mode === 'system') {
    if (!('penalties' in value) || !Array.isArray(value.penalties) || !('actualLift' in value) || typeof value.actualLift !== 'boolean'
      || !('qualifyingRelease' in value) || typeof value.qualifyingRelease !== 'boolean' || !('repeatAlertRequested' in value) || typeof value.repeatAlertRequested !== 'boolean'
      || !('priorQualifyingCount' in value) || !validCount(value.priorQualifyingCount)) return false
    if (!value.penalties.every(item => validId(item.penaltyId) && validId(item.settingId) && textPresent(item.appliedScopeType)
      && textPresent(item.triggerScopeType) && validId(item.triggerScopeId) && validCount(item.threshold) && validCount(item.windowDays)
      && validCount(item.countBefore) && validCount(item.countAfter) && typeof item.lifted === 'boolean' && typeof item.qualifying === 'boolean')) return false
  }
  return true
}
const props = defineProps<{ endpoint: string; mode: 'target' | 'scope' | 'system' }>()
const api = useApi()
const { t } = useI18n()
const { formatDateTime } = useDatetime()
const detail = ref<Detail | null>(null)
const loading = ref(false)
const error = ref(false)
let sequence = 0
const resultKey: Record<Outcome, string> = { LIFTED: 'lifted', CONTINUES: 'continues', LIFTED_WITH_REMAINING_RESTRICTION: 'remaining' }
async function load() {
  const current = ++sequence
  loading.value = true; error.value = false; detail.value = null
  try {
    const response = await api<Schema['ApiResponseRecruitmentNoShowWaiverTargetDetailResponse'] | Schema['ApiResponseRecruitmentNoShowWaiverScopeAuditDetailResponse'] | Schema['ApiResponseRecruitmentNoShowWaiverSystemAuditDetailResponse']>(props.endpoint)
    if (!response.data || !validDetail(response.data, props.mode)) throw new Error('Recruitment waiver detail is incomplete')
    if (current === sequence) detail.value = response.data
  } catch { if (current === sequence) error.value = true }
  finally { if (current === sequence) loading.value = false }
}
watch(() => props.endpoint, load, { immediate: true })
onBeforeUnmount(() => { sequence++ })
</script>
<template>
  <main class="mx-auto max-w-4xl p-4">
    <PageHeader :title="t('recruitment.waiver.title')" />
    <LoadingBounce v-if="loading" />
    <div v-else-if="error" role="alert">{{ t('recruitment.waiver.loadError') }} <Button :label="t('recruitment.waiver.retry')" @click="load" /></div>
    <section v-else-if="detail" class="space-y-4">
      <p>{{ t(`recruitment.waiver.${detail.scopeType === 'TEAM' ? 'teamRecord' : 'orgRecord'}`) }} · {{ formatDateTime(detail.createdAt) }}</p>
      <p>{{ t('recruitment.waiver.selected', { count: detail.selectedCount }) }}</p>
      <section><h2 class="font-semibold">{{ t('recruitment.waiver.resultAtTime') }}</h2><p>{{ t(`recruitment.waiver.${resultKey[detail.outcome]}`) }}</p></section>
      <ul><li v-for="item in detail.selectedNoShows" :key="item.noShowRecordId"><span v-if="mode === 'system'">#{{ item.noShowRecordId }} · </span>{{ item.recordedAt ? formatDateTime(item.recordedAt) : t('recruitment.waiver.dateUnavailable') }}</li></ul>
      <section><h2 class="font-semibold">{{ t('recruitment.waiver.reason') }}</h2><p v-if="detail.reasonErased">{{ t('recruitment.waiver.reasonErased') }}</p><p v-else class="whitespace-pre-wrap break-words">{{ detail.reason }}</p></section>
      <section v-if="mode !== 'target'" class="break-words text-sm"><p>{{ t('recruitment.waiver.audit') }}: {{ detail.operationId }}</p><p>{{ t('recruitment.waiver.actor') }}: {{ detail.actorUserId }} / {{ t('recruitment.waiver.target') }}: {{ detail.targetUserId }}</p></section>
      <section v-if="mode === 'system'" class="break-words text-sm">
        <p>{{ t('recruitment.waiver.cutoff') }}: {{ detail.createdAt }}</p>
        <p>{{ t('recruitment.waiver.scopeType') }}: {{ detail.scopeType }} / {{ t('recruitment.waiver.scopeId') }}: {{ detail.scopeId }}</p>
        <p>{{ t('recruitment.waiver.actualLift') }}: {{ detail.actualLift }} / {{ t('recruitment.waiver.qualifying') }}: {{ detail.qualifyingRelease }} / {{ t('recruitment.waiver.repeat') }}: {{ detail.repeatAlertRequested }} / {{ t('recruitment.waiver.prior') }}: {{ detail.priorQualifyingCount === 3 ? '3+' : detail.priorQualifyingCount }}</p>
        <ul><li v-for="p in detail.penalties" :key="p.penaltyId">{{ t('recruitment.waiver.penalty') }} {{ p.penaltyId }} / {{ t('recruitment.waiver.setting') }} {{ p.settingId }} / {{ t('recruitment.waiver.applied') }} {{ p.appliedScopeType }} {{ p.appliedScopeId }} / {{ t('recruitment.waiver.trigger') }} {{ p.triggerScopeType }} {{ p.triggerScopeId }} / {{ p.countBefore }} → {{ p.countAfter }} / {{ t('recruitment.waiver.threshold') }} {{ p.threshold }} / {{ t('recruitment.waiver.days') }} {{ p.windowDays }} / {{ t('recruitment.waiver.actualLift') }} {{ p.lifted }} / {{ t('recruitment.waiver.qualifying') }} {{ p.qualifying }}</li></ul>
      </section>
    </section>
  </main>
</template>
