<script setup lang="ts">
import dayjs from 'dayjs'
import type { DutyRotationResponse, DutyRotationRequest, DutyTodayResponse } from '~/types/duty'

definePageMeta({ layout: 'team', middleware: 'auth' })

const { t } = useI18n()
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { isAdminOrDeputy, loadPermissions } = useRoleAccess('team', teamSlug)
const { listDuties, createDuty, updateDuty, deleteDuty, getTodayDuties } = useDutyApi()
const { showError } = useNotification()
const { userTimezone } = useDatetime()

const duties = ref<DutyRotationResponse[]>([])
const todayDuties = ref<DutyTodayResponse[]>([])
const loading = ref(true)
const showDialog = ref(false)
const editingDuty = ref<DutyRotationResponse | null>(null)

const form = reactive<DutyRotationRequest>({
  dutyName: '',
  rotationType: 'DAILY',
  memberOrder: [],
  startDate: dayjs().tz(userTimezone.value).format('YYYY-MM-DD'),
  icon: '📋',
  isEnabled: true,
})

// 選択肢は表示中の言語切替に追従させる
const rotationTypes = computed(() => [
  { label: t('familyTeam.duty.rotation.DAILY'), value: 'DAILY' },
  { label: t('familyTeam.duty.rotation.WEEKLY'), value: 'WEEKLY' },
  { label: t('familyTeam.duty.rotation.MONTHLY'), value: 'MONTHLY' },
])

/** 既知の種別だけを訳し、未知のコードはそのまま出す */
function rotationLabel(code: string): string {
  return rotationTypes.value.find((o) => o.value === code)?.label ?? code
}

async function load() {
  loading.value = true
  try {
    const [dutiesRes, todayRes] = await Promise.all([listDuties(teamSlug), getTodayDuties(teamSlug)])
    duties.value = dutiesRes.data
    todayDuties.value = todayRes.data
  } catch {
    showError(t('familyTeam.duty.load_failed'))
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingDuty.value = null
  Object.assign(form, {
    dutyName: '',
    rotationType: 'DAILY',
    memberOrder: [],
    startDate: dayjs().tz(userTimezone.value).format('YYYY-MM-DD'),
    icon: '📋',
    isEnabled: true,
  })
  showDialog.value = true
}

function openEdit(duty: DutyRotationResponse) {
  editingDuty.value = duty
  Object.assign(form, {
    dutyName: duty.dutyName,
    rotationType: duty.rotationType,
    memberOrder: [...duty.memberOrder],
    startDate: duty.startDate,
    icon: duty.icon,
    isEnabled: duty.enabled,
  })
  showDialog.value = true
}

async function save() {
  try {
    if (editingDuty.value) {
      await updateDuty(teamSlug, editingDuty.value.id, form)
    } else {
      await createDuty(teamSlug, form)
    }
    showDialog.value = false
    await load()
  } catch {
    showError(t('familyTeam.common.save_failed'))
  }
}

async function remove(duty: DutyRotationResponse) {
  if (!confirm(t('familyTeam.common.delete_confirm', { name: duty.dutyName }))) return
  try {
    await deleteDuty(teamSlug, duty.id)
    await load()
  } catch {
    showError(t('familyTeam.common.delete_failed'))
  }
}

onGateOk(async () => {
  await loadPermissions()
  await load()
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
            <PageHeader :title="$t('familyTeam.duty.title')" />
            <Button v-if="isAdminOrDeputy" :label="$t('familyTeam.duty.add')" icon="pi pi-plus" class="shrink-0 whitespace-nowrap" @click="openCreate" />
          </div>

          <PageLoading v-if="loading" size="40px" />

          <!-- 今日の当番 -->
          <div v-if="todayDuties.length > 0" class="mb-6">
            <h2 class="mb-2 text-lg font-semibold">{{ $t('familyTeam.duty.today') }}</h2>
            <div class="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
              <SectionCard
                v-for="td in todayDuties"
                :key="td.dutyId"
                class="flex items-center gap-3"
              >
                <span class="text-2xl">{{ td.icon }}</span>
                <div>
                  <p class="font-semibold">{{ td.dutyName }}</p>
                  <p class="text-sm text-surface-500">{{ $t('familyTeam.duty.assignee_id', { id: td.assigneeUserId }) }}</p>
                </div>
              </SectionCard>
            </div>
          </div>

          <!-- 当番一覧 -->
          <div v-if="!loading" class="flex flex-col gap-3">
            <SectionCard
              v-for="duty in duties"
              :key="duty.id"
            >
              <div class="flex items-center justify-between">
                <div class="flex items-center gap-3">
                  <span class="text-2xl">{{ duty.icon }}</span>
                  <div>
                    <p class="font-semibold">{{ duty.dutyName }}</p>
                    <div class="flex flex-wrap items-center gap-2 text-sm text-surface-500">
                      <Tag :value="rotationLabel(duty.rotationType)" severity="info" class="whitespace-nowrap" />
                      <span>{{ $t('familyTeam.duty.start_date_value', { date: duty.startDate }) }}</span>
                      <Tag v-if="!duty.enabled" :value="$t('familyTeam.duty.disabled')" severity="warn" />
                    </div>
                  </div>
                </div>
                <div v-if="isAdminOrDeputy" class="flex shrink-0 gap-2">
                  <Button icon="pi pi-pencil" text rounded @click="openEdit(duty)" />
                  <Button icon="pi pi-trash" text rounded severity="danger" @click="remove(duty)" />
                </div>
              </div>
            </SectionCard>

            <DashboardEmptyState
              v-if="duties.length === 0 && !loading"
              icon="pi pi-calendar-clock"
              :message="$t('familyTeam.duty.empty')"
            />
          </div>

          <!-- 作成/編集ダイアログ -->
          <Dialog
            v-model:visible="showDialog"
            :header="editingDuty ? $t('familyTeam.duty.edit') : $t('familyTeam.duty.add')"
            modal
            class="w-full max-w-lg"
          >
            <div class="flex flex-col gap-4">
              <div>
                <label class="mb-1 block text-sm font-medium">{{ $t('familyTeam.duty.form.name') }}</label>
                <InputText v-model="form.dutyName" class="w-full" :placeholder="$t('familyTeam.duty.form.name_placeholder')" />
              </div>
              <div>
                <label class="mb-1 block text-sm font-medium">{{ $t('familyTeam.duty.form.rotation_type') }}</label>
                <Select
                  v-model="form.rotationType"
                  :options="rotationTypes"
                  option-label="label"
                  option-value="value"
                  class="w-full"
                />
              </div>
              <div>
                <label class="mb-1 block text-sm font-medium">{{ $t('familyTeam.duty.form.start_date') }}</label>
                <InputText v-model="form.startDate" type="date" class="w-full" />
              </div>
              <div>
                <label class="mb-1 block text-sm font-medium">{{ $t('familyTeam.duty.form.icon') }}</label>
                <InputText v-model="form.icon" class="w-20" />
              </div>
              <div class="flex items-center gap-2">
                <Checkbox v-model="form.isEnabled" :binary="true" input-id="dutyEnabled" />
                <label for="dutyEnabled" class="text-sm">{{ $t('familyTeam.duty.form.enabled') }}</label>
              </div>
            </div>
            <template #footer>
              <Button :label="$t('button.cancel')" text @click="showDialog = false" />
              <Button :label="editingDuty ? $t('button.update') : $t('button.create')" @click="save" />
            </template>
          </Dialog>
        </div>
    </template>
  </div>
</template>
