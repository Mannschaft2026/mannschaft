<script setup lang="ts">
import type { MemberProfile, TeamPage } from '~/types/member-profile'
import type { TeamReturnStayPlan } from '~/composables/returnStayPlan/useReturnStayPlanApi'
import { MEMBER_CALENDAR_COLORS } from '~/utils/memberCalendarColor'
import { classifyLoadError } from '~/utils/loadError'
const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  /** 紹介 API 用の数値スコープ ID。 */
  profileScopeId?: number | null
  canChangeRole: boolean
  canRemove: boolean
  /** 権限グループ割当の入口を操作列に出す。対象スコープの管理画面で親が制御する。 */
  canAssignPermissionGroups?: boolean
  /** メンバー限定（MEMBERS_AND_ABOVE）のチームか。GUEST・SUPPORTER への変更先は出さない（CMP-261124-0159）。 */
  membersOnly?: boolean
}>()

const emit = defineEmits<{
  roleChanged: []
  memberRemoved: []
  /** 「権限グループ」ボタンが押された。ダイアログは親が開く。 */
  assignPermissionGroups: [member: { userId: number, displayName: string, roleName: string, permissionGroups?: { id: number, name: string }[] | null }]
}>()

interface Member {
  userId: number
  displayName: string
  avatarUrl: string | null
  roleName: string
  joinedAt: string
  calendarColor?: string | null
  permissionGroups?: { id: number, name: string }[] | null
}

interface PagedMembers {
  data: Member[]
  meta: { page: number; size: number; total: number; totalPages: number }
}

const api = useApi()
const notification = useNotification()
const { formatDate } = useDatetime()
const { t } = useI18n()
const members = ref<Member[]>([])
const profileApi = useMemberProfileApi()
const profileByUser = ref(new Map<number, MemberProfile>())
const profileLoadError = ref(false)
const profileDetail = ref<MemberProfile | null>(null)
const profileDetailVisible = ref(false)
let profileSequence = 0
let profileDetailSequence = 0
let profileFocus: HTMLElement | null = null
function isMainPage(page: TeamPage, scopeId: number): boolean {
  return page.pageType === 'MAIN' && page.status === 'PUBLISHED'
    && (props.scopeType === 'team'
      ? page.teamId === scopeId && page.organizationId === null
      : page.organizationId === scopeId && page.teamId === null)
}
async function loadProfiles() {
  const sequence = ++profileSequence
  const scopeId = props.profileScopeId
  profileByUser.value = new Map()
  profileLoadError.value = false
  if (scopeId == null) return
  try {
    const query = props.scopeType === 'team' ? { teamId: scopeId } : { organizationId: scopeId }
    let pageIndex = 0
    let pageCount = 1
    let main: TeamPage | undefined
    while (!main && pageIndex < pageCount) {
      const result = await profileApi.listPages({ ...query, page: pageIndex, size: 100 })
      main = result.data.find(page => isMainPage(page, scopeId))
      pageCount = result.meta.totalPages
      pageIndex++
    }
    if (!main) return
    const page = await profileApi.getPage(main.id)
    if (!isMainPage(page, scopeId)) return
    const found = new Map<number, MemberProfile>()
    pageIndex = 0
    pageCount = 1
    while (pageIndex < pageCount) {
      const result = await profileApi.listMembers(page.id, pageIndex, 100)
      for (const profile of result.data) {
        if (profile.teamPageId === page.id && profile.isVisible === true && profile.userId != null) found.set(profile.userId, profile)
      }
      pageCount = result.meta.totalPages
      pageIndex++
    }
    if (sequence === profileSequence) profileByUser.value = found
  } catch (error) {
    if (sequence === profileSequence) profileLoadError.value = classifyLoadError(error) !== 'forbidden'
  }
}
async function openProfile(userId: number) {
  const item = profileByUser.value.get(userId)
  const scopeId = props.profileScopeId
  if (!item || scopeId == null) return
  const sequence = profileSequence
  const detailSequence = ++profileDetailSequence
  const focus = document.activeElement instanceof HTMLElement ? document.activeElement : null
  try {
    const page = await profileApi.getPage(item.teamPageId)
    if (sequence !== profileSequence || detailSequence !== profileDetailSequence || !isMainPage(page, scopeId)) return
    const profile = await profileApi.getMember(item.id)
    if (sequence !== profileSequence || detailSequence !== profileDetailSequence || profile.teamPageId !== page.id || profile.userId !== userId || profile.isVisible !== true) return
    profileFocus = focus
    profileDetail.value = profile
    profileDetailVisible.value = true
  } catch (error) {
    if (sequence === profileSequence && detailSequence === profileDetailSequence) {
      profileLoadError.value = classifyLoadError(error) !== 'forbidden'
      profileByUser.value.delete(userId)
    }
  }
}
function setProfileDetailVisible(value: boolean) {
  if (!value) profileDetailSequence++
  profileDetailVisible.value = value
}
function restoreProfileFocus() { profileFocus?.focus({ preventScroll: true }) }

