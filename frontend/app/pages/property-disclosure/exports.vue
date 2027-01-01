<script setup lang="ts">
/**
 * 重要事項説明書（参考） 出力履歴一覧（F09.14 Phase 2-β-5）。
 *
 * URL: /property-disclosure/exports?organizationId=N
 *
 * - DataTable: createdAt / templateCodeSnapshot / outputFormat / sha256（短縮） / アクション
 * - ダウンロードボタン → GET /{exportId}/download → presigned URL → window.open
 * - SHA-256 検証失敗時（DISCLOSURE_010 / 503）はトーストでエラー通知
 */
import dayjs from 'dayjs'
import { createLatestGuard } from '~/utils/latestRequest'
import type { DisclosureExport } from '~/types/disclosure'

definePageMeta({ middleware: 'auth' })

const route = useRoute()
const { t } = useI18n()
const { error: showError } = useNotification()
const { userTimezone } = useDatetime()

const organizationId = computed<string>(() => {
  const raw = route.query.organizationId
  return raw ? String(Array.isArray(raw) ? raw[0] : raw) : ''
})

// 管理者・副管理者と確定するまで、disclosure の API を呼ばない（CMP-261226-1810）
const { accessState, accessError, numericOrgId, isAdmin, loadAccess, captureAccess } = useDisclosureAccess(organizationId)
// 確定前は 0（load は allowed のときだけ API を呼び、操作の部品も allowed のときだけ出す）
const api = computed(() => useDisclosureApi(numericOrgId.value ?? 0))

// 保管期限延長ダイアログ制御
const extendDialogOpen = ref(false)
const extendTargetExport = ref<DisclosureExport | null>(null)

function openExtendDialog(item: DisclosureExport) {
  extendTargetExport.value = item
  extendDialogOpen.value = true
}

function onExtended(updated: DisclosureExport) {
  // 一覧の expiresAt を即時反映
  const idx = exports_.value.findIndex(e => e.exportId === updated.exportId)
  if (idx >= 0) {
    const cur = exports_.value[idx]
    if (cur) exports_.value[idx] = { ...cur, expiresAt: updated.expiresAt }
  }
}

const exports_ = ref<DisclosureExport[]>([])
const totalElements = ref(0)
const loading = ref(false)
const page = ref(0)
const size = ref(20)

const loadGuard = createLatestGuard()

async function load() {
  if (accessState.value !== 'allowed') return
  const isLatest = loadGuard.next()
  loading.value = true
  try {
    const res = await api.value.listExports({ page: page.value, size: size.value })
    if (!isLatest()) return
    exports_.value = res.data
    totalElements.value = res.meta?.total ?? res.data.length
  } catch {
    if (isLatest()) showError(t('disclosure.errors.loadFailed'))
  } finally {
    if (isLatest()) loading.value = false
  }
}

// 権限を失った・組織や利用者が替わったら、読み込み済みの内容と応答待ちをその場で捨てる
watch(accessState, (state) => {
  loadGuard.next()
  exports_.value = []
  totalElements.value = 0
  page.value = 0
  loading.value = false
  extendDialogOpen.value = false
  extendTargetExport.value = null
  if (state === 'allowed') void load()
}, { flush: 'sync' })

watch(page, () => load())

onMounted(loadAccess)

async function download(item: DisclosureExport) {
  const isCurrent = captureAccess()
  try {
    const refreshed = await api.value.getExportDownloadUrl(item.exportId)
    if (!isCurrent()) return
    if (refreshed.downloadUrl) {
      window.open(refreshed.downloadUrl, '_blank', 'noopener,noreferrer')
    } else {
      showError(t('disclosure.errors.downloadFailed'))
    }
  } catch (err) {
    if (!isCurrent()) return
    const status = (err as { response?: { status?: number } })?.response?.status
    if (status === 503) {
      showError(t('disclosure.errors.tampered'))
    } else {
      showError(t('disclosure.errors.downloadFailed'))
    }
  }
}

function back() {
  navigateTo({
    path: '/property-disclosure',
    query: { organizationId: String(organizationId.value) },
  })
}

function formatDate(iso: string): string {
  if (!iso) return '-'
  const d = dayjs(iso)
  if (!d.isValid()) return iso
  return d.tz(userTimezone.value).format('YYYY/MM/DD HH:mm')
}

function shortSha(sha: string): string {
  if (!sha) return '-'
  return sha.length > 16 ? `${sha.slice(0, 8)}…${sha.slice(-8)}` : sha
}

