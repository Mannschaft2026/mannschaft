<script setup lang="ts">
import type {
  TeamPage,
  MemberProfile,
  CreateMemberProfileRequest,
} from '~/types/member-profile'

definePageMeta({ middleware: 'auth' })

const route = useRoute()
const orgSlug = computed(() => String(route.params.slug))
const memberProfileApi = useMemberProfileApi()
const orgApi = useOrganizationApi()
const notification = useNotification()
const { markIfDenied } = useScopeNotFound()
const { isAdmin, canManageScope, loadPermissions } = useRoleAccess('organization', orgSlug)
const { t } = useI18n()
const { handleApiError } = useErrorHandler()

// 年度別ページの二段構え: ページ一覧 → ページを選ぶとそのページのメンバー一覧、という2画面構成。
// BE の実在エンドポイントは /api/v1/team/pages・/api/v1/team/members（teamId/organizationId は
// 数値IDで指定する）であり、URL の slug をそのまま使えないため組織の numericId を解決してから叩く。
const view = ref<'pages' | 'members' | 'fields'>('pages')
const organizationId = ref<number | null>(null)

const loading = ref(true)
const loadError = ref(false)

const pages = ref<TeamPage[]>([])
const visiblePages = computed(() => isAdmin.value || canManageScope?.value ? pages.value : pages.value.filter(page => page.status === 'PUBLISHED'))
const visibleMembers = computed(() => isAdmin.value || canManageScope?.value ? members.value : members.value.filter(member => member.isVisible === true))
const selectedPage = ref<TeamPage | null>(null)
const members = ref<MemberProfile[]>([])
const membersLoading = ref(false)

// --- ページ管理 ---
const showPageDialog = ref(false)
const pageForm = ref({
  title: '',
  slug: '',
  pageType: 'YEARLY' as 'MAIN' | 'YEARLY',
  year: new Date().getFullYear(),
  visibility: 'MEMBERS_ONLY' as 'PUBLIC' | 'MEMBERS_ONLY',
})
const showDeletePageDialog = ref(false)
const deleteTargetPage = ref<TeamPage | null>(null)

const showCopyDialog = ref(false)
const copySourcePageId = ref<number | null>(null)

async function resolveOrganizationId() {
  const res = await orgApi.getOrganization(orgSlug.value)
  organizationId.value = res.data.numericId ?? null
}

async function loadPages() {
  if (organizationId.value == null) return
  const res = await memberProfileApi.listPages({ organizationId: organizationId.value, size: 100 })
  pages.value = res.data
}

async function loadData() {
  loading.value = true
  loadError.value = false
  try {
    await loadPermissions()
    await resolveOrganizationId()
    await loadPages()
  } catch (e) {
    // 非所属・権限なし（403/404）は共通の「見つかりません」へ。トーストは出さない（CMP-261125-1108）
    if (markIfDenied(e)) return
    loadError.value = true
    notification.error(t('memberProfile.loadFailed'))
  } finally {
    loading.value = false
  }
}

function openCreatePage() {
  pageForm.value = {
    title: '',
    slug: '',
    pageType: 'YEARLY',
    year: new Date().getFullYear(),
    visibility: 'MEMBERS_ONLY',
  }
  showPageDialog.value = true
}

async function savePage() {
  if (organizationId.value == null) return
  try {
    await memberProfileApi.createPage({
      organizationId: organizationId.value,
      title: pageForm.value.title,
      slug: pageForm.value.slug,
      pageType: pageForm.value.pageType,
      year: pageForm.value.pageType === 'YEARLY' ? pageForm.value.year : undefined,
      visibility: pageForm.value.visibility,
    })
    notification.success(t('memberProfile.pages.createSuccess'))
    showPageDialog.value = false
    await loadPages()
  } catch {
    notification.error(t('memberProfile.pages.createFailed'))
  }
}

async function togglePublish(page: TeamPage) {
  try {
    const nextStatus = page.status === 'PUBLISHED' ? 'DRAFT' : 'PUBLISHED'
    await memberProfileApi.changePageStatus(page.id, nextStatus)
    notification.success(t('memberProfile.pages.updateSuccess'))
    await loadPages()
  } catch {
    notification.error(t('memberProfile.pages.statusChangeFailed'))
  }
}

function confirmDeletePage(page: TeamPage) {
  deleteTargetPage.value = page
  showDeletePageDialog.value = true
}

async function executeDeletePage() {
  if (!deleteTargetPage.value) return
  try {
    await memberProfileApi.deletePage(deleteTargetPage.value.id)
    notification.success(t('memberProfile.pages.deleteSuccess'))
    showDeletePageDialog.value = false
    deleteTargetPage.value = null
    await loadPages()
  } catch {
    notification.error(t('memberProfile.pages.deleteFailed'))
  }
}

