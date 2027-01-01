<script setup lang="ts">
import dayjs from 'dayjs'
import type {
  CommitteeDetail,
  CommitteeDetailView,
  CommitteeMember,
  CommitteeInvitation,
  CommitteeRole,
} from '~/types/committee'
import { getLoadErrorHttpStatus, isScopeNotFound } from '~/utils/loadError'

definePageMeta({ middleware: 'auth' })

const { t } = useI18n()
const route = useRoute()
const committeeId = Number(route.params.id)
const committeeApi = useCommitteeApi()
const invitationApi = useCommitteeInvitationApi()
const notification = useNotification()
const { handleApiError } = useErrorHandler()
const { userTimezone } = useDatetime()

/**
 * 詳細 API の応答。現役委員・組織管理者には全項目、それ以外の組織メンバーには縮小表示
 * （名前と開示を選んだ項目だけ。隠した項目はキーごと無い）が返る。`viewLevel` で見分ける。
 */
const committee = ref<CommitteeDetailView | null>(null)
/** 全項目表示のときだけ値が入る（縮小表示では null）。委員向けの操作・導線はこちらを根拠にする。 */
const fullView = computed<CommitteeDetail | null>(() => {
  const view = committee.value
  return view && view.viewLevel !== 'LIMITED' ? view : null
})
const members = ref<CommitteeMember[]>([])
const invitations = ref<CommitteeInvitation[]>([])
const loading = ref(true)
/** 取得失敗は「委員会なし」ではない。何も描画しない空白へフォールバックせずエラー状態を出す。 */
const loadFailed = ref(false)
/** 詳細取得の失敗内容（表示の出し分けに使う）。 */
const loadError = shallowRef<unknown>(undefined)
/** 403/404 は同じ表示にする（BE は不可視と不在を区別しない。存在や権限の有無を示唆しない）。 */
const loadErrorKind = computed(() => (isScopeNotFound(loadError.value) ? 'notFoundOrForbidden' as const : undefined))
/** メンバー一覧だけの取得失敗（詳細は表示を維持する）。 */
const membersLoadFailed = ref(false)
/** メンバー一覧取得の失敗内容（共通エラー表示に渡し、種別に応じて文言と再試行ボタンの有無が決まる）。 */
const membersError = ref<unknown>(undefined)
const transitioning = ref(false)
const showInviteDialog = ref(false)
const inviting = ref(false)

// 招集フォーム
const inviteForm = ref({
  inviteeUserIds: '',
  proposedRole: 'MEMBER' as CommitteeRole,
})

/** 現役委員としてのロール（縮小表示・委員でない管理者では null）。 */
const myRole = computed<CommitteeRole | null>(() => fullView.value?.myRole ?? null)
const isChair = computed(() => myRole.value === 'CHAIR')
const isChairOrVice = computed(() => myRole.value === 'CHAIR' || myRole.value === 'VICE_CHAIR')

// 編集ダイアログ（委員長・副委員長）
const showEditDialog = ref(false)
const saving = ref(false)
const editForm = ref({
  name: '',
  description: '',
  visibilityToOrg: 'NAME_ONLY' as CommitteeDetail['visibilityToOrg'],
  discloseStatus: false,
  disclosePeriod: false,
  disclosePurposeTag: false,
  discloseDescription: false,
})
/**
 * 活動期間の表示。片方の日付だけのときはその日付だけを出す（「〜 —」のような欠けた区切りを出さない）。
 * 両方あるときの区切りはロケールのキー（committee.field.period_separator）。
 */
const periodText = computed(() => {
  const start = committee.value?.startDate ? formatDate(committee.value.startDate) : ''
  const end = committee.value?.endDate ? formatDate(committee.value.endDate) : ''
  if (start && end) return `${start} ${t('committee.field.period_separator')} ${end}`
  return start || end
})
const canSaveEdit = computed(() => !!editForm.value.name.trim() && !saving.value)

function statusSeverity(status: CommitteeDetail['status']): string {
  switch (status) {
    case 'ACTIVE': return 'success'
    case 'CLOSED': return 'warning'
    case 'ARCHIVED': return 'danger'
    case 'CANCELLED_DRAFT': return 'danger'
    default: return 'secondary'
  }
}

/** 古い応答による上書き防止用の世代番号（最新の呼び出しの応答だけを反映する）。 */
let membersSeq = 0
let dataSeq = 0