function formatSeverity(format: string): 'info' | 'success' | 'secondary' {
  if (format === 'PDF') return 'info'
  if (format === 'EXCEL') return 'success'
  return 'secondary'
}
</script>

<template>
  <div class="space-y-4 p-4 md:p-6">
    <header class="flex flex-wrap items-center justify-between gap-3">
      <div>
        <Button
          v-if="accessState !== 'denied'"
          icon="pi pi-arrow-left"
          :label="t('disclosure.back')"
          severity="secondary"
          text
          @click="back"
        />
        <PageHeader :title="t('disclosure.exportHistory')" class="mt-2" />
      </div>
    </header>

    <p
      v-if="accessState === 'unspecified'"
      class="rounded-md border border-dashed border-yellow-300 bg-yellow-50 p-4 text-sm text-yellow-700 dark:border-yellow-800 dark:bg-yellow-950 dark:text-yellow-200"
    >
      ?organizationId=N
    </p>

    <PageLoading
      v-else-if="accessState === 'loading'"
      size="40px"
      data-testid="disclosure-access-loading"
    />
    <DashboardErrorState
      v-else-if="accessState === 'error'"
      :error="accessError ?? undefined"
      testid="disclosure-access-error"
      @retry="loadAccess"
    />
    <DashboardErrorState
      v-else-if="accessState === 'denied'"
      kind="forbidden"
      testid="disclosure-access-denied"
    />

    <section v-else class="space-y-4">
      <div
        v-if="loading"
        class="rounded-md border border-surface-200 p-8 text-center text-sm text-surface-500 dark:border-surface-700"
      >
        {{ t('disclosure.loading') }}
      </div>

      <div
        v-else-if="exports_.length === 0"
        class="rounded-md border border-dashed border-surface-300 p-8 text-center text-sm text-surface-500 dark:border-surface-700"
        data-testid="disclosure-exports-empty"
      >
        {{ t('disclosure.noExports') }}
      </div>

      <DataTable
        v-else
        :value="exports_"
        striped-rows
        :data-key="'id'"
        responsive-layout="scroll"
        data-testid="disclosure-exports-table"
      >
        <Column :header="t('disclosure.fields.createdAt')" sortable>
          <template #body="{ data }: { data: DisclosureExport }">
            {{ formatDate(data.createdAt) }}
          </template>
        </Column>
        <Column field="templateCodeSnapshot" :header="t('disclosure.fields.templateCode')" />
        <Column :header="t('disclosure.fields.outputFormat')">
          <template #body="{ data }: { data: DisclosureExport }">
            <Tag
              :severity="formatSeverity(data.outputFormat)"
              :value="t(`disclosure.outputFormat.${data.outputFormat}`)"
            />
          </template>
        </Column>
        <Column :header="t('disclosure.fields.sha256')">
          <template #body="{ data }: { data: DisclosureExport }">
            <code class="text-xs">{{ shortSha(data.sha256) }}</code>
          </template>
        </Column>
        <Column :header="t('disclosure.fields.expiresAt')">
          <template #body="{ data }: { data: DisclosureExport }">
            <span data-testid="disclosure-expires-at">{{ data.expiresAt ? formatDate(data.expiresAt) : '-' }}</span>
          </template>
        </Column>
        <Column :header="''">
          <template #body="{ data }: { data: DisclosureExport }">
            <div class="flex flex-wrap gap-2">
              <Button
                icon="pi pi-download"
                :label="t('disclosure.actions.download')"
                size="small"
                severity="primary"
                :data-testid="`disclosure-download-${data.exportId}`"
                @click="download(data)"
              />
              <Button
                v-if="isAdmin"
                icon="pi pi-clock"
                :label="t('disclosure.extend_expiry')"
                size="small"
                severity="secondary"
                outlined
                :data-testid="`disclosure-extend-expiry-${data.exportId}`"
                @click="openExtendDialog(data)"
              />
            </div>
          </template>
        </Column>
      </DataTable>

      <ExtendExpiryDialog
        v-if="extendTargetExport"
        v-model:open="extendDialogOpen"
        :organization-id="numericOrgId ?? 0"
        :export="extendTargetExport"
        @extended="onExtended"
      />

      <Paginator
        v-if="totalElements > size"
        v-model:first="page"
        :rows="size"
        :total-records="totalElements"
        :rows-per-page-options="[10, 20, 50]"
        @update:rows="(v: number) => (size = v)"
      />
    </section>
  </div>
</template>
