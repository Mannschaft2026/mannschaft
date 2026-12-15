<script setup lang="ts">
const props = defineProps<{ targetType: 'USER' | 'SOCIAL_PROFILE'; targetKey: string }>()
const api = useApi()
const extendedScopeOpen = useExtendedScopeOpen()
const { t } = useI18n()
const visible = ref(false)
const options = ref<{ scopeType: string; scopeId: string; name: string }[]>([])
const page = ref(0)
const totalPages = ref(0)
const selected = ref('')
const reason = ref('')
const description = ref('')
const message = ref('')
const busy = ref(false)
const reasons = ['SPAM', 'HARASSMENT', 'INAPPROPRIATE', 'VIOLENCE', 'MISINFORMATION', 'COPYRIGHT', 'OTHER']
async function load(next: number) {
  if (!extendedScopeOpen.value) return
  busy.value = true
  try {
    const result = await api<{ data: { content: typeof options.value; number: number; totalPages: number } }>('/api/v1/person-reports/eligible-scopes', { query: { targetType: props.targetType, targetKey: props.targetKey, page: next, size: 20 } })
    options.value = result.data.content
    page.value = result.data.number
    totalPages.value = result.data.totalPages
  } catch { message.value = t('adminConsole.personReports.error') } finally { busy.value = false }
}
function open() { if (!extendedScopeOpen.value) return; visible.value = true; selected.value = ''; reason.value = ''; description.value = ''; message.value = ''; void load(0) }
async function submit() {
  const scope = options.value.find(o => `${o.scopeType}:${o.scopeId}` === selected.value)
  if (!extendedScopeOpen.value || !scope || !reason.value || description.value.length > 1000 || busy.value) return
  busy.value = true
  try {
    await api('/api/v1/person-reports', { method: 'POST', body: { targetType: props.targetType, targetKey: props.targetKey, scopeType: scope.scopeType, scopeId: scope.scopeId, reason: reason.value, description: description.value || undefined } })
    message.value = t('adminConsole.personReports.sent')
    selected.value = ''
  } catch (error) {
    const status = (error as { response?: { status?: number } }).response?.status
    message.value = t(status === 409 ? 'adminConsole.personReports.duplicate' : status === 404 ? 'adminConsole.personReports.unavailable' : 'adminConsole.personReports.error')
  } finally { busy.value = false }
}
</script>
<template>
  <div v-if="extendedScopeOpen">
    <Button data-testid="person-report-open" :label="$t('adminConsole.personReports.report')" severity="secondary" @click="open" />
    <Dialog v-model:visible="visible" modal :header="$t('adminConsole.personReports.report')">
      <p>{{ $t('adminConsole.personReports.privacy') }}</p>
      <p v-if="message" role="status">{{ message }}</p>
      <p v-if="!busy && options.length === 0">{{ $t('adminConsole.personReports.emptyScopes') }}</p>
      <label>{{ $t('adminConsole.personReports.scope') }}
        <select v-model="selected" data-testid="person-report-scope"><option value="">—</option><option v-for="o in options" :key="`${o.scopeType}:${o.scopeId}`" :value="`${o.scopeType}:${o.scopeId}`">{{ o.name }} ({{ $t(`adminConsole.personReports.scopeTypes.${o.scopeType}`) }})</option></select>
      </label>
      <div><button :aria-label="$t('adminConsole.personReports.previous')" :disabled="page <= 0 || busy" @click="selected = ''; load(page - 1)">‹</button> {{ page + 1 }} / {{ Math.max(totalPages, 1) }} <button :aria-label="$t('adminConsole.personReports.next')" :disabled="page + 1 >= totalPages || busy" @click="selected = ''; load(page + 1)">›</button></div>
      <label>{{ $t('adminConsole.personReports.reason') }} <select v-model="reason" data-testid="person-report-reason"><option value="">—</option><option v-for="r in reasons" :key="r" :value="r">{{ $t(`adminConsole.personReports.reasons.${r}`) }}</option></select></label>
      <label>{{ $t('adminConsole.personReports.details') }} <textarea v-model="description" data-testid="person-report-description" maxlength="1000" /></label>
      <Button data-testid="person-report-submit" :label="$t('adminConsole.personReports.submit')" :disabled="!selected || !reason || description.length > 1000 || busy" @click="submit" />
    </Dialog>
  </div>
</template>
