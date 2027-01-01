<script setup lang="ts">
import {
  APPLICATION_PAGE_SIZE,
  useParkingApplicationFlow,
} from '~/composables/parking/useParkingApplicationFlow'
import { fetchAllSpaces, isApplicableSpace } from '~/composables/parking/useParkingSpaceList'
import { useParkingSpacesApi } from '~/composables/parking/useParkingSpacesApi'
import { useParkingApplicationsApi } from '~/composables/parking/useParkingApplicationsApi'
import { resolveParkingErrorKey } from '~/composables/parking/parkingErrors'
import type { ApplicationResponse, ParkingSpaceResponse } from '~/types/parking'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
}>()

const { t } = useI18n()
const confirm = useConfirm()
const auth = useAuthStore()
const { getSpaces } = useParkingSpacesApi()
const managementApi = useParkingApplicationsApi()
const { handleApiError } = useErrorHandler()
const notification = useNotification()
const managementBusy = ref(false)
const managementNeedsRefresh = ref(false)
const lotterySpaceId = ref<number | null>(null)
const lotteryResult = ref<ApplicationResponse[]>([])
const lotteryResultSpace = ref('')
const now = ref(Date.now())
let clockTimer: ReturnType<typeof setInterval> | undefined
const { loadPermissions, isScopeAdmin, roleName, can } = useRoleAccess(props.scopeType, props.scopeId)

const spaces = ref<ParkingSpaceResponse[]>([])
const loading = ref(false)
const loadError = ref<unknown>(null)
const applyVisible = ref(false)

/**
 * 申請の全件を見られるか。BE はスコープの ADMIN / MANAGE_PARKING 保有者だけを全件閲覧・承認に通す
 * （所属のない SYSTEM_ADMIN は 403）ため、SYSTEM_ADMIN を含む isAdmin ではなく isScopeAdmin で判定する。
 * FE の出し分けは導線の整理であり、認可は BE が守る。
 */
const canManage = computed(() => isScopeAdmin.value || can('MANAGE_PARKING'))
/** 申請できるのはスコープの MEMBER 以上（SUPPORTER・所属のない SYSTEM_ADMIN は BE が 403）。 */
const canApply = computed(
  () => isScopeAdmin.value || roleName.value === 'DEPUTY_ADMIN' || roleName.value === 'MEMBER',
)

const applicableSpaces = computed(() => spaces.value.filter(isApplicableSpace))

async function loadSpaces() {
  loading.value = true
  loadError.value = null
  try {
    spaces.value = await fetchAllSpaces((page, size) =>
      getSpaces(props.scopeType, props.scopeId, { page, size }),
    )
  } catch (e) {
    loadError.value = e
  } finally {
    loading.value = false
  }
}

const flow = useParkingApplicationFlow(props.scopeType, props.scopeId, {
  // 409/404/422 のあとは区画の受付状況が変わっている可能性があるので取り直す
  onStale: loadSpaces,
})

const spaceNumbers = computed<Record<number, string>>(() => {
  const map: Record<number, string> = {}
  for (const s of spaces.value) if (s.id != null && s.spaceNumber) map[s.id] = s.spaceNumber
  return map
})
const vehicleLabels = computed<Record<number, string>>(() => {
  const map: Record<number, string> = {}
  for (const v of flow.vehicles.value)
    if (v.id != null) map[v.id] = v.nickname ? `${v.plateNumber} (${v.nickname})` : String(v.plateNumber)
  return map
})
const currentUserId = computed(() => {
  const id = auth.user?.id
  return id == null ? null : Number(id)
})

async function openApply() {
  applyVisible.value = true
  // 開く直前に最新の受付状況・車両を取り直す（古い一覧のまま申請して 409/422 になるのを減らす）
  await Promise.all([loadSpaces(), flow.loadVehicles()])
}

async function onSubmit(body: { spaceId: number; vehicleId: number; message?: string }) {
  const ok = await flow.submit(body)
  if (ok) {
    applyVisible.value = false
    await loadSpaces()
  }
}

function onCancel(app: ApplicationResponse) {
  if (managementBusy.value || managementNeedsRefresh.value || flow.loading.value) return
  const space = app.spaceId != null ? spaceNumbers.value[app.spaceId] : undefined
  confirm.require({
    header: t('parking.applications.cancelConfirm.header'),
    message: t('parking.applications.cancelConfirm.message', { space: space ?? `#${app.spaceId}` }),
    icon: 'pi pi-exclamation-triangle',
    acceptLabel: t('parking.applications.cancelConfirm.accept'),
    rejectLabel: t('parking.applications.cancelConfirm.reject'),
    acceptProps: { severity: 'danger' },
    accept: async () => {
      if (managementBusy.value || managementNeedsRefresh.value) return
      await flow.cancel(app)
    },
  })
}

