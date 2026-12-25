<script setup lang="ts">
definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const safetyApi = useSafetyCheckApi()
const notification = useNotification()
const { t } = useI18n()
const { isAdminOrDeputy, loadPermissions } = useRoleAccess('team', teamSlug)
const { formatDateTime } = useDatetime()

interface SafetyCheck {
  id: number
  title: string
  status: string
  isDrill: boolean
  responseStats: { total: number; responded: number; responseRate: number }
  createdAt: string
  closedAt: string | null
}

const checks = ref<SafetyCheck[]>([])
const loading = ref(true)
/** 取得失敗は「履歴なし」ではない。空状態へフォールバックせずエラー状態を出す。 */
const loadFailed = ref(false)
const showTriggerDialog = ref(false)
const selectedCheckId = ref<number | null>(null)

// 安否確認 API はクエリ scopeId に数値 ID のみ受ける（slug は 400。CMP-261126-1100）
const { resolveTeamNumericId } = useScopeNumericId()

async function loadChecks() {
  loading.value = true
  loadFailed.value = false
  try {
    const res = await safetyApi.listSafetyChecks({ scopeType: 'TEAM', scopeId: await resolveTeamNumericId(teamSlug), size: 20 })
    checks.value = res.data as SafetyCheck[]
  } catch {
    notification.error(t('safetyCheck.load_failed'))
    checks.value = []
    loadFailed.value = true
  } finally {
    loading.value = false
  }
}

function selectCheck(checkId: number) {
  selectedCheckId.value = checkId
}

onGateOk(async () => {
  await loadPermissions()
  await loadChecks()
})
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
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <PageHeader :title="$t('safetyCheck.title')" />
      <Button
        v-if="isAdminOrDeputy"
        :label="$t('safetyCheck.start')"
        icon="pi pi-exclamation-triangle"
        severity="danger"
        @click="showTriggerDialog = true"
      />
    </div>

    <div class="grid grid-cols-1 gap-6 lg:grid-cols-3">
      <!-- 一覧 -->
      <div>
        <div v-if="loading" class="space-y-2">
          <Skeleton v-for="i in 3" :key="i" height="4rem" />
        </div>
        <DashboardErrorState
          v-else-if="loadFailed"
          testid="safety-team-list-error-state"
          @retry="loadChecks"
        />
        <div v-else-if="checks.length > 0" class="space-y-2">
          <div
            v-for="check in checks"
            :key="check.id"
            class="cursor-pointer rounded-lg border border-surface-300 p-3 transition-all hover:shadow-md dark:border-surface-600"
            :class="{ 'border-primary bg-primary/5': selectedCheckId === check.id }"
            @click="selectCheck(check.id)"
          >
            <div class="flex items-center justify-between">
              <p class="text-sm font-medium">
                <span v-if="check.isDrill" class="text-yellow-600">{{ $t('safetyCheck.drill') }}</span>
                {{ check.title }}
              </p>
              <Tag
                class="shrink-0 whitespace-nowrap"
                :value="check.status === 'ACTIVE' ? $t('safetyCheck.active') : $t('safetyCheck.closed')"
                :severity="check.status === 'ACTIVE' ? 'danger' : 'secondary'"
                rounded
              />
            </div>
            <div class="mt-1 flex items-center gap-3 text-xs text-surface-500">
              <span>{{ formatDateTime(check.createdAt) }}</span>
              <span>{{ $t('safetyCheck.list_rate', { rate: Math.round(check.responseStats.responseRate) }) }}</span>
            </div>
          </div>
        </div>
        <DashboardEmptyState v-else icon="pi pi-shield" :message="$t('safetyCheck.empty')" />
      </div>

      <!-- 詳細パネル -->
      <div class="lg:col-span-2">
        <SectionCard v-if="selectedCheckId">
          <SafetyResultsDashboard :check-id="selectedCheckId" />
        </SectionCard>
        <SectionCard v-else class="p-8">
          <DashboardEmptyState icon="pi pi-shield" :message="$t('safetyCheck.select')" />
        </SectionCard>
      </div>
    </div>

    <SafetyCheckTrigger
      v-model:visible="showTriggerDialog"
      :scope-type="'TEAM'"
      :scope-id="teamSlug"
      @triggered="loadChecks"
    />
  </div>
    </template>
  </div>
</template>
