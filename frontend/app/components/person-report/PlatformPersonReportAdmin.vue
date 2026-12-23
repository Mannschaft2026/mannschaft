<script setup lang="ts">
type Item = { id: string; status: string; reason: string | null; description?: string | null; targetDisplayName: string | null; createdAt: string | null; reviewedAt: string | null }
const api = useApi()
const { t } = useI18n()
const { formatDateTime } = useDatetime()
const gate = useExtendedScopeOpen()
const items = ref<Item[]>([])
const current = ref<Item | null>(null)
const page = ref(0)
const totalPages = ref(0)
const error = ref('')
const busy = ref(false)
let request = 0
const base = '/api/v1/admin/moderation/person-reports'
async function load(next = page.value) {
  if (!gate.value) return
  const id = ++request
  busy.value = true
  error.value = ''
  items.value = []
  current.value = null
  try {
    const result = await api<{ data: { content: Item[]; number: number; totalPages: number } }>(base, { query: { page: next, size: 20 } })
    if (id !== request || !gate.value) return
    items.value = result.data.content
    page.value = result.data.number
    totalPages.value = result.data.totalPages
  } catch { if (id === request) error.value = t('adminConsole.personReports.error') } finally { if (id === request) busy.value = false }
}
async function open(item: Item) {
  if (!gate.value || busy.value) return
  const id = ++request
  busy.value = true
  error.value = ''
  current.value = null
  try {
    const result = await api<{ data: Item }>(`${base}/${encodeURIComponent(item.id)}`)
    if (id === request && gate.value) current.value = result.data
  } catch { if (id === request) error.value = t('adminConsole.personReports.error') } finally { if (id === request) busy.value = false }
}
async function outcome(status: 'RESOLVED' | 'DISMISSED') {
  if (!gate.value || !current.value || busy.value) return
  const id = ++request
  busy.value = true
  error.value = ''
  try {
    await api(`${base}/${encodeURIComponent(current.value.id)}/outcome`, { method: 'PATCH', body: { status } })
    if (id === request && gate.value) await load()
  } catch (e) {
    if (id !== request || !gate.value) return
    const statusCode = (e as { response?: { status?: number } }).response?.status
    error.value = t(statusCode === 409 ? 'adminConsole.personReports.conflict' : 'adminConsole.personReports.error')
  } finally { if (id === request) busy.value = false }
}
watch(gate, value => { if (!value) { ++request; items.value = []; current.value = null; busy.value = false } else void load(0) })
onMounted(() => load())
onUnmounted(() => { ++request })
</script>
<template>
  <section v-if="gate" class="space-y-4" data-testid="platform-person-report-list">
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-if="busy" role="status">{{ $t('adminConsole.personReports.loading') }}</p>
    <p v-else-if="!error && !items.length">{{ $t('adminConsole.personReports.empty') }}</p>
    <ul>
      <li v-for="item in items" :key="item.id">
        <button :data-testid="`platform-person-report-row-${item.id}`" :disabled="busy" @click="open(item)">
          {{ item.targetDisplayName || '—' }} · {{ $t(`adminConsole.personReports.statuses.${item.status}`) }} · {{ formatDateTime(item.createdAt) }}
        </button>
      </li>
    </ul>
    <div><button :aria-label="$t('adminConsole.personReports.previous')" :disabled="busy || page <= 0" @click="load(page - 1)">‹</button> {{ page + 1 }} / {{ Math.max(totalPages, 1) }} <button :aria-label="$t('adminConsole.personReports.next')" :disabled="busy || page + 1 >= totalPages" @click="load(page + 1)">›</button></div>
    <section v-if="current" data-testid="platform-person-report-detail" class="space-y-3">
      <h2>{{ current.targetDisplayName || '—' }}</h2><p data-testid="platform-person-report-status">{{ $t(`adminConsole.personReports.statuses.${current.status}`) }} · {{ formatDateTime(current.createdAt) }}</p><p>{{ current.reason ? $t(`adminConsole.personReports.reasons.${current.reason}`) : '' }} {{ current.description }}</p>
      <Button data-testid="platform-person-report-resolve" :label="$t('adminConsole.personReports.resolve')" :disabled="busy || current.status !== 'OPEN'" @click="outcome('RESOLVED')" />
      <Button data-testid="platform-person-report-dismiss" :label="$t('adminConsole.personReports.dismiss')" :disabled="busy || current.status !== 'OPEN'" @click="outcome('DISMISSED')" />
    </section>
  </section>
</template>