const totalRecords = ref(0)
const loading = ref(false)
const removingMemberId = ref<number | null>(null)
const page = ref(0)
const rows = ref(20)
const returnStayApi = useReturnStayPlanTeamApi()
const returnStayPlans = ref<Map<number, TeamReturnStayPlan[]>>(new Map())
const returnStayLoadError = ref(false)
const returnStayLoading = ref(false)
const selectedReturnStayPlan = ref<TeamReturnStayPlan | null>(null)
const returnStayDetailVisible = ref(false)
const returnStayDetailFocus = ref<HTMLButtonElement | null>(null)
let returnStayRequestSequence = 0
let memberRequestSequence = 0
let memberController: AbortController | null = null
function openReturnStayDetail(plan: TeamReturnStayPlan) {
  selectedReturnStayPlan.value = plan
  returnStayDetailVisible.value = true
}

async function focusReturnStayDetail() {
  await nextTick()
  returnStayDetailFocus.value?.focus()
}

function returnStayLocation(plan: TeamReturnStayPlan): string {
  return plan.location.regionName ?? plan.location.prefectureCode ?? plan.location.countryCode
}
async function loadReturnStayPlans() {
  const sequence = ++returnStayRequestSequence
  if (props.scopeType !== 'team' || members.value.length === 0) { returnStayPlans.value = new Map(); returnStayLoadError.value = false; returnStayLoading.value = false; return }
  returnStayLoadError.value = false
  returnStayLoading.value = true
  try {
    const items = await returnStayApi.fetchForMembers(props.scopeId, members.value.map((member) => member.userId))
    if (sequence === returnStayRequestSequence && items) returnStayPlans.value = new Map(items.map((item) => [item.memberId, item.plans]))
  } catch {
    if (sequence === returnStayRequestSequence) { returnStayLoadError.value = true; returnStayPlans.value = new Map() }
  }
  finally { if (sequence === returnStayRequestSequence) returnStayLoading.value = false }
}

async function loadMembers() {
  const sequence = ++memberRequestSequence
  memberController?.abort()
  memberController = new AbortController()
  loading.value = true
  try {
    const base = props.scopeType === 'team' ? 'teams' : 'organizations'
    const response = await api<PagedMembers>(
      `/api/v1/${base}/${props.scopeId}/members?page=${page.value}&size=${rows.value}`,
      { signal: memberController.signal },
    )
    if (sequence !== memberRequestSequence) return
    members.value = response.data
    totalRecords.value = response.meta.total
    await loadReturnStayPlans()
  }
  catch {
    if (sequence !== memberRequestSequence || memberController?.signal.aborted) return
    members.value = []
  }
  finally {
    if (sequence === memberRequestSequence) loading.value = false
  }
}

