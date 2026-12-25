<script setup lang="ts">
import { toLocalDateString } from '~/utils/localDate'
import ShiftScheduleList from '~/components/shift/ShiftScheduleList.vue'
definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const teamSlug = String(route.params.slug)
const { team: gateTeam, state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const shiftApi = useShiftApi()

// 数値 teamId が必要な API 向けの解決経路。
// `TeamResponse.id` は slug と同値の URL 識別子であり数値 ID ではないため、必ず `numericId` を使う。
//
// 親 pages/teams/[slug].vue の provide は「シェル対象ルート」でしか team を取得しない
// （SHELL_SEGMENTS に 'shifts' は含まれない）。したがって本ページでは team が永久に null であり、
// シェルの provide だけに頼ると ShiftSwapList が骨組みのまま一生描画されない。
// 未解決を握りつぶさず、本ページ自身で slug → numericId を解決する。
const { team } = useTeamShellContext()
const notification = useNotification()
const { t } = useI18n()
const { markIfDenied, markDenied } = useScopeNotFound()
const resolvedNumericId = ref<number | null>(null)
const teamLoading = ref(true)
const teamLoadFailed = ref(false)
const teamNumericId = computed<number | null>(
  () => team.value?.numericId ?? resolvedNumericId.value,
)

// 数値 ID はゲート（useTeamAccessGate）が 200 で取得済みのチーム詳細から得る。ここで getTeam を再取得しない。
// 403/404 はゲートが「見つかりません」にするため、本関数はゲートが ok になった後（onGateOk）でだけ呼ばれる。
function resolveTeamNumericId() {
  teamLoading.value = true
  teamLoadFailed.value = false
  const numericId = Number(gateTeam.value?.numericId)
  if (teamNumericId.value === null) {
    if (Number.isInteger(numericId) && numericId > 0) {
      resolvedNumericId.value = numericId
    } else {
      teamLoadFailed.value = true
      notification.error(t('shift.page.teamLoadFailed'))
    }
  }
  teamLoading.value = false
}
// CMP-261125-2114: シフトの管理操作・閲覧の出し分けは useShiftPermission に集約する。
// 管理操作（作成・公開・ポジション管理・ボード等）は、チーム ADMIN または MANAGE_SHIFTS を持つ DEPUTY_ADMIN だけ。
// SYSTEM_ADMIN は特別扱いしない（BE の ShiftManageAccessGate と同じ）。UI の出し分けは認可の代替ではない。
const { canManageShift, isScopeAdmin, isMember, isDeputyWithoutManage, loadPermissions } = useShiftPermission(teamSlug, { autoLoad: false })

const activeTab = ref(0)
watch(
  () => route.query.tab,
  tab => {
    activeTab.value = tab === 'swaps' ? 1 : 0
  },
  { immediate: true },
)
const showCreateDialog = ref(false)
const showRequestDialog = ref(false)
const selectedScheduleId = ref<number | null>(null)
const scheduleList = ref<InstanceType<typeof ShiftScheduleList> | null>(null)

// シフト表作成フォーム
const createForm = ref({
  title: '',
  periodStart: null as Date | null,
  periodEnd: null as Date | null,
})
const creating = ref(false)
const { invalid: periodStartInvalid, listeners: periodStartListeners, reset: resetPeriodStart } =
  useDatePickerManualValidation('yy/mm/dd')
const { invalid: periodEndInvalid, listeners: periodEndListeners, reset: resetPeriodEnd } =
  useDatePickerManualValidation('yy/mm/dd')

watch(showCreateDialog, (visible) => {
  if (visible) return

  if (periodStartInvalid.value) createForm.value.periodStart = null
  if (periodEndInvalid.value) createForm.value.periodEnd = null
  resetPeriodStart()
  resetPeriodEnd()
})

async function createSchedule() {
  if (
    periodStartInvalid.value ||
    periodEndInvalid.value ||
    !createForm.value.title.trim() ||
    !createForm.value.periodStart ||
    !createForm.value.periodEnd ||
    teamNumericId.value === null
  )
    return
  creating.value = true
  try {
    await shiftApi.createSchedule(teamNumericId.value, {
      title: createForm.value.title.trim(),
      startDate: toLocalDateString(createForm.value.periodStart),
      endDate: toLocalDateString(createForm.value.periodEnd),
    })
    notification.success(t('shift.page.createSuccess'))
    showCreateDialog.value = false
    createForm.value = { title: '', periodStart: null, periodEnd: null }
    await scheduleList.value?.refresh()
  } catch {
    notification.error(t('shift.page.createFailed'))
  } finally {
    creating.value = false
  }
}

// 受付終了（status != COLLECTING / requestDeadline 経過）のシフト表では
// ShiftScheduleList 側が select を emit しないため、ここは従来どおりでよい。
function onScheduleSelect(id: number) {
  selectedScheduleId.value = id
  showRequestDialog.value = true
}

/**
 * シフト機能を使えるか（チームの現役メンバー: ADMIN / DEPUTY_ADMIN / MEMBER）の判定（CMP-261010-1814）。
 * 公開チームはチーム詳細が非メンバーにも 200 で取れるため、チーム取得の成否では判定できない。
 * 非メンバー（他チームの管理者・SUPPORTER・GUEST 等）は BE のシフト API が 403 になるので、
 * 本文を描画せず（シフト API を撃たず）共通の「見つかりません」にする。トーストは出さない。
 * 権限の取得自体が 403/404 なら同じく「見つかりません」、それ以外の取得失敗は本文へ進み、
 * BE のガードと各一覧の取得エラー表示に任せる（従来どおり）。
 * SYSTEM_ADMIN は roleName が SYSTEM_ADMIN になり在籍を見分けられないため、非在籍なら一覧の 403 で同じ表示になる。
 */
const accessChecked = ref(false)
const accessDenied = ref(false)

async function checkShiftAccess() {
  const result = await loadPermissions()
  if (!result.ok) {
    if (markIfDenied(result.error)) accessDenied.value = true
  } else if (!isMember.value) {
    accessDenied.value = true
    markDenied()
  }
  accessChecked.value = true
}

onGateOk(() => {
  void checkShiftAccess()
  resolveTeamNumericId()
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
        <!-- ネストされたページ（ボード・変更依頼）が存在する場合はそちらに委譲 -->
        <NuxtPage v-if="$route.params.scheduleId && !accessDenied" />
        <template v-else>
          <!-- 非メンバー・権限なしはシェルが ScopeNotFound に置き換える。本文（シフト API を撃つ一覧）は描画しない -->
          <template v-if="accessDenied" />

          <div v-else-if="teamLoading || !accessChecked" class="flex justify-center py-12">
            <LoadingBounce />
          </div>

          <div v-else-if="teamLoadFailed" class="mx-auto max-w-2xl p-6 text-center">
            <i class="pi pi-exclamation-triangle text-4xl text-surface-400" aria-hidden="true" />
            <p class="mt-4 text-lg font-medium text-surface-700 dark:text-surface-200">
              {{ t('common.scopeShell.load_error_title') }}
            </p>
            <p class="mt-1 text-sm text-surface-500">
              {{ t('common.scopeShell.load_error_body') }}
            </p>
            <Button
              class="mt-4"
              :label="t('common.scopeShell.retry')"
              icon="pi pi-refresh"
              @click="resolveTeamNumericId"
            />
          </div>

          <template v-else-if="teamNumericId !== null">
            <PageHeader :title="t('shift.index.title')" class="mb-4" />

            <!-- 権限の変更を管理者へ告知し、MANAGE_SHIFTS 無しの副管理者には操作できない理由を示す -->
            <ShiftManageNotice v-if="isScopeAdmin" variant="admin" :team-slug="teamSlug" />
            <ShiftManageNotice v-else-if="isDeputyWithoutManage" variant="deputy" />

            <Tabs v-model:value="activeTab">
              <TabList>
                <Tab :value="0">{{ t('shift.page.tabSchedules') }}</Tab>
                <Tab :value="1">{{ t('shift.page.tabSwaps') }}</Tab>
                <!-- ポジション管理は管理操作の権限（ADMIN / MANAGE_SHIFTS 付き DEPUTY）だけ。パネルと同じ条件でタブも出す -->
                <Tab v-if="canManageShift" :value="2">{{ t('shift.page.tabPositions') }}</Tab>
              </TabList>
              <TabPanels>
                <TabPanel :value="0">
                  <ShiftScheduleList
                    ref="scheduleList"
                    :team-id="teamNumericId"
                    :team-slug="teamSlug"
                    :can-manage="canManageShift"
                    :can-manage-board="canManageShift"
                    :can-request-change="isMember"
                    @select="onScheduleSelect"
                    @create="showCreateDialog = true"
                  />
                  <!-- 曜日ごとの既定希望ページへの導線（FE 全体でリンクが無く到達不能だった） -->
                  <div class="mt-4">
                    <Button
                      :label="t('shift.entry.weeklyDefault')"
                      icon="pi pi-calendar-clock"
                      text
                      size="small"
                      @click="navigateTo('/my/shift-availability')"
                    />
                  </div>
                </TabPanel>
                <TabPanel :value="1">
                  <!-- 交代申請APIは数値 teamId を要求する。解決前は骨組みを出して誤リクエストを撃たない -->
                  <ShiftSwapList
                    v-if="teamNumericId !== null"
                    :team-id="teamNumericId"
                    :can-manage="canManageShift"
                  />
                  <div v-else>
                    <Skeleton v-for="i in 3" :key="i" height="3rem" class="mb-2" />
                  </div>
                </TabPanel>
                <TabPanel v-if="canManageShift" :value="2">
                  <ShiftPositionManager :team-id="teamNumericId" />
                </TabPanel>
              </TabPanels>
            </Tabs>

            <!-- シフト表作成ダイアログ -->
            <Dialog
              v-model:visible="showCreateDialog"
              :header="t('shift.page.createDialogTitle')"
              :style="{ width: '420px' }"
              modal
            >
              <div class="flex flex-col gap-4">
                <div>
                  <label class="mb-1 block text-sm font-medium">{{ t('shift.index.formTitle') }}</label>
                  <InputText
                    v-model="createForm.title"
                    class="w-full"
                    :placeholder="t('shift.page.titlePlaceholder')"
                  />
                </div>
                <div class="grid grid-cols-2 gap-3">
                  <div>
                    <label class="mb-1 block text-sm font-medium">{{ t('shift.index.formStart') }}</label>
                    <DatePicker
                      v-model="createForm.periodStart"
                      date-format="yy/mm/dd"
                      class="w-full"
                      show-icon
                      :invalid="periodStartInvalid"
                      v-on="periodStartListeners"
                    />
                    <small v-if="periodStartInvalid" class="mt-1 block text-sm text-red-600" role="alert">{{
                      t('shift.index.formDateInvalid')
                    }}</small>
                  </div>
                  <div>
                    <label class="mb-1 block text-sm font-medium">{{ t('shift.index.formEnd') }}</label>
                    <DatePicker
                      v-model="createForm.periodEnd"
                      date-format="yy/mm/dd"
                      class="w-full"
                      show-icon
                      :invalid="periodEndInvalid"
                      v-on="periodEndListeners"
                    />
                    <small v-if="periodEndInvalid" class="mt-1 block text-sm text-red-600" role="alert">{{
                      t('shift.index.formDateInvalid')
                    }}</small>
                  </div>
                </div>
              </div>
              <template #footer>
                <Button :label="t('common.cancel')" text @click="showCreateDialog = false" />
                <Button :label="t('button.create')" icon="pi pi-check" :loading="creating" @click="createSchedule" />
              </template>
            </Dialog>

            <!-- シフト希望提出ダイアログ -->
            <ShiftRequestForm
              v-if="selectedScheduleId"
              v-model:visible="showRequestDialog"
              :schedule-id="selectedScheduleId"
            />
          </template>
        </template>
      </div>
    </template>
  </div>
</template>