const lotterySpaces = computed(() => spaces.value.filter((s) => {
  if (s.id == null || s.allocationMethod !== 'LOTTERY' || s.status !== 'VACANT') return false
  if (s.applicationStatus === 'LOTTERY_CLOSED') return true
  if (s.applicationStatus !== 'ACCEPTING' || !s.applicationDeadline) return false
  // BE の offset なし LocalDateTime は Asia/Tokyo の壁時計。
  const deadline = /(?:Z|[+-]\d{2}:?\d{2})$/i.test(s.applicationDeadline) ? s.applicationDeadline : `${s.applicationDeadline}+09:00`
  return Date.parse(deadline) <= now.value
}))
const selectedLotteryAvailable = computed(() => lotterySpaces.value.some(s => s.id === lotterySpaceId.value))
async function refreshManagementData() {
  managementNeedsRefresh.value = true
  const [,, permission] = await Promise.all([loadSpaces(), flow.loadApplications(), loadPermissions()])
  if (!loadError.value && !flow.loadError.value && permission?.ok !== false) managementNeedsRefresh.value = false
}
async function refreshManagement() {
  if (managementBusy.value) return
  managementBusy.value = true
  try { await refreshManagementData() } finally { managementBusy.value = false }
}
async function manage(action: () => Promise<unknown>) {
  if (!canManage.value || managementBusy.value || managementNeedsRefresh.value || flow.loading.value || loading.value || flow.cancellingIds.value.length > 0) return
  managementBusy.value = true
  try {
    await action()
    notification.success(t('parking.management.success'))
    await refreshManagementData()
  } catch (error) {
    const key = resolveParkingErrorKey(error)
    if (key) notification.error(t('dialog.error'), t(key))
    else handleApiError(error)
    // 応答が失われた場合も結果を確認するまで再送しない。
    managementNeedsRefresh.value = true
  } finally {
    managementBusy.value = false
  }
}
function confirmManagement(kind: 'approve' | 'reject' | 'lottery', id: number | undefined) {
  if (!canManage.value || managementBusy.value || managementNeedsRefresh.value || id == null || (kind === 'lottery' && !lotterySpaces.value.some(s => s.id === id))) return
  confirm.require({
    header: t(`parking.management.${kind}`),
    message: t(`parking.management.${kind}Confirm`),
    acceptLabel: t(`parking.management.${kind}`),
    rejectLabel: t('parking.applications.cancelConfirm.reject'),
    accept: () => {
      if (kind === 'lottery' && !lotterySpaces.value.some(s => s.id === id)) return
      const resultSpace = kind === 'lottery' ? (spaces.value.find(s => s.id === id)?.spaceNumber || `#${id}`) : ''
      if (kind === 'lottery') lotteryResult.value = []
      return manage(() => kind === 'approve'
      ? managementApi.approveApplication(props.scopeType, props.scopeId, id)
      : kind === 'reject'
        ? managementApi.rejectApplication(props.scopeType, props.scopeId, id, {})
        : managementApi.runApplicationLottery(props.scopeType, props.scopeId, id).then((result) => { lotteryResultSpace.value = resultSpace; lotteryResult.value = result.data ?? [] }))
    },
  })
}

onMounted(async () => {
  clockTimer = setInterval(() => { now.value = Date.now() }, 1000)
  await Promise.all([
    loadSpaces(),
    loadPermissions(),
    flow.loadApplications(0),
    flow.loadVehicles(),
  ])
})
onBeforeUnmount(() => { if (clockTimer) clearInterval(clockTimer) })
</script>

