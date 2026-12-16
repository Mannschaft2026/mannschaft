<script setup lang="ts">
import { stripWaiverReason } from '~/utils/waiverReason'
import { useRecruitmentWaiver } from '~/composables/recruitment/useRecruitmentWaiver'
import type { RecruitmentWaiverOutcome as Outcome, RecruitmentWaiverAnchor as Anchor, RecruitmentWaiverCandidate as Candidate, RecruitmentWaiverPreview as Preview, RecruitmentWaiverResult as Result } from '~/composables/recruitment/useRecruitmentWaiver'

definePageMeta({ middleware: 'auth' })
const route = useRoute()
const { t } = useI18n()
const { formatDateTime } = useDatetime()
const api = useRecruitmentWaiver()
const scopeType = computed(() => String(route.params.scopeType))
const scopeId = computed(() => String(route.params.scopeId))
const base = computed(() => `/api/v1/scopes/${scopeType.value}/${scopeId.value}`)
const anchors = ref<Anchor[]>([])
const candidates = ref<Candidate[]>([])
const anchor = ref<Anchor | null>(null)
const selected = ref<number[]>([])
const preview = ref<Preview | null>(null)
const reason = ref('')
const page = ref(0)
const total = ref(0)
const loading = ref(false)
const busy = ref(false)
const error = ref('')
const result = ref<Result | null>(null)
let generation = 0
const validReason = computed(() => { const n = Array.from(stripWaiverReason(reason.value)).length; return n >= 150 && n <= 4096 })
const previewKey: Record<Outcome, string> = { LIFTED: 'previewLifted', CONTINUES: 'previewContinues', LIFTED_WITH_REMAINING_RESTRICTION: 'previewRemaining' }
const resultKey: Record<Outcome, string> = { LIFTED: 'lifted', CONTINUES: 'continues', LIFTED_WITH_REMAINING_RESTRICTION: 'remaining' }
function errorStatus(e: unknown): number | undefined {
  const v = e as { statusCode?: number; response?: { status?: number } }
  return v.statusCode ?? v.response?.status
}
function errorMessage(e: unknown): string {
  const key: Record<number, string> = { 400: 'invalid', 401: 'unauthenticated', 403: 'forbidden', 404: 'notFound', 409: 'stale', 429: 'rateLimit' }
  return t(`recruitment.waiver.${key[errorStatus(e) ?? 0] ?? 'failed'}`)
}
function resetTarget() { ++generation; busy.value = false; anchor.value = null; candidates.value = []; selected.value = []; preview.value = null; reason.value = '' }
async function loadAnchors() {
  const token = ++generation
  loading.value = true; error.value = ''; anchors.value = []
  try {
    const response = await api.anchors(scopeType.value, scopeId.value, page.value)
    if (token !== generation) return
    anchors.value = response.data; total.value = response.meta.total
  } catch (e) { if (token === generation) error.value = errorMessage(e) }
  finally { if (token === generation) loading.value = false }
}
function targetName(item: Anchor): string { return item.targetDisplayName?.trim() || t('recruitment.cancellationFeeWaive.unknownUser') }
function changePage(event: { page: number }) { page.value = event.page; void loadAnchors() }
async function selectAnchor(item: Anchor) {
  resetTarget(); result.value = null; anchor.value = item
  await loadCandidates()
}
async function loadCandidates() {
  if (!anchor.value) return false
  const token = ++generation
  const id = anchor.value.anchorRecordId
  loading.value = true; error.value = ''; candidates.value = []; selected.value = []; preview.value = null
  try {
    const response = await api.candidates(scopeType.value, scopeId.value, id)
    if (token !== generation) return false
    candidates.value = response.data
    return true
  } catch (e) { if (token === generation) error.value = errorMessage(e); return false }
  finally { if (token === generation) loading.value = false }
}
async function calculate() {
  if (!anchor.value || !selected.value.length || busy.value) return
  const token = generation
  const selection = [...selected.value]
  busy.value = true; error.value = ''; preview.value = null
  try {
    const response = await api.preview(scopeType.value, scopeId.value, anchor.value.anchorRecordId, selection)
    if (token === generation && selection.length === selected.value.length && selection.every((id, i) => id === selected.value[i])) preview.value = response.data
  } catch (e) {
    if (token === generation) {
      if (errorStatus(e) === 409) {
        const previousBase = base.value; const previousAnchor = anchor.value?.anchorRecordId
        busy.value = false; const loaded = await loadCandidates()
        if (!loaded || base.value !== previousBase || anchor.value?.anchorRecordId !== previousAnchor) return
      }
      error.value = errorMessage(e)
    }
  } finally { if (token === generation) busy.value = false }
}
async function confirmWaiver() {
  if (!anchor.value || !preview.value || !validReason.value || busy.value) return
  const token = generation
  busy.value = true; error.value = ''
  try {
    const response = await api.confirm(scopeType.value, scopeId.value, anchor.value.anchorRecordId, { selectedNoShowIds: selected.value, reason: stripWaiverReason(reason.value), previewFingerprint: preview.value.previewFingerprint })
    if (token !== generation) return
    result.value = response.data; resetTarget(); busy.value = false; await loadAnchors()
  } catch (e) {
    if (token !== generation) return
    if (errorStatus(e) === 409) {
      const previousBase = base.value; const previousAnchor = anchor.value?.anchorRecordId
      busy.value = false; const loaded = await loadCandidates()
      if (loaded && base.value === previousBase && anchor.value?.anchorRecordId === previousAnchor) error.value = t('recruitment.waiver.stale')
    }
    else error.value = errorMessage(e)
  } finally { if (token === generation) busy.value = false }
}
watch(selected, () => { preview.value = null }, { deep: true })
watch([scopeType, scopeId], () => { ++generation; busy.value = false; resetTarget(); result.value = null; page.value = 0; void loadAnchors() }, { immediate: true })
onBeforeUnmount(() => { generation++ })
</script>
<template>
  <main class="mx-auto max-w-4xl p-4">
    <PageHeader :title="t('recruitment.waiver.title')" />
    <p class="my-3">{{ t('recruitment.waiver.intro') }}</p>
    <p v-if="result" role="status" class="my-3">{{ t(`recruitment.waiver.${resultKey[result.outcome]}`) }}</p>
    <NuxtLink v-if="result" class="max-md:inline-flex max-md:min-h-11 max-md:min-w-11 max-md:items-center" :to="`/scopes/${encodeURIComponent(scopeType)}/${encodeURIComponent(scopeId)}/waiver-audit/${encodeURIComponent(result.operationId)}`">{{ t('recruitment.waiver.audit') }}</NuxtLink>
    <div v-if="error" role="alert" class="my-3">{{ error }} <Button :label="t('recruitment.waiver.retry')" @click="anchor ? loadCandidates() : loadAnchors()" /></div>
    <LoadingBounce v-if="loading" />
    <template v-else-if="!anchor">
      <DashboardEmptyState v-if="!anchors.length && !error" icon="pi pi-users" :message="t('recruitment.waiver.empty')" />
      <ul v-else class="space-y-2">
        <li v-for="item in anchors" :key="item.anchorRecordId"><Button :label="`${targetName(item)} · ${formatDateTime(item.recordedAt)} · ${t('recruitment.waiver.recordId', { id: item.anchorRecordId })}`" severity="secondary" outlined @click="selectAnchor(item)" /></li>
      </ul>
      <Paginator v-if="total > 20" :first="page * 20" :rows="20" :total-records="total" @page="changePage" />
    </template>
    <template v-else>
      <Button :label="t('button.back')" text :disabled="busy" @click="resetTarget()" />
      <h2 class="text-lg font-semibold">{{ targetName(anchor) }}</h2>
      <p v-if="!candidates.length && !error">{{ t('recruitment.waiver.empty') }}</p>
      <div v-for="item in candidates" :key="item.noShowRecordId" class="my-2 flex items-center gap-2">
        <Checkbox v-model="selected" :disabled="busy" :input-id="`absence-${item.noShowRecordId}`" :value="item.noShowRecordId" />
        <label :for="`absence-${item.noShowRecordId}`" class="flex min-h-11 flex-1 items-center">{{ formatDateTime(item.recordedAt) }} · {{ t('recruitment.waiver.recordId', { id: item.noShowRecordId }) }}</label>
      </div>
      <p>{{ t('recruitment.waiver.selected', { count: selected.length }) }}</p>
      <Button :label="t('recruitment.waiver.preview')" :disabled="!selected.length || busy" :loading="busy" @click="calculate" />
      <section v-if="preview" class="my-4 space-y-3">
        <p role="status">{{ t(`recruitment.waiver.${previewKey[preview.outcome]}`) }}</p>
        <label for="waiver-reason" class="block">{{ t('recruitment.waiver.reason') }}</label>
        <p id="waiver-reason-help">{{ t('recruitment.waiver.reasonHelp') }}</p>
        <Textarea id="waiver-reason" v-model="reason" :disabled="busy" aria-describedby="waiver-reason-help" class="w-full" rows="6" />
        <Button :label="t('recruitment.waiver.confirm')" :disabled="!validReason || busy" :loading="busy" @click="confirmWaiver" />
      </section>
    </template>
  </main>
</template>