// --- メンバー一覧（ページ選択後） ---

async function openPage(page: TeamPage) {
  selectedPage.value = page
  view.value = 'members'
  await loadMembers()
}

function backToPages() {
  view.value = 'pages'
  selectedPage.value = null
  members.value = []
}

async function loadMembers() {
  if (!selectedPage.value) return
  membersLoading.value = true
  try {
    const res = await memberProfileApi.listMembers(selectedPage.value.id, 0, 100)
    members.value = res.data
  } catch {
    notification.error(t('memberProfile.loadFailed'))
  } finally {
    membersLoading.value = false
  }
}

// --- メンバーCRUD ---
const showMemberDialog = ref(false)
const editingMember = ref<MemberProfile | null>(null)
const memberForm = ref({
  displayName: '',
  memberNumber: '',
  bio: '',
  position: '',
  isVisible: true,
})

function openCreateMember() {
  editingMember.value = null
  memberForm.value = { displayName: '', memberNumber: '', bio: '', position: '', isVisible: true }
  showMemberDialog.value = true
}

function openEditMember(profile: MemberProfile) {
  editingMember.value = profile
  memberForm.value = {
    displayName: profile.displayName,
    memberNumber: profile.memberNumber ?? '',
    bio: profile.bio ?? '',
    position: profile.position ?? '',
    isVisible: profile.isVisible,
  }
  showMemberDialog.value = true
}

async function saveMember() {
  if (!selectedPage.value) return
  try {
    if (editingMember.value) {
      await memberProfileApi.updateMember(editingMember.value.id, {
        displayName: memberForm.value.displayName,
        memberNumber: memberForm.value.memberNumber || undefined,
        bio: memberForm.value.bio || undefined,
        position: memberForm.value.position || undefined,
        photoS3Key: editingMember.value.photoS3Key ?? undefined,
        customFieldValues: editingMember.value.customFieldValues ?? undefined,
        isVisible: memberForm.value.isVisible !== editingMember.value.isVisible
          ? memberForm.value.isVisible
          : undefined,
      })
      notification.success(t('memberProfileForm.updated'))
    } else {
      const body: CreateMemberProfileRequest = {
        teamPageId: selectedPage.value.id,
        displayName: memberForm.value.displayName,
        memberNumber: memberForm.value.memberNumber || undefined,
        bio: memberForm.value.bio || undefined,
        position: memberForm.value.position || undefined,
      }
      await memberProfileApi.createMember(body)
      notification.success(t('memberProfileForm.created'))
    }
    showMemberDialog.value = false
    await loadMembers()
  } catch {
    notification.error(t('memberProfile.saveFailed'))
  }
}

// CMP-261002-1342 検分第2巡の根治:
// 「ダイアログに表示している対象」（deleteTargetMember / showDeleteMemberDialog）と
// 「実際に API 送信中の ID」（deletingMemberId）を別の状態に分離する。
// 分離前は削除中は closable=false で閉じられなくしていたため、API 応答がタイムアウトせず
// 返らないと（共通の API クライアントにタイムアウトが無い）画面を永久に塞いでしまっていた。
// 分離後は「閉じられない」ではなく「ダイアログは常に閉じられるが、送信中の削除はキャンセルしない」
// という設計にする。これにより:
//   - ユーザーは応答待ちのまま固まったダイアログを閉じて他の操作に移れる
//   - 削除中に別メンバーの削除ボタンを押しても、ダイアログの表示対象は切り替わるが
//     実際の送信（deletingMemberId）は上書きされない（確定ボタンを無効化して新規送信を防ぐ）
//   - 成功時にダイアログの状態を消すのは「表示中の対象が、今成功した送信対象と同じ場合」だけに
//     限定するため、A の成功処理が後から開いた B の確認状態を消す事故（検分第1巡の指摘）を防ぐ
const showDeleteMemberDialog = ref(false)
const deleteTargetMember = ref<MemberProfile | null>(null)
/** 現在 API 送信中のメンバー ID（null = 送信中なし）。ダイアログの表示対象とは独立。 */
const deletingMemberId = ref<number | null>(null)

function handleDeleteMember(id: number) {
  // ダイアログを開くだけなら送信は発生しないため、他の削除が送信中でも許可する
  // （表示だけ切り替わる。確定は executeDeleteMember 側のガードで止める）。
  const target = members.value.find((m) => m.id === id) ?? null
  deleteTargetMember.value = target
  showDeleteMemberDialog.value = true
}

