<script setup lang="ts">
import dayjs from 'dayjs'
import { daysUntilAnniversary } from '~/utils/anniversaryDays'
import type { AnniversaryResponse, AnniversaryRequest } from '~/types/anniversary'

definePageMeta({ layout: 'team', middleware: 'auth' })

const { t } = useI18n()
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { isAdminOrDeputy, loadPermissions } = useRoleAccess('team', teamSlug)
const anniversaryApi = useAnniversaryApi()
const { showError } = useNotification()
const { userTimezone } = useDatetime()

const anniversaries = ref<AnniversaryResponse[]>([])
const upcoming = ref<AnniversaryResponse[]>([])
const loading = ref(true)
const showDialog = ref(false)
const editingItem = ref<AnniversaryResponse | null>(null)

const form = reactive<AnniversaryRequest>({
  name: '',
  date: dayjs().tz(userTimezone.value).format('YYYY-MM-DD'),
  repeatAnnually: true,
  notifyDaysBefore: 7,
})

async function load() {
  loading.value = true
  try {
    const [allRes, upcomingRes] = await Promise.all([
      anniversaryApi.listAnniversaries(teamSlug),
      anniversaryApi.getUpcoming(teamSlug),
    ])
    anniversaries.value = allRes.data
    upcoming.value = upcomingRes.data
  } catch {
    showError(t('familyTeam.anniversary.load_failed'))
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingItem.value = null
  Object.assign(form, {
    name: '',
    date: dayjs().tz(userTimezone.value).format('YYYY-MM-DD'),
    repeatAnnually: true,
    notifyDaysBefore: 7,
  })
  showDialog.value = true
}

function openEdit(item: AnniversaryResponse) {
  editingItem.value = item
  Object.assign(form, {
    name: item.name,
    date: item.date,
    repeatAnnually: item.repeatAnnually,
    notifyDaysBefore: item.notifyDaysBefore ?? 7,
  })
  showDialog.value = true
}

async function save() {
  try {
    if (editingItem.value) {
      await anniversaryApi.updateAnniversary(teamSlug, editingItem.value.id, form)
    } else {
      await anniversaryApi.createAnniversary(teamSlug, form)
    }
    showDialog.value = false
    await load()
  } catch {
    showError(t('familyTeam.common.save_failed'))
  }
}

async function remove(item: AnniversaryResponse) {
  if (!confirm(t('familyTeam.common.delete_confirm', { name: item.name }))) return
  try {
    await anniversaryApi.deleteAnniversary(teamSlug, item.id)
    await load()
  } catch {
    showError(t('familyTeam.common.delete_failed'))
  }
}

/** 近日の記念日の残り日数の表示。今日は利用者のタイムゾーンで決める */
function daysLeftLabel(item: AnniversaryResponse): string {
  const today = dayjs().tz(userTimezone.value).format('YYYY-MM-DD')
  const count = daysUntilAnniversary(item.date, item.repeatAnnually, today)
  return count === 0 ? t('familyTeam.anniversary.today') : t('familyTeam.anniversary.days_left', { count })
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
            <PageHeader :title="$t('familyTeam.anniversary.title')" />
            <Button v-if="isAdminOrDeputy" :label="$t('familyTeam.anniversary.add')" icon="pi pi-plus" class="shrink-0 whitespace-nowrap" @click="openCreate" />
          </div>

          <PageLoading v-if="loading" size="40px" />

          <!-- 近日の記念日 -->
          <div v-if="upcoming.length > 0" class="mb-6">
            <h2 class="mb-2 text-lg font-semibold">{{ $t('familyTeam.anniversary.upcoming') }}</h2>
            <div class="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
              <div
                v-for="item in upcoming"
                :key="'up-' + item.id"
                class="rounded-xl border border-primary/30 bg-primary/5 p-4"
              >
                <div class="flex items-center justify-between">
                  <p class="font-semibold">{{ item.name }}</p>
                  <Tag :value="daysLeftLabel(item)" severity="warn" />
                </div>
                <p class="mt-1 text-sm text-surface-500">{{ item.date }}</p>
              </div>
            </div>
          </div>

          <!-- 全記念日一覧 -->
          <div v-if="!loading" class="flex flex-col gap-2">
            <SectionCard
              v-for="item in anniversaries"
              :key="item.id"
            >
              <div class="flex items-center justify-between">
                <div>
                  <p class="font-semibold">{{ item.name }}</p>
                  <div class="flex flex-wrap items-center gap-2 text-sm text-surface-500">
                    <span class="whitespace-nowrap">{{ item.date }}</span>
                    <Tag v-if="item.repeatAnnually" :value="$t('familyTeam.anniversary.yearly')" severity="info" class="whitespace-nowrap text-xs" />
                    <span v-if="item.notifyDaysBefore">{{ $t('familyTeam.anniversary.notify_before', { count: item.notifyDaysBefore }) }}</span>
                  </div>
                </div>
                <div v-if="isAdminOrDeputy" class="flex shrink-0 gap-2">
                  <Button icon="pi pi-pencil" text rounded @click="openEdit(item)" />
                  <Button icon="pi pi-trash" text rounded severity="danger" @click="remove(item)" />
                </div>
              </div>
            </SectionCard>
            <DashboardEmptyState
              v-if="anniversaries.length === 0 && !loading"
              icon="pi pi-gift"
              :message="$t('familyTeam.anniversary.empty')"
            />
          </div>

          <!-- 作成/編集ダイアログ -->
          <Dialog
            v-model:visible="showDialog"
            :header="editingItem ? $t('familyTeam.anniversary.edit') : $t('familyTeam.anniversary.add')"
            modal
            class="w-full max-w-md"
          >
            <div class="flex flex-col gap-4">
              <div>
                <label class="mb-1 block text-sm font-medium">{{ $t('familyTeam.anniversary.form.name') }}</label>
                <InputText v-model="form.name" class="w-full" :placeholder="$t('familyTeam.anniversary.form.name_placeholder')" />
              </div>
              <div>
                <label class="mb-1 block text-sm font-medium">{{ $t('familyTeam.anniversary.form.date') }}</label>
                <InputText v-model="form.date" type="date" class="w-full" />
              </div>
              <div class="flex items-center gap-2">
                <Checkbox v-model="form.repeatAnnually" :binary="true" input-id="repeatAnnually" />
                <label for="repeatAnnually" class="text-sm">{{ $t('familyTeam.anniversary.form.repeat') }}</label>
              </div>
              <div>
                <label class="mb-1 block text-sm font-medium">{{ $t('familyTeam.anniversary.form.notify_days') }}</label>
                <InputNumber v-model="form.notifyDaysBefore" :min="0" :max="90" class="w-full" />
              </div>
            </div>
            <template #footer>
              <Button :label="$t('button.cancel')" text @click="showDialog = false" />
              <Button :label="editingItem ? $t('button.update') : $t('button.create')" @click="save" />
            </template>
          </Dialog>
        </div>
    </template>
  </div>
</template>