// 変更先のロール（BE の roles 初期データの ID。招待のロール選択と同じ値）。ADMIN への昇格・SYSTEM_ADMIN は含めない（オーナー委譲の別経路）。
const ROLE_CHOICES = [
  { name: 'DEPUTY_ADMIN', id: 3 },
  { name: 'MEMBER', id: 4 },
  { name: 'SUPPORTER', id: 5 },
  { name: 'GUEST', id: 6 },
] as const
const FIXED_ROLE_NAMES = ['ADMIN', 'SYSTEM_ADMIN']
/** メンバー限定のチームでは SUPPORTER・GUEST を候補から外す（BE は 403 TEAM_073 で拒否する）。 */
const roleChoices = computed(() => ROLE_CHOICES
  .filter(choice => !(props.membersOnly && (choice.name === 'SUPPORTER' || choice.name === 'GUEST')))
  .map(choice => ({ value: choice.id, label: t(`role.${choice.name}`) })))
function currentRoleId(roleName: string): number | null {
  return ROLE_CHOICES.find(choice => choice.name === roleName)?.id ?? null
}

async function onChangeRole(userId: number, roleId: number) {
  try {
    const base = props.scopeType === 'team' ? 'teams' : 'organizations'
    await api(`/api/v1/${base}/${props.scopeId}/members/${userId}/role`, {
      method: 'PATCH',
      body: { roleId },
    })
    notification.success('ロールを変更しました')
    await loadMembers()
    emit('roleChanged')
  }
  catch (error) {
    // TEAM_073（メンバー限定のチームに GUEST・SUPPORTER は付与できない）は BE の文言を出し、表は変えない。
    const apiError = (error as { data?: { error?: { code?: string, message?: string } } } | null)?.data?.error
    notification.error(apiError?.code === 'TEAM_073' && apiError.message ? apiError.message : 'ロール変更に失敗しました')
  }
}

async function onRemoveMember(userId: number, displayName: string) {
  if (removingMemberId.value !== null) return
  if (!confirm(`${displayName} をメンバーから除外しますか？`)) return
  removingMemberId.value = userId
  try {
    const base = props.scopeType === 'team' ? 'teams' : 'organizations'
    await api(`/api/v1/${base}/${props.scopeId}/members/${userId}`, { method: 'DELETE' })
    notification.success('メンバーを除外しました')
    await loadMembers()
    emit('memberRemoved')
  }
  catch {
    notification.error('メンバー除外に失敗しました')
  }
  finally {
    removingMemberId.value = null
  }
}

async function onChangeCalendarColor(userId: number, calendarColor: string) {
  try {
    const base = props.scopeType === 'team' ? 'teams' : 'organizations'
    await api(`/api/v1/${base}/${props.scopeId}/members/${userId}/calendar-color`, {
      method: 'PATCH',
      body: { calendarColor },
    })
    notification.success(t('schedule.memberColor.updated'))
    await loadMembers()
  }
  catch {
    notification.error(t('schedule.memberColor.updateFailed'))
  }
}

async function onResetCalendarColor(userId: number) {
  try {
    const base = props.scopeType === 'team' ? 'teams' : 'organizations'
    await api(`/api/v1/${base}/${props.scopeId}/members/${userId}/calendar-color`, { method: 'DELETE' })
    notification.success(t('schedule.memberColor.resetDone'))
    await loadMembers()
  }
  catch {
    notification.error(t('schedule.memberColor.updateFailed'))
  }
}

function onPage(event: { page: number; rows: number }) {
  page.value = event.page
  rows.value = event.rows
  loadMembers()
}

function formatMemberDate(dateStr: string): string {
  return formatDate(dateStr)
}

onMounted(() => { loadMembers(); loadProfiles() })
watch(() => [props.scopeType, props.scopeId, props.profileScopeId], () => { setProfileDetailVisible(false); profileDetail.value = null; loadProfiles() })
watch(
  () => [props.scopeType, props.scopeId],
  () => loadMembers(),
)
onBeforeUnmount(() => { memberController?.abort(); profileSequence++; profileDetailSequence++ })

defineExpose({ refresh: loadMembers, changeRole: onChangeRole })
</script>

