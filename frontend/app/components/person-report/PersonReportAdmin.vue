<script setup lang="ts">
import { isAssignedMemberAdminOnlyError, isHigherRoleBlockError } from '~/utils/loadError'
const props = defineProps<{ scope: 'teams' | 'organizations'; slug: string }>()
type Item = { id: string; status: string; reason: string | null; description: string | null; targetUserId: string | null; targetDisplayName: string | null; createdAt: string; reviewedAt: string | null; targetAlreadyBlocked?: boolean }
const api = useApi()
const { t } = useI18n()
const items = ref<Item[]>([])
const current = ref<Item | null>(null)
const page = ref(0)
const totalPages = ref(0)
const error = ref('')
const busy = ref(false)
const blocked = ref(false)
const confirmBlock = ref(false)
const base = computed(() => `/api/v1/${props.scope}/${encodeURIComponent(props.slug)}`)
async function load(next = page.value) {
  busy.value = true; error.value = ''; items.value = []; current.value = null
  try {
    const result = await api<{ data: { content: Item[]; number: number; totalPages: number } }>(`${base.value}/person-reports`, { query: { page: next, size: 20 } })
    items.value = result.data.content; page.value = result.data.number; totalPages.value = result.data.totalPages
  } catch { error.value = t('adminConsole.personReports.error') } finally { busy.value = false }
}
async function open(item: Item) {
  busy.value = true; error.value = ''; current.value = null; blocked.value = false
  try {
    const result = await api<{ data: Item }>(`${base.value}/person-reports/${encodeURIComponent(item.id)}`)
    current.value = result.data
    blocked.value = result.data.targetAlreadyBlocked === true
  } catch { error.value = t('adminConsole.personReports.error'); current.value = null } finally { busy.value = false }
}
async function outcome(status: 'RESOLVED' | 'DISMISSED') {
  if (!current.value || busy.value) return
  busy.value = true; error.value = ''
  try {
    const result = await api<{ data: Item }>(`${base.value}/person-reports/${encodeURIComponent(current.value.id)}/outcome`, { method: 'PATCH', body: { status } })
    current.value = result.data
    await load()
  } catch { error.value = t(blocked.value ? 'adminConsole.personReports.recordFailedAfterBlock' : 'adminConsole.personReports.error') } finally { busy.value = false }
}
async function block() {
  if (!current.value?.targetUserId || busy.value || blocked.value) return
  busy.value = true; error.value = ''
  try {
    await api(`${base.value}/blocks`, { method: 'POST', body: { userId: current.value.targetUserId } })
    blocked.value = true; confirmBlock.value = false
  } catch (blockError) {
    // 対象が権限グループの割当を持つため ADMIN 本人だけがブロックできる（403 ROLE_021）とき、
    // 対象が同じ立場以上の人のためブロックできない（403 ROLE_005。CMP-261225-1332）ときは理由を出し、
    // 再試行しても通らないので確認ダイアログを閉じる
    const reasonKey = isAssignedMemberAdminOnlyError(blockError)
      ? 'adminConsole.personReports.blockAssignedAdminOnly'
      : isHigherRoleBlockError(blockError) ? 'adminConsole.personReports.blockHigherRole' : null
    error.value = t(reasonKey ?? 'adminConsole.personReports.blockFailed')
    if (reasonKey) confirmBlock.value = false
    try {
      const result = await api<{ data: Item }>(`${base.value}/person-reports/${encodeURIComponent(current.value.id)}`)
      blocked.value = result.data.targetAlreadyBlocked === true
      if (blocked.value) confirmBlock.value = false
    } catch { current.value = null }
  } finally { busy.value = false }
}
onMounted(() => load())
</script>
<template>
  <main class="space-y-4 p-4">
    <h1>{{ $t('adminConsole.personReports.title') }}</h1>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-if="!busy && !items.length">{{ $t('adminConsole.personReports.empty') }}</p>
    <ul data-testid="person-report-list"><li v-for="item in items" :key="item.id"><button @click="open(item)">{{ item.targetDisplayName || '—' }} · {{ $t(`adminConsole.personReports.statuses.${item.status}`) }} · {{ item.createdAt }}</button></li></ul>
    <div><button :aria-label="$t('adminConsole.personReports.previous')" :disabled="busy || page <= 0" @click="load(page - 1)">‹</button> {{ page + 1 }} / {{ Math.max(totalPages, 1) }} <button :aria-label="$t('adminConsole.personReports.next')" :disabled="busy || page + 1 >= totalPages" @click="load(page + 1)">›</button></div>
    <section v-if="current" data-testid="person-report-detail" class="space-y-3">
      <h2>{{ current.targetDisplayName || '—' }}</h2><p>{{ $t(`adminConsole.personReports.statuses.${current.status}`) }} · {{ current.createdAt }}</p><p>{{ current.reason ? $t(`adminConsole.personReports.reasons.${current.reason}`) : '' }} {{ current.description }}</p>
      <p v-if="blocked">{{ $t('adminConsole.personReports.blocked') }}</p>
      <Button v-if="current.targetUserId && !blocked" data-testid="person-report-block" :label="$t('adminConsole.personReports.block')" :disabled="busy" @click="confirmBlock = true" />
      <Button data-testid="person-report-resolve" :label="$t('adminConsole.personReports.resolve')" :disabled="busy || current.status !== 'OPEN'" @click="outcome('RESOLVED')" />
      <Button data-testid="person-report-dismiss" :label="$t('adminConsole.personReports.dismiss')" :disabled="busy || current.status !== 'OPEN'" @click="outcome('DISMISSED')" />
      <Dialog v-model:visible="confirmBlock" data-testid="person-report-block-confirm" modal :header="$t('adminConsole.personReports.block')"><p>{{ $t('adminConsole.personReports.blockWarning') }}</p><Button :label="$t('adminConsole.personReports.block')" :disabled="busy" @click="block" /></Dialog>
    </section>
  </main>
</template>