<template>
  <div class="space-y-4">
    <div class="flex items-center justify-between gap-2">
      <PageHeader :title="t('parking.title')" />
      <div class="flex gap-2">
        <Button
          v-if="canApply"
          :label="t('parking.apply.button')"
          icon="pi pi-send"
          data-testid="parking-apply-open"
          @click="openApply"
        />
      </div>
    </div>

    <SectionCard
      :title="canManage ? t('parking.applications.titleAll') : t('parking.applications.title')"
    >
      <DashboardErrorState
        v-if="flow.loadError.value"
        :error="flow.loadError.value"
        @retry="flow.loadApplications()"
      />
      <PageLoading v-else-if="flow.loading.value && flow.applications.value.length === 0" />
      <DashboardEmptyState
        v-else-if="flow.applications.value.length === 0"
        icon="pi pi-inbox"
        :message="t('parking.applications.empty')"
      />
      <ParkingApplicationList
        v-else
        :applications="flow.applications.value"
        :total="flow.total.value"
        :page="flow.page.value"
        :rows="APPLICATION_PAGE_SIZE"
        :space-numbers="spaceNumbers"
        :vehicle-labels="vehicleLabels"
        :current-user-id="currentUserId"
        :can-manage="canManage"
        :management-disabled="managementBusy || managementNeedsRefresh || flow.loading.value || loading || flow.cancellingIds.value.length > 0"
        @approve="confirmManagement('approve', $event.id)"
        @reject="confirmManagement('reject', $event.id)"
        @cancel="onCancel"
        @page="flow.loadApplications"
      />
    </SectionCard>

    <SectionCard v-if="canManage || managementNeedsRefresh" :title="t('parking.management.lottery')">
      <p v-if="managementNeedsRefresh" role="alert">{{ t('parking.management.refreshRequired') }}</p>
      <Button v-if="managementNeedsRefresh" data-testid="parking-management-refresh" :label="t('parking.management.refresh')" :loading="managementBusy" @click="refreshManagement" />
      <template v-if="canManage">
      <label for="parking-lottery-space">{{ t('parking.management.space') }}</label>
      <select id="parking-lottery-space" v-model="lotterySpaceId" :disabled="managementBusy" class="w-full rounded border border-surface-300 p-2" @change="lotteryResult = []">
        <option :value="null">{{ t('parking.management.selectSpace') }}</option>
        <option v-for="space in lotterySpaces" :key="space.id" :value="space.id">{{ space.spaceNumber }}</option>
      </select>
      <Button data-testid="parking-application-lottery" :label="t('parking.management.lottery')" :disabled="!selectedLotteryAvailable || managementBusy || managementNeedsRefresh || flow.loading.value || loading || flow.cancellingIds.value.length > 0" @click="confirmManagement('lottery', lotterySpaceId ?? undefined)" />
      <div v-if="lotteryResult.length" data-testid="parking-lottery-results">
        <p>{{ t('parking.management.lotteryResultFor', { space: lotteryResultSpace }) }}</p>
        <ul>
        <li v-for="result in lotteryResult" :key="result.id">{{ result.user?.displayName || `#${result.userId}` }} — {{ result.status === 'APPROVED' ? t('parking.management.winner') : t('parking.management.notSelected') }}<span v-if="result.lotteryNumber != null"> ({{ result.lotteryNumber }})</span></li>
        </ul>
      </div>
      </template>
    </SectionCard>

    <SectionCard :title="t('parking.spaces.title')">
      <PageLoading v-if="loading && spaces.length === 0" />
      <DashboardErrorState
        v-else-if="loadError && spaces.length === 0"
        :error="loadError"
        @retry="loadSpaces"
      />
      <DashboardEmptyState
        v-else-if="spaces.length === 0"
        icon="pi pi-car"
        :message="t('parking.spaces.empty')"
      />
      <template v-else>
        <p v-if="loadError" class="mb-2 text-sm text-red-600" data-testid="parking-spaces-refresh-error">
          {{ t('parking.spaces.refreshError') }}
          <Button :label="t('parking.apply.retry')" text size="small" @click="loadSpaces" />
        </p>
        <ParkingSpaceGrid :spaces="spaces" />
      </template>
    </SectionCard>

    <!-- 駐車場設定は ADMIN / MANAGE_PARKING 保有者だけに出す（CMP-261209-0440。認可は BE が守る） -->
    <SectionCard v-if="canManage" :title="t('parking.settings.title')">
      <ParkingSettingsForm :scope-type="scopeType" :scope-id="scopeId" />
    </SectionCard>

    <ParkingApplicationForm
      v-model:visible="applyVisible"
      :spaces="applicableSpaces"
      :vehicles="flow.vehicles.value"
      :vehicles-loaded="flow.vehiclesLoaded.value"
      :vehicles-error="flow.vehiclesError.value"
      :submitting="flow.submitting.value"
      @submit="onSubmit"
      @register-vehicle="flow.registerVehicle"
      @retry-vehicles="flow.loadVehicles"
    />
  </div>
</template>
