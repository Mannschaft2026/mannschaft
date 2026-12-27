<script setup lang="ts">
import type { components } from '~/types/generated/index'
import { useTeamLeagueTransfer } from '~/composables/tournament/useTeamLeagueTransfer'
import { classifyLoadError } from '~/utils/loadError'

definePageMeta({ layout: 'team', middleware: 'auth' })

type LeagueTransferResponse = components['schemas']['LeagueTransferResponse']

const { t } = useI18n()
const { formatDate } = useDatetime()
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const notification = useNotification()
const { markIfDenied } = useScopeNotFound()

const { getTeamTransfers } = useTeamLeagueTransfer(teamSlug)

const transfers = ref<LeagueTransferResponse[]>([])
const loading = ref(false)
/** 取得失敗は「履歴なし」ではない。空状態へフォールバックせずエラー状態を出す。 */
const loadFailed = ref(false)

async function load() {
  loading.value = true
  loadFailed.value = false
  try {
    const res = await getTeamTransfers()
    transfers.value = res.data ?? []
  } catch (e) {
    // 非所属・権限なし（403/404）は共通の「見つかりません」へ。トーストは出さない（CMP-261125-1108）
    if (markIfDenied(e)) return
    loadFailed.value = true
    // 5xx のトーストは useApi が一元的に出すため、重ねて出さない（規約 §12）
    if (classifyLoadError(e) !== 'server') notification.error(t('tournament.transfer.history_load_error'))
  } finally {
    loading.value = false
  }
}

function statusLabel(status?: string): string {
  switch (status) {
    case 'DISPATCHED': return t('tournament.transfer.status_dispatched')
    case 'PLACED': return t('tournament.transfer.status_placed')
    case 'DECLINED': return t('tournament.transfer.status_declined')
    case 'CANCELLED': return t('tournament.transfer.status_cancelled')
    default: return status ?? '-'
  }
}

function statusClass(status?: string): string {
  switch (status) {
    case 'DISPATCHED': return 'bg-blue-100 text-blue-700'
    case 'PLACED': return 'bg-green-100 text-green-700'
    case 'DECLINED': return 'bg-red-100 text-red-700'
    case 'CANCELLED': return 'bg-surface-100 text-surface-500'
    default: return 'bg-surface-100'
  }
}

function directionLabel(direction?: string): string {
  if (direction === 'PROMOTION') return t('tournament.transfer.direction_promotion')
  if (direction === 'RELEGATION') return t('tournament.transfer.direction_relegation')
  return direction ?? '-'
}

function directionClass(direction?: string): string {
  if (direction === 'PROMOTION') return 'text-green-600'
  if (direction === 'RELEGATION') return 'text-orange-600'
  return ''
}

onGateOk(load)
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div class="p-4 max-w-3xl mx-auto">
        <h1 class="text-2xl font-bold mb-6">
          {{ $t('tournament.transfer.history_title') }}
        </h1>

        <div v-if="loading" class="text-center py-12 text-surface-500">
          <i class="pi pi-spin pi-spinner text-2xl" />
        </div>

        <DashboardErrorState
          v-else-if="loadFailed"
          testid="league-transfer-history-error-state"
          @retry="load"
        />

        <div v-else-if="transfers.length === 0" class="text-center py-12 text-surface-400">
          <i class="pi pi-arrow-right-arrow-left text-4xl mb-3 block opacity-30" />
          <p>{{ $t('tournament.transfer.empty_history') }}</p>
        </div>

        <div v-else class="space-y-3">
          <div
            v-for="tr in transfers"
            :key="tr.id"
            class="p-4 border border-surface-200 rounded-lg"
          >
            <div class="flex items-center justify-between gap-4">
              <div class="space-y-1">
                <div class="flex items-center gap-2">
                  <span
                    class="px-2 py-0.5 rounded text-xs font-medium"
                    :class="statusClass(tr.status)"
                  >{{ statusLabel(tr.status) }}</span>
                  <span
                    class="text-sm font-semibold"
                    :class="directionClass(tr.direction)"
                  >{{ directionLabel(tr.direction) }}</span>
                  <span v-if="tr.season" class="text-sm text-surface-500">{{ tr.season }}</span>
                </div>
                <div class="text-sm text-surface-600">
                  <span v-if="tr.finalRank">{{ $t('tournament.transfer.rank') }}: {{ $t('tournament.transfer.rank_value', { rank: tr.finalRank }) }}</span>
                  <span v-if="tr.fromOrganizationId" class="ml-3">
                    Org #{{ tr.fromOrganizationId }} → Org #{{ tr.toOrganizationId }}
                  </span>
                </div>
                <div v-if="tr.message" class="text-sm text-surface-500 italic">{{ tr.message }}</div>
                <div v-if="tr.createdAt" class="text-xs text-surface-400">
                  {{ $t('tournament.transfer.created_at') }}: {{ formatDate(tr.createdAt) }}
                </div>
              </div>
            </div>
          </div>
        </div>
      </div>
    </template>
  </div>
</template>
