<script setup lang="ts">
import type {
  TeamPage,
  MemberProfile,
  CreateMemberProfileRequest,
  MemberProfileField,
} from '~/types/member-profile'

definePageMeta({ middleware: 'auth' })

const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const memberProfileApi = useMemberProfileApi()
const teamApi = useTeamApi()
const notification = useNotification()
const { markIfDenied } = useScopeNotFound()
const { isAdmin, isScopeAdmin, roleName, can, canManageScope, loadPermissions } = useRoleAccess('team', teamSlug)
const { t } = useI18n()
const authStore = useAuthStore()
const canDeleteProfile = computed(() => isScopeAdmin.value || (canManageScope.value && can('MANAGE_CONTENT')))
const canEditSelf = computed(() => selectedPage.value?.status === 'PUBLISHED' && selectedPage.value.allowSelfEdit === true && selectedPage.value.teamId === teamId.value && authStore.user?.id != null && ['ADMIN', 'DEPUTY_ADMIN', 'MEMBER'].includes(roleName.value ?? ''))

// F06.2: メンバー紹介はページ（team_pages）単位の二段構え。組織版
// （organizations/[slug]/member-profiles.vue）と同じ実装パターンをチームスコープに適用する。
const view = ref<'pages' | 'members' | 'fields'>('pages')
const teamId = ref<number | null>(null)

const loading = ref(true)
const loadError = ref(false)

const pages = ref<TeamPage[]>([])
const visiblePages = computed(() => isAdmin.value || canManageScope?.value ? pages.value : pages.value.filter(page => page.status === 'PUBLISHED'))
const visibleMembers = computed(() => isAdmin.value ? members.value : members.value.filter(member => member.isVisible === true))
const selectedPage = ref<TeamPage | null>(null)
const members = ref<MemberProfile[]>([])
const membersLoading = ref(false)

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

async function resolveTeamId() {
  const res = await teamApi.getTeam(teamSlug.value)
  teamId.value = res.data.numericId ?? null
}

async function loadPages() {
  if (teamId.value == null) return
  const res = await memberProfileApi.listPages({ teamId: teamId.value, size: 100 })
  pages.value = res.data
}