function isForbidden(err: unknown): boolean {
  const e = err as { statusCode?: number; status?: number } | null
  return e?.statusCode === 403 || e?.status === 403
}

/**
 * 詳細が取得できないときは、旧詳細・メンバー・招待を消して画面全体をエラー表示にする。
 * 403/404 は画面の案内で足りるのでトーストを出さない。
 */
function failDetail(err: unknown) {
  if (!isScopeNotFound(err)) handleApiError(err, 'loadCommittee')
  committee.value = null
  members.value = []
  invitations.value = []
  membersLoadFailed.value = false
  membersError.value = undefined
  loadError.value = err
  loadFailed.value = true
  loading.value = false
}

/**
 * 現役所属（myRole あり）の利用者だけがメンバー一覧を取得できる。失敗は詳細全体に波及させない。
 * 403/404 は途中退会・役職変更で所属が変わった可能性があるため、詳細を取り直して myRole を再判定する
 * （null になればメンバー節ごと閉じる。再試行しても変わらないため再試行ボタンは出さない）。
 * 取り直し自体が失敗したら画面全体のエラー表示にし、そこから再試行できるようにする。
 */
async function loadMembers() {
  const seq = ++membersSeq
  membersLoadFailed.value = false
  membersError.value = undefined
  try {
    const membersRes = await committeeApi.listMembers(committeeId)
    if (seq !== membersSeq) return
    members.value = membersRes.data
  } catch (err) {
    if (seq !== membersSeq) return
    // 0件表示に偽装せず、メンバー節専用のエラー状態にする
    members.value = []
    membersLoadFailed.value = true
    membersError.value = err
    if (isForbidden(err) || getLoadErrorHttpStatus(err) === 404) {
      try {
        const committeeRes = await committeeApi.getCommittee(committeeId)
        if (seq !== membersSeq) return
        committee.value = committeeRes.data
        if (!myRole.value) {
          membersLoadFailed.value = false
          membersError.value = undefined
          return
        }
      } catch (refreshErr) {
        if (seq !== membersSeq) return
        failDetail(refreshErr)
        return
      }
    }
    handleApiError(err, 'loadCommitteeMembers')
  }
}

async function loadData() {
  const seq = ++dataSeq
  membersSeq++
  loading.value = true
  loadFailed.value = false
  membersLoadFailed.value = false
  membersError.value = undefined
  try {
    // 詳細を先に取得する。メンバー一覧は所属者限定のため、所属判定（myRole）後にだけ呼ぶ
    const committeeRes = await committeeApi.getCommittee(committeeId)
    if (seq !== dataSeq) return
    committee.value = committeeRes.data
  } catch (err) {
    if (seq !== dataSeq) return
    failDetail(err)
    return
  }

  try {
    if (myRole.value) {
      await loadMembers()
      if (seq !== dataSeq) return
      if (isChairOrVice.value) {
        try {
          const invRes = await invitationApi.listInvitations(committeeId)
          if (seq !== dataSeq) return
          invitations.value = invRes.data
        } catch {
          invitations.value = []
        }
      }
    } else {
      membersSeq++
      members.value = []
      invitations.value = []
    }
  } finally {
    if (seq === dataSeq) loading.value = false
  }
}

async function onTransitionStatus(to: string) {
  transitioning.value = true
  try {
    const res = await committeeApi.transitionStatus(committeeId, to)
    committee.value = res.data
    notification.success(t('committee.label'))
  } catch (err) {
    handleApiError(err, 'transitionStatus')
  } finally {
    transitioning.value = false
  }
}

function openEditDialog() {
  const current = fullView.value
  if (!current) return
  editForm.value = {
    name: current.name,
    description: current.description ?? '',
    visibilityToOrg: current.visibilityToOrg,
    discloseStatus: current.discloseStatus,
    disclosePeriod: current.disclosePeriod,
    disclosePurposeTag: current.disclosePurposeTag,
    discloseDescription: current.discloseDescription,
  }
  showEditDialog.value = true
}

async function onSaveEdit() {
  if (!canSaveEdit.value) return
  saving.value = true
  try {
    const res = await committeeApi.updateCommittee(committeeId, {
      name: editForm.value.name.trim(),
      description: editForm.value.description,
      visibilityToOrg: editForm.value.visibilityToOrg,
      discloseStatus: editForm.value.discloseStatus,
      disclosePeriod: editForm.value.disclosePeriod,
      disclosePurposeTag: editForm.value.disclosePurposeTag,
      discloseDescription: editForm.value.discloseDescription,
    })
    committee.value = res.data
    showEditDialog.value = false
    notification.success(t('committee.label'), t('committee.detail.edit_saved'))
  } catch (err) {
    handleApiError(err, 'updateCommittee')
  } finally {
    saving.value = false
  }
}