<template>
  <DataTable
    :value="members"
    :loading="loading"
    lazy
    paginator
    :rows="rows"
    :total-records="totalRecords"
    :rows-per-page-options="[10, 20, 50]"
    data-key="userId"
    @page="onPage"
  >
    <Column header="メンバー" field="displayName">
      <template #body="{ data }">
        <div class="flex items-center gap-3">
          <Avatar
            class="shrink-0"
            :image="data.avatarUrl"
            :label="data.avatarUrl ? undefined : data.displayName?.charAt(0)"
            shape="circle"
            size="normal"
          />
          <div class="flex min-w-28 flex-col items-start sm:min-w-0 sm:flex-row sm:items-center sm:gap-3">
            <span class="break-words font-medium">{{ data.displayName }}</span>
            <Button v-if="profileByUser.has(data.userId)" :data-testid="`member-profile-open-${data.userId}`" :label="t('memberProfile.detail.open')" text size="small" @click="openProfile(data.userId)" />
          </div>
        </div>
      </template>
    </Column>
    <Column header="ロール" field="roleName" style="width: 160px">
      <template #body="{ data }">
        <div class="flex flex-col gap-1">
          <RoleBadge :role="data.roleName" />
          <Select
            v-if="canChangeRole && !FIXED_ROLE_NAMES.includes(data.roleName)"
            :model-value="currentRoleId(data.roleName)"
            :options="roleChoices"
            option-label="label"
            option-value="value"
            size="small"
            class="w-full"
            :aria-label="t('inviteToken.role')"
            :data-testid="`member-role-select-${data.userId}`"
            @update:model-value="(roleId: number | null) => roleId !== null && roleId !== currentRoleId(data.roleName) && onChangeRole(data.userId, roleId)"
          />
        </div>
      </template>
    </Column>
    <Column :header="t('schedule.memberColor.column')" style="width: 170px">
      <template #body="{ data }">
        <div class="flex items-center gap-2">
          <span
            class="h-4 w-4 shrink-0 rounded-full ring-1 ring-surface-300 dark:ring-surface-600"
            :style="{ backgroundColor: data.calendarColor ?? '#64748b' }"
            :aria-label="t('schedule.memberColor.colorLabel', { name: data.displayName })"
          />
          <Select
            v-if="canChangeRole"
            :model-value="data.calendarColor ?? null"
            :options="MEMBER_CALENDAR_COLORS"
            :placeholder="t('schedule.memberColor.auto')"
            class="min-w-0 flex-1"
            @update:model-value="(color) => color && onChangeCalendarColor(data.userId, color)"
          >
            <template #option="{ option }">
              <span class="flex items-center gap-2"><span class="h-3 w-3 rounded-full" :style="{ backgroundColor: option }" />{{ option }}</span>
            </template>
          </Select>
          <Button
            v-if="canChangeRole && data.calendarColor"
            :aria-label="t('schedule.memberColor.reset')"
            icon="pi pi-replay"
            text
            rounded
            size="small"
            @click="onResetCalendarColor(data.userId)"
          />
        </div>
      </template>
    </Column>
    <Column header="参加日" field="joinedAt" style="width: 120px">
      <template #body="{ data }">
        {{ formatMemberDate(data.joinedAt) }}
      </template>
    </Column>
    <Column v-if="scopeType === 'team'" :header="$t('returnStayPlan.memberPill.title')" style="min-width: 180px">
      <template #body="{ data }">
        <div v-if="returnStayLoading" class="text-xs text-surface-400">{{ $t('button.loading') }}</div>
        <div v-else-if="returnStayLoadError" class="flex items-center gap-1 text-xs text-surface-400">
          <span>{{ $t('returnStayPlan.memberPill.unavailable') }}</span>
          <Button text size="small" :label="$t('loadErrorState.retry')" @click="loadReturnStayPlans" />
        </div>
        <div v-else class="flex flex-wrap gap-1">
          <button v-for="plan in returnStayPlans.get(data.userId) ?? []" :key="plan.id" type="button" class="rounded focus:outline-none focus:ring-2 focus:ring-primary" :aria-label="$t('returnStayPlan.memberPill.title')" @click="openReturnStayDetail(plan)">
            <Tag :severity="plan.status === 'ACTIVE' ? 'success' : 'info'" :value="plan.status === 'ACTIVE' ? $t(`returnStayPlan.status.${plan.planType}`) : `${plan.startDate}–${plan.endDate}`" />
          </button>
        </div>
      </template>
    </Column>
    <Column v-if="canChangeRole || canRemove || canAssignPermissionGroups" header="操作" style="width: 140px">
      <template #body="{ data }">
        <div class="flex gap-1">
          <Button
            v-if="canAssignPermissionGroups"
            icon="pi pi-shield"
            text
            rounded
            size="small"
            :aria-label="t('teamAffiliations.member_menu.permission_groups_aria', { name: data.displayName })"
            :title="t('teamAffiliations.member_menu.permission_groups')"
            :data-testid="`member-permission-groups-${data.userId}`"
            @click="emit('assignPermissionGroups', { userId: data.userId, displayName: data.displayName, roleName: data.roleName, permissionGroups: data.permissionGroups })"
          />
          <Button
            v-if="canRemove"
            icon="pi pi-trash"
            severity="danger"
            text
            rounded
            size="small"
            :aria-label="`${data.displayName}をメンバーから除外`"
            :data-testid="`member-remove-${data.userId}`"
            :disabled="removingMemberId !== null"
            :loading="removingMemberId === data.userId"
            @click="onRemoveMember(data.userId, data.displayName)"
          />
        </div>
      </template>
    </Column>
    <template #empty>
      <div class="p-4 text-center text-surface-500">
        メンバーはまだいません
      </div>
    </template>
  </DataTable>
  <div v-if="profileLoadError" data-testid="member-profile-load-error" class="flex items-center gap-2 text-sm text-surface-500">
    <span>{{ t('memberProfile.loadFailed') }}</span>
    <Button :label="t('memberProfile.detail.retry')" text size="small" @click="loadProfiles" />
  </div>
  <MemberProfileDetailDialog :visible="profileDetailVisible" :profile="profileDetail" @update:visible="setProfileDetailVisible" @hide="restoreProfileFocus" />
  <Dialog v-model:visible="returnStayDetailVisible" modal closable close-on-escape dismissable-mask class="return-stay-detail-dialog" :header="$t('returnStayPlan.dialog.title')" :style="{ width: 'min(34rem, calc(100vw - 2rem))' }" :breakpoints="{ '640px': '100vw' }" @show="focusReturnStayDetail">
    <dl v-if="selectedReturnStayPlan" class="grid gap-3">
      <div><dt class="text-sm text-surface-500">{{ $t('returnStayPlan.form.type') }}</dt><dd class="font-medium">{{ $t(`returnStayPlan.planType.${selectedReturnStayPlan.planType}`) }}</dd></div>
      <div><dt class="text-sm text-surface-500">{{ $t('returnStayPlan.form.prefecture') }}</dt><dd class="font-medium">{{ returnStayLocation(selectedReturnStayPlan) }}</dd></div>
      <div><dt class="text-sm text-surface-500">{{ $t('returnStayPlan.form.start') }}–{{ $t('returnStayPlan.form.end') }}</dt><dd class="font-medium">{{ selectedReturnStayPlan.startDate }}–{{ selectedReturnStayPlan.endDate }}</dd></div>
      <button ref="returnStayDetailFocus" type="button" class="justify-self-end rounded px-3 py-2 text-sm focus:outline-none focus:ring-2 focus:ring-primary" @click="returnStayDetailVisible = false">{{ $t('returnStayPlan.dialog.close') }}</button>
    </dl>
  </Dialog>
</template>

<style scoped>
@media (max-width: 640px) {
  :global(.return-stay-detail-dialog) {
    width: 100vw !important;
    height: 100vh !important;
    max-height: none !important;
    margin: 0 !important;
  }
}
</style>