async function executeDeleteMember() {
  // 送信中に別メンバーの確定を押しても新しい削除は始めない（二重送信防止）。
  if (deletingMemberId.value != null) return
  if (!deleteTargetMember.value) return
  const targetId = deleteTargetMember.value.id
  deletingMemberId.value = targetId
  try {
    await memberProfileApi.deleteMember(targetId)
    notification.success(t('memberProfile.members.deleteSuccess'))
    // ダイアログの表示対象が、今成功した送信対象と同じ場合だけ消す。
    // ダイアログを閉じて別メンバーを選び直していた場合はここで上書きしない。
    if (deleteTargetMember.value?.id === targetId) {
      showDeleteMemberDialog.value = false
      deleteTargetMember.value = null
    }
    await loadMembers()
  } catch (error) {
    handleApiError(error, 'member-profiles.deleteMember')
  } finally {
    if (deletingMemberId.value === targetId) {
      deletingMemberId.value = null
    }
  }
}

// --- 一括登録 ---
const showBulkDialog = ref(false)
const bulkText = ref('')

async function executeBulkRegister() {
  if (!selectedPage.value) return
  const lines = bulkText.value.split('\n').map((l) => l.trim()).filter(Boolean)
  const items = lines.map((line) => {
    const [displayName, memberNumber] = line.split(',').map((s) => s?.trim())
    return { displayName: displayName ?? '', memberNumber: memberNumber || undefined }
  }).filter((item) => item.displayName)

  if (items.length === 0) return

  try {
    const res = await memberProfileApi.bulkCreateMembers({
      teamPageId: selectedPage.value.id,
      members: items,
    })
    notification.success(t('memberProfile.members.bulkRegisterSuccess', { count: res.createdCount }))
    showBulkDialog.value = false
    bulkText.value = ''
    await loadMembers()
  } catch {
    notification.error(t('memberProfile.members.bulkRegisterFailed'))
  }
}

// --- 前年度からのコピー ---
const copyCandidatePages = computed(() =>
  pages.value.filter((p) => p.id !== selectedPage.value?.id),
)

function openCopyDialog() {
  copySourcePageId.value = copyCandidatePages.value[0]?.id ?? null
  showCopyDialog.value = true
}

async function executeCopy() {
  if (!selectedPage.value || copySourcePageId.value == null) return
  try {
    const res = await memberProfileApi.copyMembers(selectedPage.value.id, copySourcePageId.value)
    notification.success(t('memberProfile.pages.copySuccess', { count: res.copiedCount }))
    showCopyDialog.value = false
    await loadMembers()
  } catch {
    notification.error(t('memberProfile.pages.copyFailed'))
  }
}