async function onRemoveMember(userId: number, displayName: string) {
  if (!confirm(t('committee.detail.remove_member_confirm', { name: displayName }))) return
  try {
    await committeeApi.removeMember(committeeId, userId)
    notification.success(t('committee.detail.remove_member'))
    await loadData()
  } catch (err) {
    handleApiError(err, 'removeMember')
  }
}

async function onLeave() {
  if (!confirm(t('committee.detail.leave_confirm'))) return
  try {
    await committeeApi.leaveCommittee(committeeId)
    notification.success(t('committee.detail.leave'))
    navigateTo('/dashboard')
  } catch (err) {
    handleApiError(err, 'leaveCommittee')
  }
}

async function onSendInvitations() {
  const userIds = inviteForm.value.inviteeUserIds
    .split(',')
    .map((s) => Number(s.trim()))
    .filter((n) => !isNaN(n) && n > 0)

  if (userIds.length === 0) return
  inviting.value = true
  try {
    await invitationApi.sendInvitations(committeeId, {
      inviteeUserIds: userIds,
      proposedRole: inviteForm.value.proposedRole,
    })
    notification.success(t('committee.invitation.send'))
    showInviteDialog.value = false
    inviteForm.value = { inviteeUserIds: '', proposedRole: 'MEMBER' }
    await loadData()
  } catch (err) {
    handleApiError(err, 'sendInvitations')
  } finally {
    inviting.value = false
  }
}

/** 招集された人の表示名。親組織に在籍しない宛先は API が名前を返さない（null）ので、ID を添えた文言で代える。 */
function inviteeLabel(inv: CommitteeInvitation): string {
  return inv.inviteeDisplayName ?? t('committee.invitation.invitee_unavailable', { id: inv.inviteeUserId })
}

async function onCancelInvitation(invitationId: number) {
  try {
    await invitationApi.cancelInvitation(invitationId)
    notification.success(t('committee.invitation.cancel'))
    await loadData()
  } catch (err) {
    handleApiError(err, 'cancelInvitation')
  }
}

function formatDate(dateStr: string | null): string {
  if (!dateStr) return '—'
  return dayjs(dateStr).tz(userTimezone.value).format('YYYY/MM/DD')
}

onMounted(async () => {
  await loadData()
})
</script>

