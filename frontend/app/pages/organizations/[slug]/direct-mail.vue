<script setup lang="ts">
import type { DirectMailResponse } from '~/types/line'
definePageMeta({ layout: 'organization', middleware: ['auth', 'org-role-guard'] })
const route = useRoute()
const orgSlug = String(route.params.slug)
const { getMails } = useDirectMailApi()
const { error: showError } = useNotification()
const { t } = useI18n()
const orgApi = useOrganizationApi()
const access = useRoleAccess('organization', orgSlug)
/**
 * 通知クレジット残量パネル（戦役 CMP-261201-2347 陣 A3-2・マスター裁可 3）に渡す組織の数値 ID。
 * 送信は組織の通知クレジット（無料枠 月 10,000 通）を消費するため、上限・停止の予告を出す。残高 API は組織 ADMIN 専用なので
 * ADMIN のときだけ出す（権限の取得に失敗したら出さない）。
 */
const creditOrgId = ref('')

async function loadCreditQuota() {
  const permissions = await access.loadPermissions()
  if (!permissions.ok || !access.isAdmin.value) return
  try {
    const res = await orgApi.getOrganization(orgSlug)
    const numericId = Number(res.data.numericId)
    if (Number.isSafeInteger(numericId) && numericId > 0) creditOrgId.value = String(numericId)
  } catch (e) {
    console.error('組織の取得に失敗しました（通知クレジット残量）', e)
  }
}
const mails = ref<DirectMailResponse[]>([])
const loading = ref(false)
async function load() {
  loading.value = true
  try {
    const res = await getMails('organization', orgSlug)
    mails.value = res.data
  } catch {
    showError(t('directMail.load_failed'))
  } finally {
    loading.value = false
  }
}
const STATUSES = ['DRAFT', 'SCHEDULED', 'SENDING', 'SENT', 'FAILED', 'CANCELLED']
/** 辞書に無い状態はコードのまま出す。 */
function statusLabel(s: string) {
  return STATUSES.includes(s) ? t(`directMail.status.${s}`) : s
}
function getStatusClass(s: string) {
  switch (s) {
    case 'SENT':
      return 'bg-green-100 text-green-700'
    case 'DRAFT':
      return 'bg-surface-100 text-surface-600'
    case 'SCHEDULED':
      return 'bg-blue-100 text-blue-700'
    case 'SENDING':
      return 'bg-yellow-100 text-yellow-700'
    default:
      return 'bg-surface-100'
  }
}
onMounted(() => {
  void load()
  void loadCreditQuota()
})
</script>
<template>
  <div>
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <PageHeader :title="$t('directMail.title')" />
      <Button :label="$t('directMail.create')" icon="pi pi-plus" />
    </div>
    <NotificationCreditQuotaPanel v-if="creditOrgId" class="mb-4" :organization-id="creditOrgId" />
    <PageLoading v-if="loading" size="40px" />
    <div v-else class="flex flex-col gap-2">
      <div
        v-for="m in mails"
        :key="m.id"
        class="flex items-center gap-4 rounded-xl border border-surface-300 bg-surface-0 p-4"
      >
        <div class="flex-1">
          <h3 class="text-sm font-semibold">{{ m.title }}</h3>
          <p class="text-xs text-surface-400">{{ m.subject }}</p>
        </div>
        <span
          :class="getStatusClass(String(m.status))"
          class="shrink-0 whitespace-nowrap rounded px-2 py-0.5 text-xs font-medium"
          >{{ statusLabel(String(m.status)) }}</span
        >
        <div class="text-right text-xs text-surface-400">
          <p>{{ $t('directMail.sent_count', { sent: m.sentCount, total: m.recipientCount }) }}</p>
          <p>{{ $t('directMail.open_count', { count: m.openCount }) }}</p>
        </div>
      </div>
      <DashboardEmptyState v-if="mails.length === 0" icon="pi pi-envelope" :message="$t('directMail.empty')" />
    </div>
  </div>
</template>
