<script setup lang="ts">
import type { FeeStatementResponse } from '~/types/payment'

/**
 * F08.9 P8: チーム月次手数料明細ページ。
 * チーム ADMIN のみアクセス可。
 * BE: GET /api/v1/teams/{id}/fee-statements?period=YYYY-MM
 */
definePageMeta({ layout: 'team', middleware: 'auth' })

const { t } = useI18n()
const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const teamId = ref<number | null>(null)
const { resolveScopeId } = useActivityScopeId()
const { getFeeStatement, exportFeeStatementPdf } = usePaymentApi()
const notification = useNotification()
const { markIfDenied, markDenied } = useScopeNotFound()

const { isAdmin, loadPermissions } = useRoleAccess('team', teamSlug.value)

const loading = ref(true)
/** 管理権限が無い（共通の「見つかりません」に置き換わる）。月切替の再取得を止めるために持つ。 */
const permissionDenied = ref(false)

/** 選択中の対象月（YYYY-MM 形式） */
const selectedPeriod = ref<string>(currentYearMonth())
const statement = ref<FeeStatementResponse | null>(null)
const dataLoading = ref(false)
const noData = ref(false)
const pdfDownloading = ref(false)

/** 現在の年月を YYYY-MM 形式で返す。 */
function currentYearMonth(): string {
  const now = new Date()
  const y = now.getFullYear()
  const m = String(now.getMonth() + 1).padStart(2, '0')
  return `${y}-${m}`
}

/** 手数料金額を通貨フォーマットで返す。 */
function formatAmount(amount: number, currency: string): string {
  return new Intl.NumberFormat(undefined, { style: 'currency', currency }).format(amount)
}

async function load() {
  if (teamId.value === null) return
  dataLoading.value = true
  noData.value = false
  statement.value = null
  try {
    const res = await getFeeStatement(teamId.value, selectedPeriod.value)
    statement.value = res.data
  } catch (err: unknown) {
    // 404 = 対象月のデータなし（スコープの不存在ではない）、403 = 共通の「見つかりません」（CMP-261125-1108）、それ以外はエラー通知
    const status = (err as { status?: number })?.status
    if (status === 404) {
      noData.value = true
    } else if (markIfDenied(err)) {
      return
    } else {
      notification.error(t('payment.feeStatements.loadError'))
    }
  } finally {
    dataLoading.value = false
  }
}

/** 権限チェック */
onGateOk(async () => {
  try {
    const result = await loadPermissions()
    if (!result.ok) {
      permissionDenied.value = true
      if (!markIfDenied(result.error)) notification.error(t('payment.feeStatements.loadError'))
      return
    }
    if (!isAdmin.value) {
      // 権限の有無を示唆せず共通の「見つかりません」へ（CMP-261125-1108）
      permissionDenied.value = true
      markDenied()
      return
    }
    teamId.value = await resolveScopeId('TEAM', teamSlug.value)
    if (teamId.value === null) {
      notification.error(t('payment.feeStatements.loadError'))
      return
    }
    await load()
  } catch {
    // スコープ ID の解決失敗（取得失敗）を未所属と区別して利用者に知らせる
    notification.error(t('payment.feeStatements.loadError'))
  } finally {
    loading.value = false
  }
})

watch(selectedPeriod, () => {
  if (!permissionDenied.value) load()
})

async function downloadPdf() {
  if (teamId.value === null) return
  pdfDownloading.value = true
  try {
    const blob = await exportFeeStatementPdf(teamId.value, selectedPeriod.value)
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = `fee-statement-${selectedPeriod.value}.pdf`
    link.click()
    URL.revokeObjectURL(url)
  } catch {
    notification.error(t('payment.feeStatements.loadError'))
  } finally {
    pdfDownloading.value = false
  }
}
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
        <div>
          <!--
            pageTransition(out-in) は単一要素ルートを要求する。ルート直下のコメント＋
            コンポーネント先頭の v-if はフラグメント根（非要素）となりアニメ不能 →
            SPAバックで次ページが空白になる（#1863/#1866 と同型）。単一 <div> で包んで根治。
          -->
          <PageLoading v-if="loading" />

          <!-- メインコンテンツ -->
          <div v-else-if="!permissionDenied" class="container mx-auto max-w-2xl p-4">
            <PageHeader :title="$t('payment.feeStatements.title')" class="mb-4" />

            <!-- 月選択 -->
            <div class="mb-6 flex items-center gap-3">
              <label class="text-sm font-medium text-surface-600" for="fee-period">
                {{ $t('payment.feeStatements.period') }}
              </label>
              <input
                id="fee-period"
                v-model="selectedPeriod"
                type="month"
                class="rounded-lg border border-surface-300 px-3 py-1.5 text-sm focus:outline-none focus:ring-2 focus:ring-primary/50 dark:border-surface-600 dark:bg-surface-800"
              >
              <Button icon="pi pi-file-pdf" label="PDF" :loading="pdfDownloading" @click="downloadPdf" />
            </div>

            <!-- ローディング -->
            <div v-if="dataLoading" class="flex justify-center py-12">
              <LoadingBounce />
            </div>

            <!-- データなし -->
            <div
              v-else-if="noData"
              class="rounded-lg border border-dashed border-surface-300 p-10 text-center text-surface-400"
            >
              {{ $t('payment.feeStatements.noData') }}
            </div>

            <!-- 明細表示 -->
            <div
              v-else-if="statement"
              class="rounded-xl border border-surface-200 bg-surface-0 p-6 dark:border-surface-700 dark:bg-surface-900"
            >
              <dl class="flex flex-col gap-4">
                <!-- 対象月 -->
                <div class="flex items-center justify-between border-b border-surface-100 pb-3 dark:border-surface-700">
                  <dt class="text-sm font-medium text-surface-500">
                    {{ $t('payment.feeStatements.period') }}
                  </dt>
                  <dd class="font-semibold">{{ statement.period }}</dd>
                </div>

                <!-- 手数料合計 -->
                <div class="flex items-center justify-between border-b border-surface-100 pb-3 dark:border-surface-700">
                  <dt class="text-sm font-medium text-surface-500">
                    {{ $t('payment.feeStatements.totalFeeAmount') }}
                  </dt>
                  <dd class="text-xl font-bold text-primary">
                    {{ formatAmount(statement.totalFeeAmount, statement.currency) }}
                  </dd>
                </div>

                <!-- 発行者 -->
                <div class="flex items-center justify-between">
                  <dt class="text-sm font-medium text-surface-500">
                    {{ $t('payment.feeStatements.issuerName') }}
                  </dt>
                  <dd class="text-sm">{{ statement.issuerName }}</dd>
                </div>
              </dl>
            </div>
          </div>
        </div>
    </template>
  </div>
</template>