<template>
  <PageLoading v-if="loading" />
  <DashboardErrorState
    v-else-if="loadFailed"
    testid="committee-detail-error-state"
    :error="loadError"
    :kind="loadErrorKind"
    class="m-4"
    @retry="loadData"
  />
  <div v-else-if="committee">
    <!-- 狭い画面では見出し・状態・ボタンを折り返す（英語などの長い文言で横にはみ出さない） -->
    <div class="mb-4 flex flex-wrap items-center justify-between gap-3">
      <div class="flex min-w-0 flex-wrap items-center gap-3">
        <PageHeader :title="committee.name" />
        <!-- 状態は値があるときだけ出す（縮小表示で開示されていなければ欄ごと出さない） -->
        <Tag
          v-if="committee.status"
          :value="$t(`committee.status.${committee.status}`)"
          :severity="statusSeverity(committee.status)"
          data-testid="committee-detail-status"
        />
      </div>
      <div class="flex min-w-0 flex-wrap items-center gap-2">
        <Button
          v-if="isChairOrVice"
          :label="$t('committee.detail.edit')"
          icon="pi pi-pencil"
          severity="secondary"
          data-testid="committee-edit-open"
          @click="openEditDialog"
        />
        <!-- ステータス遷移ボタン（CHAIR/VICE_CHAIR） -->
        <template v-if="isChairOrVice && fullView">
          <Button
            v-if="fullView.status === 'DRAFT'"
            :label="$t('committee.detail.activate')"
            icon="pi pi-play"
            severity="success"
            :loading="transitioning"
            @click="onTransitionStatus('ACTIVE')"
          />
          <Button
            v-if="fullView.status === 'ACTIVE'"
            :label="$t('committee.detail.close')"
            icon="pi pi-stop"
            severity="warning"
            :loading="transitioning"
            @click="onTransitionStatus('CLOSED')"
          />
          <Button
            v-if="fullView.status === 'CLOSED'"
            :label="$t('committee.detail.archive')"
            icon="pi pi-inbox"
            severity="secondary"
            :loading="transitioning"
            @click="onTransitionStatus('ARCHIVED')"
          />
        </template>
      </div>
    </div>

    <div class="grid grid-cols-1 gap-6 lg:grid-cols-3">
      <!-- 基本情報 -->
      <div class="lg:col-span-2 flex flex-col gap-6">
        <SectionCard>
          <div class="space-y-3">
            <div
              v-if="committee.description"
              class="text-gray-700"
              data-testid="committee-detail-description"
            >
              {{ committee.description }}
            </div>
            <div class="grid grid-cols-2 gap-3 text-sm">
              <div v-if="committee.startDate || committee.endDate" data-testid="committee-detail-period">
                <span class="text-gray-500">{{ $t('committee.field.period') }}:</span>
                <span class="ml-2">{{ periodText }}</span>
              </div>
              <div v-if="committee.purposeTag" data-testid="committee-detail-purpose-tag">
                <span class="text-gray-500">{{ $t('committee.field.purpose_tag') }}:</span>
                <span class="ml-2">{{ committee.purposeTag }}</span>
              </div>
            </div>
            <!-- 伝達履歴は委員向けの導線。委員でない人（縮小表示・委員でない管理者）には出さない -->
            <div v-if="myRole" class="pt-2">
              <NuxtLink
                :to="`/committees/${committee.id}/distributions`"
                class="text-sm text-blue-600 hover:underline"
                data-testid="committee-detail-distributions-link"
              >
                <i class="pi pi-list mr-1" />{{ $t('committee.detail.distributions') }}
              </NuxtLink>
            </div>
          </div>
        </SectionCard>

        <!-- 招集中一覧（CHAIR/VICE_CHAIR のみ） -->
        <SectionCard v-if="isChairOrVice && invitations.length > 0">
          <template #header>
            <h3 class="font-semibold text-gray-800">
              {{ $t('committee.invitation.send') }}
            </h3>
          </template>
          <div class="divide-y">
            <div
              v-for="inv in invitations"
              :key="inv.id"
              class="flex flex-wrap items-center justify-between gap-2 py-2"
              data-testid="committee-invitation-row"
            >
              <div class="flex min-w-0 flex-wrap items-center gap-1">
                <span
                  class="mr-1 min-w-0 font-medium [overflow-wrap:anywhere]"
                  data-testid="committee-invitation-name"
                >{{ inviteeLabel(inv) }}</span>
                <Tag
                  :value="$t(`committee.role.${inv.proposedRole}`)"
                  severity="info"
                  class="text-xs"
                />
                <Tag
                  :value="$t(`committee.invitation.status.${inv.invitationStatus}`)"
                  severity="secondary"
                  class="text-xs"
                  data-testid="committee-invitation-status"
                />
              </div>
              <!-- 取り下げは委員長だけに出す（副委員長が他人の招集を取り下げると API が 403 を返す） -->
              <Button
                v-if="isChair && inv.invitationStatus === 'PENDING'"
                :label="$t('committee.invitation.cancel')"
                size="small"
                severity="secondary"
                data-testid="committee-invitation-cancel"
                @click="onCancelInvitation(inv.id)"
              />
            </div>
          </div>
        </SectionCard>
      </div>

      <!-- メンバー一覧（委員会の現役所属者のみ。非所属は節ごと出さない） -->
      <div v-if="myRole">
        <SectionCard data-testid="committee-detail-members">
          <template #header>
            <div class="flex items-center justify-between">
              <h3 class="font-semibold text-gray-800">
                {{
                  membersLoadFailed
                    ? $t('committee.detail.members')
                    : $t('committee.detail.members_with_count', { count: members.length })
                }}
              </h3>
              <Button
                v-if="isChair"
                :label="$t('committee.detail.invite')"
                icon="pi pi-user-plus"
                size="small"
                @click="showInviteDialog = true"
              />
            </div>
          </template>
          <DashboardErrorState
            v-if="membersLoadFailed"
            testid="committee-detail-members-error"
            :error="membersError"
            :message="$t('committee.detail.members_load_failed')"
            @retry="loadMembers"
          />
          <div v-else class="divide-y">
            <div
              v-for="member in members"
              :key="member.userId"
              class="flex items-center justify-between py-2"
            >
              <div class="flex items-center gap-2">
                <Avatar
                  :image="member.avatarUrl ?? undefined"
                  :label="member.avatarUrl ? undefined : member.displayName.charAt(0)"
                  shape="circle"
                  size="small"
                />
                <div>
                  <div class="text-sm font-medium">{{ member.displayName }}</div>
                  <div class="text-xs text-gray-500">{{ $t(`committee.role.${member.role}`) }}</div>
                </div>
              </div>
              <Button
                v-if="isChair && member.role !== 'CHAIR'"
                icon="pi pi-times"
                size="small"
                severity="secondary"
                text
                @click="onRemoveMember(member.userId, member.displayName)"
              />
            </div>
          </div>
          <div v-if="myRole && myRole !== 'CHAIR'" class="mt-4 border-t pt-3">
            <Button
              :label="$t('committee.detail.leave')"
              icon="pi pi-sign-out"
              severity="danger"
              text
              size="small"
              class="w-full"
              @click="onLeave"
            />
          </div>
        </SectionCard>
      </div>
    </div>

    <!-- 招集ダイアログ -->
    <Dialog
      v-model:visible="showInviteDialog"
      :header="$t('committee.detail.invite')"
      modal
      :style="{ width: '440px' }"
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium text-gray-700">
            {{ $t('committee.invitation.invitee_ids') }}
          </label>
          <InputText
            v-model="inviteForm.inviteeUserIds"
            class="w-full"
            placeholder="1, 2, 3"
          />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium text-gray-700">
            {{ $t('committee.invitation.proposed_role') }}
          </label>
          <Select
            v-model="inviteForm.proposedRole"
            :options="[
              { label: $t('committee.role.VICE_CHAIR'), value: 'VICE_CHAIR' },
              { label: $t('committee.role.SECRETARY'), value: 'SECRETARY' },
              { label: $t('committee.role.MEMBER'), value: 'MEMBER' },
            ]"
            option-label="label"
            option-value="value"
            class="w-full"
          />
        </div>
      </div>
      <template #footer>
        <Button
          :label="$t('button.cancel')"
          severity="secondary"
          @click="showInviteDialog = false"
        />
        <Button
          :label="$t('committee.invitation.send')"
          icon="pi pi-send"
          :loading="inviting"
          @click="onSendInvitations"
        />
      </template>
    </Dialog>

    <!-- 編集ダイアログ（CHAIR/VICE_CHAIR） -->
    <Dialog
      v-model:visible="showEditDialog"
      :header="$t('committee.detail.edit')"
      modal
      :closable="!saving"
      :close-on-escape="!saving"
      :style="{ width: '480px' }"
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium text-gray-700">
            {{ $t('committee.field.name') }}<span class="ml-1 text-red-500">*</span>
          </label>
          <InputText v-model="editForm.name" class="w-full" data-testid="committee-edit-name" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium text-gray-700">
            {{ $t('committee.field.description') }}
          </label>
          <Textarea v-model="editForm.description" class="w-full" rows="3" auto-resize />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium text-gray-700">
            {{ $t('committee.field.visibility_to_org') }}
          </label>
          <Select
            v-model="editForm.visibilityToOrg"
            :options="[
              { label: $t('committee.visibility.HIDDEN'), value: 'HIDDEN' },
              { label: $t('committee.visibility.NAME_ONLY'), value: 'NAME_ONLY' },
              { label: $t('committee.visibility.NAME_AND_PURPOSE'), value: 'NAME_AND_PURPOSE' },
            ]"
            option-label="label"
            option-value="value"
            class="w-full"
            data-testid="committee-edit-visibility"
          />
        </div>
        <CommitteeDiscloseFields
          v-model:disclose-status="editForm.discloseStatus"
          v-model:disclose-period="editForm.disclosePeriod"
          v-model:disclose-purpose-tag="editForm.disclosePurposeTag"
          v-model:disclose-description="editForm.discloseDescription"
          :visibility="editForm.visibilityToOrg"
          :disabled="saving"
          testid-prefix="committee-edit-disclose"
        />
      </div>
      <template #footer>
        <Button
          :label="$t('button.cancel')"
          severity="secondary"
          :disabled="saving"
          @click="showEditDialog = false"
        />
        <Button
          :label="$t('button.save')"
          icon="pi pi-check"
          :loading="saving"
          :disabled="!canSaveEdit"
          data-testid="committee-edit-submit"
          @click="onSaveEdit"
        />
      </template>
    </Dialog>
  </div>
</template>