onMounted(loadData)
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <div class="mb-6 flex items-center justify-between">
      <PageHeader :title="t('memberProfile.pages.title')" />
    </div>

    <PageLoading v-if="loading" />

    <div v-else-if="loadError" class="py-12 text-center text-surface-500">
      <i class="pi pi-exclamation-triangle mb-2 text-4xl text-orange-500" />
      <p>{{ $t('memberProfile.unavailable') }}</p>
    </div>

    <!-- ページ一覧 -->
    <template v-else-if="view === 'pages'">
      <div v-if="isAdmin" class="mb-4 flex justify-end gap-2">
        <Button
          :label="t('memberProfile.fields.title')"
          icon="pi pi-list"
          severity="secondary"
          @click="view = 'fields'"
        />
        <Button
          :label="t('memberProfile.pages.newPage')"
          icon="pi pi-plus"
          @click="openCreatePage"
        />
      </div>

      <div v-if="visiblePages.length === 0" class="py-12 text-center text-surface-500">
        <i class="pi pi-book mb-2 text-4xl" />
        <p>{{ t('memberProfile.pages.empty') }}</p>
      </div>

      <div v-else class="grid gap-4 md:grid-cols-2">
        <Card v-for="page in visiblePages" :key="page.id" class="w-full">
          <template #content>
            <div class="flex items-start justify-between gap-2">
              <div>
                <div class="flex items-center gap-2">
                  <p class="font-semibold">{{ page.title }}</p>
                  <Tag
                    :value="page.status === 'PUBLISHED'
                      ? t('memberProfile.pages.statusPublished')
                      : t('memberProfile.pages.statusDraft')"
                    :severity="page.status === 'PUBLISHED' ? 'success' : 'secondary'"
                  />
                </div>
                <p v-if="page.year" class="text-sm text-surface-500">{{ page.year }}</p>
              </div>
            </div>
            <div class="mt-4 flex flex-wrap items-center gap-2">
              <Button
                :label="t('memberProfile.pages.open')"
                icon="pi pi-users"
                size="small"
                @click="openPage(page)"
              />
              <template v-if="isAdmin">
                <Button
                  :label="page.status === 'PUBLISHED'
                    ? t('memberProfile.pages.unpublish')
                    : t('memberProfile.pages.publish')"
                  icon="pi pi-eye"
                  size="small"
                  severity="secondary"
                  outlined
                  @click="togglePublish(page)"
                />
                <Button
                  icon="pi pi-trash"
                  size="small"
                  severity="danger"
                  text
                  :aria-label="t('memberProfile.pages.delete')"
                  @click="confirmDeletePage(page)"
                />
              </template>
            </div>
          </template>
        </Card>
      </div>
    </template>

    <!-- メンバー一覧（ページ選択後） -->
    <template v-else-if="view === 'fields' && isAdmin && organizationId != null">
      <Button
        :label="t('memberProfile.members.back')"
        icon="pi pi-arrow-left"
        severity="secondary"
        text
        class="mb-4"
        @click="view = 'pages'"
      />
      <MemberProfileFieldManager scope-type="organization" :scope-id="organizationId" />
    </template>

    <template v-else-if="view === 'members' && selectedPage">
      <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
        <div class="flex items-center gap-3">
          <Button
            icon="pi pi-arrow-left"
            :label="t('memberProfile.members.back')"
            text
            severity="secondary"
            @click="backToPages"
          />
          <h2 class="text-lg font-semibold">{{ selectedPage.title }}</h2>
        </div>
        <!-- 管理者専用操作: BE 側も ADMIN 以上でしか受け付けないため、ここでの表示制御は
             UI 上の親切さに過ぎず、正の認可は常にサーバー側で行われる -->
        <div v-if="isAdmin" class="flex flex-wrap gap-2">
          <Button
            :label="t('memberProfile.pages.copyFromPrevious')"
            icon="pi pi-copy"
            size="small"
            severity="secondary"
            outlined
            :disabled="copyCandidatePages.length === 0"
            @click="openCopyDialog"
          />
          <Button
            :label="t('memberProfile.members.bulkRegister')"
            icon="pi pi-file-import"
            size="small"
            severity="secondary"
            outlined
            @click="showBulkDialog = true"
          />
        </div>
      </div>

      <PageLoading v-if="membersLoading" />
      <MemberProfileList
        v-else
        :profiles="visibleMembers"
        :editable="canManageScope"
        @create="openCreateMember"
        @edit="openEditMember"
        @delete="handleDeleteMember"
      />
    </template>

    <!-- ページ作成ダイアログ -->
    <Dialog
      v-model:visible="showPageDialog"
      :header="t('memberProfile.pages.newPage')"
      :modal="true"
      class="w-full max-w-md"
    >
      <div class="space-y-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('memberProfile.pages.titleLabel') }} *</label>
          <InputText v-model="pageForm.title" class="w-full" />
        </div>
        <div>
          <label for="org-member-page-slug" class="mb-1 block text-sm font-medium">{{ t('memberProfile.pages.slugLabel') }} *</label>
          <InputText id="org-member-page-slug" v-model="pageForm.slug" class="w-full" placeholder="members-2026" aria-describedby="org-member-page-slug-hint" />
          <p id="org-member-page-slug-hint" data-testid="member-page-slug-hint" class="mt-1 text-sm text-surface-600 dark:text-surface-300">
            {{ t('memberProfile.pages.slugHint') }}
          </p>
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('memberProfile.pages.yearLabel') }}</label>
          <InputNumber v-model="pageForm.year" class="w-full" :use-grouping="false" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('memberProfile.pages.visibilityLabel') }}</label>
          <Select
            v-model="pageForm.visibility"
            :options="[
              { label: t('memberProfile.pages.visibilityMembersOnly'), value: 'MEMBERS_ONLY' },
              { label: t('memberProfile.pages.visibilityPublic'), value: 'PUBLIC' },
            ]"
            option-label="label"
            option-value="value"
            class="w-full"
          />
        </div>
      </div>
      <template #footer>
        <Button :label="t('button.cancel')" severity="secondary" @click="showPageDialog = false" />
        <Button
          :label="t('button.save')"
          icon="pi pi-check"
          :disabled="!pageForm.title || !pageForm.slug"
          @click="savePage"
        />
      </template>
    </Dialog>

    <!-- ページ削除確認ダイアログ -->
    <Dialog
      v-model:visible="showDeletePageDialog"
      :header="t('memberProfile.pages.delete')"
      :modal="true"
      class="w-full max-w-sm"
    >
      <p>{{ t('memberProfile.pages.deleteConfirm') }}</p>
      <template #footer>
        <Button :label="t('button.cancel')" severity="secondary" @click="showDeletePageDialog = false" />
        <Button :label="t('button.delete')" severity="danger" icon="pi pi-trash" @click="executeDeletePage" />
      </template>
    </Dialog>

    <!-- メンバー削除確認ダイアログ -->
    <!-- ×・Escape は常に有効（削除中でも閉じられる）。送信中かどうかは確定ボタンの
         disabled/loading でのみ表現し、ダイアログの開閉自体をブロックしない。 -->
    <Dialog
      v-model:visible="showDeleteMemberDialog"
      :header="t('memberProfile.members.delete')"
      :modal="true"
      class="w-full max-w-sm"
      data-testid="member-delete-confirm-dialog"
    >
      <p>
        {{ t('memberProfile.members.deleteConfirm', { name: deleteTargetMember?.displayName ?? '' }) }}
      </p>
      <template #footer>
        <Button
          :label="t('button.cancel')"
          severity="secondary"
          data-testid="member-delete-confirm-cancel"
          @click="showDeleteMemberDialog = false"
        />
        <Button
          :label="t('button.delete')"
          severity="danger"
          icon="pi pi-trash"
          data-testid="member-delete-confirm-submit"
          :loading="deletingMemberId === deleteTargetMember?.id"
          :disabled="deletingMemberId != null"
          @click="executeDeleteMember"
        />
      </template>
    </Dialog>

    <!-- メンバー作成・編集ダイアログ -->
    <Dialog
      v-model:visible="showMemberDialog"
      :header="editingMember ? t('memberProfile.members.edit') : t('memberProfile.members.add')"
      :modal="true"
      class="w-full max-w-md"
    >
      <div class="space-y-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('memberProfileForm.name') }} *</label>
          <InputText v-model="memberForm.displayName" class="w-full" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('memberProfileForm.number') }}</label>
          <InputText v-model="memberForm.memberNumber" class="w-full" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('memberProfileForm.position') }}</label>
          <InputText v-model="memberForm.position" class="w-full" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('memberProfileForm.bio') }}</label>
          <Textarea v-model="memberForm.bio" class="w-full" rows="3" />
        </div>
        <div v-if="canManageScope && editingMember" class="flex items-center gap-3">
          <ToggleSwitch v-model="memberForm.isVisible" input-id="org-member-profile-visible" />
          <label for="org-member-profile-visible" class="flex min-h-11 items-center text-sm font-medium">
            {{ t('memberProfile.members.showInIntroduction') }}
          </label>
        </div>
      </div>
      <template #footer>
        <Button :label="t('button.cancel')" severity="secondary" @click="showMemberDialog = false" />
        <Button
          :label="editingMember ? t('button.save') : t('memberProfile.members.add')"
          icon="pi pi-check"
          :disabled="!memberForm.displayName"
          @click="saveMember"
        />
      </template>
    </Dialog>

    <!-- 一括登録ダイアログ -->
    <Dialog
      v-model:visible="showBulkDialog"
      :header="t('memberProfile.members.bulkRegister')"
      :modal="true"
      class="w-full max-w-lg"
    >
      <p class="mb-2 text-sm text-surface-500">{{ t('memberProfile.members.bulkRegisterHelp') }}</p>
      <Textarea v-model="bulkText" class="w-full" rows="8" :placeholder="t('memberProfileForm.bulk_placeholder')" />
      <template #footer>
        <Button :label="t('button.cancel')" severity="secondary" @click="showBulkDialog = false" />
        <Button
          :label="t('memberProfile.members.bulkRegister')"
          icon="pi pi-check"
          :disabled="!bulkText.trim()"
          @click="executeBulkRegister"
        />
      </template>
    </Dialog>

    <!-- 前年度からコピーダイアログ -->
    <Dialog
      v-model:visible="showCopyDialog"
      :header="t('memberProfile.pages.copyFromPrevious')"
      :modal="true"
      class="w-full max-w-sm"
    >
      <div>
        <label class="mb-1 block text-sm font-medium">{{ t('memberProfile.pages.copySourceLabel') }}</label>
        <Select
          v-model="copySourcePageId"
          :options="copyCandidatePages"
          option-label="title"
          option-value="id"
          class="w-full"
        />
      </div>
      <template #footer>
        <Button :label="t('button.cancel')" severity="secondary" @click="showCopyDialog = false" />
        <Button
          :label="t('memberProfile.pages.copyConfirm')"
          icon="pi pi-copy"
          :disabled="copySourcePageId == null"
          @click="executeCopy"
        />
      </template>
    </Dialog>
  </div>
</template>
