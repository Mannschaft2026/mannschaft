<script setup lang="ts">
import { parseRetryAfterSeconds } from '~/composables/useApi'
const props = defineProps<{ targetType: 'USER' | 'SOCIAL_PROFILE'; targetKey: string }>()
const api = useApi()
const extendedScopeOpen = useExtendedScopeOpen()
const { t } = useI18n()
const visible = ref(false)
const options = ref<{ scopeType: string; scopeId: string; name: string }[]>([])
const page = ref(0)
const totalPages = ref(0)
const selected = ref('')
const destination = ref('')
const reason = ref('')
const description = ref('')
const message = ref('')
const busy = ref(false)
const scopeState = ref<'loading' | 'ready' | 'error'>('loading')
let request = 0
let submission = 0
const reasons = ['SPAM', 'HARASSMENT', 'INAPPROPRIATE', 'VIOLENCE', 'MISINFORMATION', 'COPYRIGHT', 'OTHER']
async function load(next: number) {
  if (!extendedScopeOpen.value) return
  const id = ++request
  scopeState.value = 'loading'; options.value = []; selected.value = ''
  try {
    const result = await api<{ data: { content: typeof options.value; number: number; totalPages: number } }>('/api/v1/person-reports/eligible-scopes', { query: { targetType: props.targetType, targetKey: props.targetKey, page: next, size: 20 } })
    if (id !== request) return
    options.value = result.data.content; page.value = result.data.number; totalPages.value = result.data.totalPages; scopeState.value = 'ready'
  } catch {
    if (id === request) scopeState.value = 'error'
  }
}
function open() {
  if (!extendedScopeOpen.value) return
  ++submission; busy.value = false
  visible.value = true; destination.value = ''; selected.value = ''; reason.value = ''; description.value = ''; message.value = ''; page.value = 0; totalPages.value = 0
  void load(0)
}
watch(() => [props.targetType, props.targetKey, extendedScopeOpen.value], () => { ++request; ++submission; busy.value = false; options.value = []; selected.value = ''; destination.value = ''; message.value = ''; if (visible.value && extendedScopeOpen.value) void load(0) })
watch(visible, value => { if (!value) { ++request; ++submission; busy.value = false } })
async function submit() {
  const scope = options.value.find(o => `${o.scopeType}:${o.scopeId}` === selected.value)
  if (!extendedScopeOpen.value || (scopeState.value !== 'ready' && destination.value !== 'PLATFORM') || !destination.value || (destination.value === 'SCOPE' && !scope) || !reason.value || description.value.length > 1000 || busy.value) return
  const id = ++submission
  busy.value = true; message.value = ''
  try {
    const body = { targetType: props.targetType, targetKey: props.targetKey, reason: reason.value, description: description.value || undefined }
    await api(destination.value === 'PLATFORM' ? '/api/v1/person-reports/platform' : '/api/v1/person-reports', { method: 'POST', body: scope && destination.value === 'SCOPE' ? { ...body, scopeType: scope.scopeType, scopeId: scope.scopeId } : body })
    if (id !== submission) return
    message.value = t('adminConsole.personReports.sent'); selected.value = ''; destination.value = ''
  } catch (error) {
    if (id !== submission) return
    const response = (error as { response?: { status?: number; headers?: Headers } }).response
    const seconds = parseRetryAfterSeconds(response?.headers?.get('Retry-After') ?? null)
    message.value = response?.status === 429 ? (seconds === null ? t('adminConsole.personReports.rateLimited') : t('adminConsole.personReports.rateLimitedSeconds', { seconds })) : t(response?.status === 409 ? 'adminConsole.personReports.duplicate' : response?.status === 404 ? 'adminConsole.personReports.unavailable' : 'adminConsole.personReports.error')
  } finally { if (id === submission) busy.value = false }
}
</script>
<template>
  <div v-if="extendedScopeOpen">
    <Button data-testid="person-report-open" :label="$t('adminConsole.personReports.report')" severity="secondary" @click="open" />
    <Dialog v-model:visible="visible" modal :header="$t('adminConsole.personReports.report')">
      <p>{{ $t('adminConsole.personReports.privacy') }}</p>
      <p v-if="message" data-testid="person-report-status" role="status">{{ message }}</p>
      <p v-if="scopeState === 'loading'" role="status">{{ $t('adminConsole.personReports.loading') }}</p>
      <div v-else-if="scopeState === 'error'" role="alert">{{ $t('adminConsole.personReports.error') }} <button @click="load(page)">{{ $t('adminConsole.personReports.retry') }}</button></div>
      <template v-if="scopeState !== 'loading'">
        <p v-if="scopeState === 'ready' && options.length === 0">{{ $t('adminConsole.personReports.emptyScopes') }}</p>
        <label>{{ $t('adminConsole.personReports.destination') }} <select v-model="destination" data-testid="person-report-destination"><option value="">—</option><option value="PLATFORM" data-testid="person-report-platform-option">{{ $t('adminConsole.personReports.platform') }}</option><option v-if="options.length" value="SCOPE">{{ $t('adminConsole.personReports.scope') }}</option></select></label>
        <template v-if="destination === 'SCOPE'"><label>{{ $t('adminConsole.personReports.scope') }} <select v-model="selected" data-testid="person-report-scope"><option value="">—</option><option v-for="o in options" :key="`${o.scopeType}:${o.scopeId}`" :value="`${o.scopeType}:${o.scopeId}`">{{ o.name }} ({{ $t(`adminConsole.personReports.scopeTypes.${o.scopeType}`) }})</option></select></label></template>
        <div v-if="totalPages > 1"><button :aria-label="$t('adminConsole.personReports.previous')" :disabled="page <= 0" @click="load(page - 1)">‹</button> {{ page + 1 }} / {{ totalPages }} <button :aria-label="$t('adminConsole.personReports.next')" :disabled="page + 1 >= totalPages" @click="load(page + 1)">›</button></div>
        <label>{{ $t('adminConsole.personReports.reason') }} <select v-model="reason" data-testid="person-report-reason"><option value="">—</option><option v-for="r in reasons" :key="r" :value="r">{{ $t(`adminConsole.personReports.reasons.${r}`) }}</option></select></label>
        <label>{{ $t('adminConsole.personReports.details') }} <textarea v-model="description" data-testid="person-report-description" maxlength="1000" /></label>
        <Button data-testid="person-report-submit" :label="$t('adminConsole.personReports.submit')" :disabled="!destination || (destination === 'SCOPE' && !selected) || !reason || description.length > 1000 || busy" @click="submit" />
      </template>
    </Dialog>
  </div>
</template>