async function loadData() {
  loading.value = true
  loadError.value = false
  try {
    await loadPermissions()
    await resolveTeamId()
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
  if (teamId.value == null) return
  try {
    await memberProfileApi.createPage({
      teamId: teamId.value,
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

const updatingSelfEditPageId = ref<number | null>(null)
async function toggleSelfEdit(page: TeamPage) {
  if (!isScopeAdmin.value || updatingSelfEditPageId.value != null || page.teamId !== teamId.value) return
  updatingSelfEditPageId.value = page.id
  try {
    await memberProfileApi.setPageSelfEdit(page.id, !page.allowSelfEdit)
    await loadPages()
    notification.success(t('memberProfile.pages.updateSuccess'))
  } catch {
    notification.error(t('memberProfile.pages.statusChangeFailed'))
  } finally {
    updatingSelfEditPageId.value = null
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

async function openPage(page: TeamPage) {
  selectedPage.value = page
  view.value = 'members'
  await loadMembers()
}

function backToPages() {
  selfGeneration++
  showSelfEditDialog.value = false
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

const showMemberDialog = ref(false)
const editingMember = ref<MemberProfile | null>(null)
const memberForm = ref({
  displayName: '',
  memberNumber: '',
  bio: '',
  position: '',
})

function openCreateMember() {
  editingMember.value = null
  memberForm.value = { displayName: '', memberNumber: '', bio: '', position: '' }
  showMemberDialog.value = true
}

function openEditMember(profile: MemberProfile) {
  editingMember.value = profile
  memberForm.value = {
    displayName: profile.displayName,
    memberNumber: profile.memberNumber ?? '',
    bio: profile.bio ?? '',
    position: profile.position ?? '',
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

const showDeleteMemberDialog = ref(false)
const deleteTargetMember = ref<MemberProfile | null>(null)
const deletingMember = ref(false)
function handleDeleteMember(id: number) {
  if (!canDeleteProfile.value) return
  deleteTargetMember.value = members.value.find(member => member.id === id) ?? null
  showDeleteMemberDialog.value = deleteTargetMember.value != null
}
async function executeDeleteMember() {
  const target = deleteTargetMember.value
  const pageId = selectedPage.value?.id
  if (!target || !canDeleteProfile.value || deletingMember.value) return
  deletingMember.value = true
  try {
    await memberProfileApi.deleteMember(target.id)
    showDeleteMemberDialog.value = false
    notification.success(t('memberProfile.members.deleteSuccess'))
    if (selectedPage.value?.id === pageId) await loadMembers()
  } catch {
    notification.error(t('memberProfile.deleteFailed'))
  } finally {
    deletingMember.value = false
  }
}

const showSelfEditDialog = ref(false)
const selfTarget = ref<MemberProfile | null>(null)
const selfBio = ref('')
const selfFields = ref<MemberProfileField[]>([])
const selfValues = ref<Record<string, string>>({})
const originalValues = ref<Record<string, string>>({})
const selfSaving = ref(false)
const photoFile = ref<File | null>(null)
const photoSaving = ref(false)
const photoRevision = ref(0)
const photoRevisions = ref<Record<number, number>>({})
function choosePhoto(event: Event) {
  const file = (event.target as HTMLInputElement).files?.[0] ?? null
  if (file && (!['image/jpeg', 'image/png', 'image/webp'].includes(file.type) || file.size > 5 * 1024 * 1024)) {
    photoFile.value = null
    notification.error(t('memberProfile.selfEdit.photoInvalid'))
    return
  }
  photoFile.value = file
}
async function uploadSelfPhoto() {
  const target = selfTarget.value
  const file = photoFile.value
  const generation = selfGeneration
  const actorId = authStore.user?.id
  if (!target || !file || !canEditSelf.value || target.userId !== actorId || photoSaving.value) return
  photoSaving.value = true
  try {
    await memberProfileApi.uploadPhoto(target.id, file)
    if (generation === selfGeneration && authStore.user?.id === actorId) {
      photoFile.value = null
      photoRevision.value++
      notification.success(t('memberProfile.selfEdit.photoSuccess'))
      try {
        const refreshed = await memberProfileApi.getMember(target.id)
        if (generation === selfGeneration && authStore.user?.id === actorId && selectedPage.value?.id === target.teamPageId) {
          members.value = members.value.map(member => member.id === target.id ? refreshed : member)
          photoRevisions.value = { ...photoRevisions.value, [target.id]: (photoRevisions.value[target.id] ?? 0) + 1 }
        }
      } catch {
        if (generation === selfGeneration && authStore.user?.id === actorId) notification.error(t('memberProfile.selfEdit.photoLoadFailed'))
      }
    }
  } catch {
    if (generation === selfGeneration && authStore.user?.id === actorId) notification.error(t('memberProfile.selfEdit.photoFailed'))
  } finally { photoSaving.value = false }
}
let selfGeneration = 0
watch(() => [authStore.user?.id, teamSlug.value], () => {
  selfGeneration++
  showSelfEditDialog.value = false
  selfTarget.value = null
})
async function openSelfEdit(profile: MemberProfile) {
  if (!canEditSelf.value || profile.userId !== authStore.user?.id || !profile.isVisible || teamId.value == null) return
  const generation = ++selfGeneration
  const pageId = selectedPage.value?.id
  try {
    const values = profile.customFieldValues ? JSON.parse(profile.customFieldValues) : {}
    if (!values || typeof values !== 'object' || Array.isArray(values)) throw new Error('Invalid custom field values')
    const fields = await memberProfileApi.listFields(teamId.value)
    if (generation !== selfGeneration || selectedPage.value?.id !== pageId || !canEditSelf.value || profile.userId !== authStore.user?.id) return
    selfFields.value = fields.filter(field => field.teamId === teamId.value && field.organizationId == null && field.isActive)
    selfValues.value = Object.fromEntries(selfFields.value.map(field => [String(field.id), typeof values[field.id] === 'string' ? values[field.id] : '']))
    originalValues.value = { ...selfValues.value }
    selfTarget.value = profile
    photoFile.value = null
    selfBio.value = profile.bio ?? ''
    showSelfEditDialog.value = true
  } catch {
    if (generation === selfGeneration) notification.error(t('memberProfile.selfEdit.loadFailed'))
  }
}
function fieldOptions(field: MemberProfileField): string[] {
  try {
    const options: unknown = JSON.parse(field.options ?? '[]')
    return Array.isArray(options) ? options.filter((value): value is string => typeof value === 'string') : []
  } catch {
    notification.error(t('memberProfile.selfEdit.loadFailed'))
    return []
  }
}
async function saveSelfEdit() {
  const target = selfTarget.value
  const pageId = selectedPage.value?.id
  const actorId = authStore.user?.id
  const generation = selfGeneration
  if (!target || !canEditSelf.value || target.userId !== authStore.user?.id || selfSaving.value) return
  const body: { bio?: string, customFieldValues?: string } = {}
  if (selfBio.value !== (target.bio ?? '')) body.bio = selfBio.value
  const changed = Object.fromEntries(Object.entries(selfValues.value).filter(([key, value]) => value !== originalValues.value[key]))
  if (Object.keys(changed).length) body.customFieldValues = JSON.stringify(changed)
  if (!Object.keys(body).length) { showSelfEditDialog.value = false; return }
  selfSaving.value = true
  try {
    await memberProfileApi.selfEdit(target.id, body)
    if (generation === selfGeneration && authStore.user?.id === actorId && selectedPage.value?.id === pageId) {
      showSelfEditDialog.value = false
      notification.success(t('memberProfile.selfEdit.saveSuccess'))
      await loadMembers()
    }
  } catch {
    if (generation === selfGeneration && authStore.user?.id === actorId) notification.error(t('memberProfile.selfEdit.saveFailed'))
  } finally { selfSaving.value = false }
}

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
    <div class="mb-6 flex items-center gap-3">
      <PageHeader :title="t('memberProfile.pages.title')" />
    </div>

    <PageLoading v-if="loading" />

    <div v-else-if="loadError" class="py-12 text-center text-surface-500">
      <i class="pi pi-exclamation-triangle mb-2 text-4xl text-orange-500" />
      <p>{{ $t('memberProfile.unavailable') }}</p>
    </div>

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

      <div v-else class="grid min-w-0 grid-cols-1 gap-4 md:grid-cols-2">
        <Card v-for="page in visiblePages" :key="page.id" :data-testid="`member-profile-page-${page.id}`" class="min-w-0 w-full">
          <template #content>
            <div class="flex items-start justify-between gap-2">
              <div class="min-w-0">
                <div class="flex flex-wrap items-center gap-2">
                  <p class="min-w-0 font-semibold [overflow-wrap:anywhere]">{{ page.title }}</p>
                  <Tag
                    class="shrink-0 whitespace-nowrap"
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
              <Button
                v-if="isScopeAdmin"
                :data-testid="`member-page-self-edit-${page.id}`"
                :label="t(page.allowSelfEdit ? 'memberProfile.selfEdit.settingOn' : 'memberProfile.selfEdit.settingOff')"
                :aria-pressed="page.allowSelfEdit"
                :disabled="updatingSelfEditPageId != null"
                size="small" severity="secondary" outlined
                @click="toggleSelfEdit(page)"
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

    <template v-else-if="view === 'fields' && isAdmin && teamId != null">
      <Button
        :label="t('memberProfile.members.back')"
        icon="pi pi-arrow-left"
        severity="secondary"
        text
        class="mb-4"
        @click="view = 'pages'"
      />
      <MemberProfileFieldManager scope-type="team" :scope-id="teamId" />
    </template>

    <template v-else-if="view === 'members' && selectedPage">
      <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
        <div class="flex min-w-0 flex-wrap items-center gap-3">
          <Button
            icon="pi pi-arrow-left"
            :label="t('memberProfile.members.back')"
            text
            severity="secondary"
            @click="backToPages"
          />
          <h2 class="text-lg font-semibold">{{ selectedPage.title }}</h2>
        </div>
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
        :photo-revisions="photoRevisions"
        :editable="isAdmin"
        :can-delete="canDeleteProfile"
        :can-self-edit="canEditSelf"
        :current-user-id="authStore.user?.id"
        :team-id="teamSlug"
        @create="openCreateMember"
        @edit="openEditMember"
        @self-edit="openSelfEdit"
        @delete="handleDeleteMember"
      />
    </template>

    <Dialog v-model:visible="showDeleteMemberDialog" data-testid="member-delete-confirm-dialog" :header="t('memberProfile.members.delete')" modal class="w-full max-w-sm">
      <p>{{ t('memberProfile.members.deleteConfirm', { name: deleteTargetMember?.displayName }) }}</p>
      <template #footer>
        <Button data-testid="member-delete-confirm-cancel" :label="t('button.cancel')" severity="secondary" :disabled="deletingMember" @click="showDeleteMemberDialog = false" />
        <Button data-testid="member-delete-confirm-submit" :label="t('button.delete')" severity="danger" :disabled="deletingMember" @click="executeDeleteMember" />
      </template>
    </Dialog>
    <Dialog v-model:visible="showSelfEditDialog" :header="t('memberProfile.selfEdit.open')" modal class="w-full max-w-md">
      <label for="member-self-edit-photo" class="mb-1 block text-sm font-medium">{{ t('memberProfile.selfEdit.photo') }}</label>
      <input id="member-self-edit-photo" :key="photoRevision" data-testid="member-self-edit-photo" type="file" accept="image/jpeg,image/png,image/webp" class="mb-2 block w-full" @change="choosePhoto">
      <Button data-testid="member-self-edit-photo-upload" :label="t('memberProfile.selfEdit.photoUpload')" :disabled="!photoFile || photoSaving" size="small" class="mb-4" @click="uploadSelfPhoto" />
      <label for="member-self-edit-bio" class="mb-1 block text-sm font-medium">{{ t('memberProfile.selfEdit.bio') }}</label>
      <Textarea id="member-self-edit-bio" v-model="selfBio" data-testid="member-self-edit-bio" class="w-full" rows="4" maxlength="500" />
      <div v-for="field in selfFields" :key="field.id" class="mt-3">
        <label :for="`self-field-${field.id}`" class="mb-1 block text-sm font-medium">{{ field.fieldName }}</label>
        <select v-if="field.fieldType === 'SELECT'" :id="`self-field-${field.id}`" v-model="selfValues[String(field.id)]" class="w-full rounded border p-2">
          <option value="" />
          <option v-for="option in fieldOptions(field)" :key="option" :value="option">{{ option }}</option>
        </select>
        <InputText v-else :id="`self-field-${field.id}`" v-model="selfValues[String(field.id)]" :type="field.fieldType === 'NUMBER' ? 'number' : field.fieldType === 'DATE' ? 'date' : 'text'" class="w-full" />
      </div>
      <template #footer>
        <Button :label="t('button.cancel')" severity="secondary" :disabled="selfSaving" @click="showSelfEditDialog = false" />
        <Button data-testid="member-self-edit-save" :label="t('button.save')" :disabled="selfSaving" @click="saveSelfEdit" />
      </template>
    </Dialog>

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
          <label for="team-member-page-slug" class="mb-1 block text-sm font-medium">{{ t('memberProfile.pages.slugLabel') }} *</label>
          <InputText id="team-member-page-slug" v-model="pageForm.slug" class="w-full" placeholder="members-2026" aria-describedby="team-member-page-slug-hint" />
          <p id="team-member-page-slug-hint" data-testid="member-page-slug-hint" class="mt-1 text-sm text-surface-600 dark:text-surface-300">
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
          <InputText v-model="memberForm.memberNumber" class="w-full" :placeholder="t('memberProfileForm.number_placeholder')" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('memberProfileForm.position') }}</label>
          <InputText v-model="memberForm.position" class="w-full" :placeholder="t('memberProfileForm.position_placeholder')" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('memberProfileForm.bio') }}</label>
          <Textarea v-model="memberForm.bio" class="w-full" rows="3" />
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
