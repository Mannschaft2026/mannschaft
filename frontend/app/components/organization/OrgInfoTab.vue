<script setup lang="ts">
import type { OrgDetail } from '~/composables/useOrgDetail'
import type { AncestorOrganization } from '~/types/organization'
import { useDetailReloadLock } from '~/utils/detailReloadLock'
import type { DetailReloadLock, DetailReloadResult } from '~/utils/detailReloadLock'

const props = defineProps<{
  org: OrgDetail
  isAdmin: boolean
  ancestors?: AncestorOrganization[]
  /**
   * 公開範囲・サポーター受け入れを変えてよいか（BE の PATCH /organizations/{slug} の認可と同じ。ADMIN/DEPUTY_ADMIN。
   * シェルの canManageScope。SYSTEM_ADMIN 単独は false。CMP-261010-1127 B1）。
   */
  canManageScope: boolean
  /** シェルの詳細だけを取り直し、結果を返す（保存後・409 後に使う。応答でシェルを置き換えない）。 */
  reloadDetail: () => Promise<DetailReloadResult>
  /** 永続シェルが保持する編集禁止の状態。渡されればタブを往復しても保たれる（無ければ自前で持つ）。 */
  reloadLock?: DetailReloadLock
}>()

const emit = defineEmits<{
  updated: []
  /** 保存が 403（画面を開いた後に権限を失った）。親が権限を取り直して編集欄を消す。 */
  'permissions-stale': []
}>()

const { t } = useI18n()
const notification = useNotification()
const { handleApiError } = useErrorHandler()
const { updateOrganization } = useOrganizationApi()
/** 先行リリースのゲート。閉鎖・未取得・取得失敗は false（スイッチだけ隠し、表示行は残す）。 */
const extendedScopeOpen = useExtendedScopeOpen()

const visibilityLabel = computed(() => {
  const visibility = props.org.visibility?.visibility
  return visibility === 'PUBLIC' || visibility === 'PRIVATE'
    ? t(`organization_visibility.${visibility}`)
    : visibility
})

// =====================================================================
// CMP-261010-1127: 公開範囲・サポーター受け入れの変更（確認 → PATCH → 詳細の取り直し）
// =====================================================================
type OrgVisibilityValue = 'PUBLIC' | 'PRIVATE'
const visibilityOptions = computed(() => (['PUBLIC', 'PRIVATE'] as OrgVisibilityValue[])
  .map(value => ({ value, label: t(`organization_visibility.${value}`) })))
const currentVisibility = computed(() => props.org.visibility?.visibility ?? '')
const selectedVisibility = ref<string>(currentVisibility.value)
watch(currentVisibility, (v) => { selectedVisibility.value = v })
const visibilityChanged = computed(() => selectedVisibility.value !== currentVisibility.value)
const visibilityConfirmVisible = ref(false)
const supporterConfirmVisible = ref(false)
const saving = ref(false)
const toPrivate = computed(() => selectedVisibility.value === 'PRIVATE')

const supporterEnabled = computed(() => props.org.visibility?.supporterEnabled ?? false)
const supporterModel = ref<boolean>(supporterEnabled.value)
watch(supporterEnabled, (v) => { supporterModel.value = v })

// 保存・409 の後の取り直しが ok と確認できるまで、公開範囲の欄とスイッチを止める（古い版で送らない）
const reloadLock = props.reloadLock ?? useDetailReloadLock(() => props.reloadDetail())
const editDisabled = computed(() => saving.value || reloadLock.locked.value)

function apiStatus(error: unknown): number | undefined {
  const e = error as { statusCode?: number, status?: number, response?: { status?: number } } | null
  return e?.statusCode ?? e?.status ?? e?.response?.status
}

/** 楽観ロックの版。無ければ送らずに理由を見せる（0 は正しい版）。 */
function currentVersion(): number | null {
  const version = props.org.metadata?.version
  if (typeof version === 'number') return version
  notification.error(t('scope_settings.versionMissing'))
  return null
}

/** 保存の失敗の共通処理。409 は最新を取り直し、403 は権限を取り直させ、その他は共通のエラー処理へ渡す。 */
async function handleSaveError(error: unknown, label: string, release: () => void) {
  const status = apiStatus(error)
  if (status === 409) {
    notification.error(t('scope_settings.conflictReload'))
    selectedVisibility.value = currentVisibility.value
    supporterModel.value = supporterEnabled.value
    release()
    await reloadLock.reloadAfter('conflict')
    return
  }
  if (status === 403) {
    notification.error(t('scope_settings.permissionLost'))
    selectedVisibility.value = currentVisibility.value
    supporterModel.value = supporterEnabled.value
    emit('permissions-stale')
    return
  }
  supporterModel.value = supporterEnabled.value
  handleApiError(error, label)
}

/** 保存: 版を確かめてから、向きごとの文言で確認する。 */
function onVisibilitySave() {
  if (!visibilityChanged.value || editDisabled.value) return
  if (currentVersion() === null) return
  visibilityConfirmVisible.value = true
}

function onVisibilityCancel() {
  visibilityConfirmVisible.value = false
  // 保存していない選択は確定済みの値へ戻す
  selectedVisibility.value = currentVisibility.value
}

async function onVisibilityConfirm() {
  if (saving.value) return
  const version = currentVersion()
  if (version === null) {
    visibilityConfirmVisible.value = false
    return
  }
  saving.value = true
  // この PATCH の保存中だけを解く。取り直し（先発）の完了が、次の PATCH の保存中を解かないよう一度きりにする
  let released = false
  const release = () => {
    if (released) return
    released = true
    saving.value = false
  }
  try {
    await updateOrganization(props.org.id, { visibility: selectedVisibility.value, version })
    visibilityConfirmVisible.value = false
    notification.success(t('scope_settings.visibility.saved'))
    // PATCH の応答でシェルを置き換えない（人数の数え方が GET と違う）。詳細を GET で取り直す。
    // 取り直しの完了を待たずに保存中を解く（編集の可否は reloadLock が決める。後発の取得の成功で先に解除されうる）
    release()
    await reloadLock.reloadAfter('saved')
  }
  catch (error) {
    visibilityConfirmVisible.value = false
    await handleSaveError(error, t('scope_settings.visibility.label'), release)
  }
  finally {
    release()
  }
}

async function commitSupporterEnabled(next: boolean) {
  if (saving.value) return
  const version = currentVersion()
  if (version === null) {
    supporterModel.value = supporterEnabled.value
    return
  }
  saving.value = true
  let released = false
  const release = () => {
    if (released) return
    released = true
    saving.value = false
  }
  try {
    await updateOrganization(props.org.id, { supporterEnabled: next, version })
    notification.success(t('scope_settings.supporter.saved'))
    release()
    await reloadLock.reloadAfter('saved')
  }
  catch (error) {
    await handleSaveError(error, t('scope_settings.supporter.label'), release)
  }
  finally {
    release()
  }
}

/** OFF にする前に「今いるサポーターと承認待ちは残ります」と確認する。ON は確認なし。 */
function onSupporterToggle(next: boolean) {
  if (editDisabled.value || next === supporterEnabled.value) return
  supporterModel.value = next
  if (next) {
    void commitSupporterEnabled(true)
    return
  }
  supporterConfirmVisible.value = true
}

function onSupporterDisableCancel() {
  supporterConfirmVisible.value = false
  supporterModel.value = supporterEnabled.value
}

async function onSupporterDisableConfirm() {
  if (saving.value) return
  supporterConfirmVisible.value = false
  await commitSupporterEnabled(false)
}

const ancestorList = computed<AncestorOrganization[]>(() => props.ancestors ?? [])

// CMP-260907-0852: ここに表示している組織名・所在地を、この場で直せるようにする。
// 従来この画面の唯一の「編集」ボタンは拡張プロフィール（ホームページURL・理念・役員等）へ
// 飛ぶもので、表示項目と行き先が食い違っていた。
const showBasicInfoEdit = ref(false)
</script>

<template>
  <div class="mt-4 flex items-center justify-between">
    <h3 class="text-base font-semibold text-surface-700 dark:text-surface-200">
      {{ t('organization.basicInfoEdit.sectionTitle') }}
    </h3>
    <Button
      v-if="isAdmin"
      :label="t('button.edit')"
      icon="pi pi-pencil"
      size="small"
      text
      data-testid="org-basic-info-edit-button"
      @click="showBasicInfoEdit = true"
    />
  </div>

  <OrgBasicInfoEditDialog
    v-model:visible="showBasicInfoEdit"
    :org-id="org.id"
    :org="org"
    @saved="emit('updated')"
  />

  <div class="mt-4 grid grid-cols-1 gap-6 md:grid-cols-2">
    <div class="space-y-4">
      <div>
        <label class="text-sm font-medium text-gray-500">{{ t('organization.basicInfoEdit.name') }}</label>
        <p class="mt-1">
          {{ org.basicInfo?.name }}
        </p>
      </div>
      <div v-if="org.basicInfo?.nameKana">
        <label class="text-sm font-medium text-gray-500">{{ t('organization.basicInfoEdit.nameKana') }}</label>
        <p class="mt-1">
          {{ org.basicInfo?.nameKana }}
        </p>
      </div>
      <div v-if="org.basicInfo?.nickname1">
        <label class="text-sm font-medium text-gray-500">{{ t('organization.basicInfoEdit.nickname1') }}</label>
        <p class="mt-1">
          {{ org.basicInfo?.nickname1 }}
        </p>
      </div>
      <div v-if="org.basicInfo?.nickname2">
        <label class="text-sm font-medium text-gray-500">{{ t('organization.basicInfoEdit.nickname2') }}</label>
        <p class="mt-1">
          {{ org.basicInfo?.nickname2 }}
        </p>
      </div>
    </div>
    <div class="space-y-4">
      <div v-if="ancestorList.length > 0">
        <label class="text-sm font-medium text-gray-500">{{ t('organization.parent_chain') }}</label>
        <ul class="mt-1 space-y-1" data-testid="org-info-parent-chain">
          <li
            v-for="ancestor in ancestorList"
            :key="ancestor.id"
            class="flex items-center gap-2"
          >
            <i class="pi pi-chevron-right text-xs text-surface-400" aria-hidden="true" />
            <span
              v-if="ancestor.hidden"
              class="inline-flex items-center gap-1 rounded bg-surface-200 px-2 py-0.5 text-xs text-surface-500 dark:bg-surface-700 dark:text-surface-400"
            >
              <i class="pi pi-lock text-xs" />
              {{ t('organization.hidden_org') }}
            </span>
            <NuxtLink
              v-else
              :to="ancestor.slug ? `/organizations/${ancestor.slug}` : undefined"
              class="hover:text-primary hover:underline"
            >
              {{ ancestor.nickname1 || ancestor.name }}
            </NuxtLink>
          </li>
        </ul>
      </div>
      <div>
        <label class="text-sm font-medium text-gray-500">{{ t('teamDetail.location') }}</label>
        <p class="mt-1">
          {{ [org.location?.prefecture, org.location?.city].filter(Boolean).join(' ') || t('teamDetail.unset') }}
        </p>
      </div>
      <div>
        <label class="text-sm font-medium text-gray-500">{{ t('scope_settings.visibility.label') }}</label>
        <p class="mt-1" data-testid="org-visibility-current">
          {{ visibilityLabel }}
        </p>
      </div>
      <div
        v-if="canManageScope"
        class="rounded-lg border border-surface-200 p-4 dark:border-surface-700"
        data-testid="org-visibility-section"
      >
        <label for="org-visibility-select" class="text-sm font-medium text-gray-500">
          {{ t('scope_settings.visibility.label') }}
        </label>
        <Select
          v-model="selectedVisibility"
          input-id="org-visibility-select"
          :options="visibilityOptions"
          option-label="label"
          option-value="value"
          class="mt-2 w-full"
          :disabled="editDisabled || visibilityConfirmVisible"
          data-testid="org-visibility-select"
        />
        <Button
          class="mt-2"
          size="small"
          :label="t('scope_settings.visibility.save')"
          :loading="saving"
          :disabled="!visibilityChanged || editDisabled"
          data-testid="org-visibility-save"
          @click="onVisibilitySave"
        />
      </div>
      <div>
        <label class="text-sm font-medium text-gray-500">{{ t('teamDetail.memberCount') }}</label>
        <p class="mt-1" data-testid="org-member-count">
          {{ t('scope_settings.memberCount', { count: org.metadata?.memberCount ?? 0 }, org.metadata?.memberCount ?? 0) }}
        </p>
      </div>
      <div>
        <label class="text-sm font-medium text-gray-500">{{ t('scope_settings.supporter.label') }}</label>
        <p class="mt-1" data-testid="org-supporter-enabled-current">
          {{ supporterEnabled ? t('scope_settings.supporter.enabled') : t('scope_settings.supporter.disabled') }}
        </p>
        <!-- 先行リリースの範囲外（閉鎖・未取得・取得失敗）では操作欄を出さない。表示行は残す -->
        <ToggleSwitch
          v-if="canManageScope && extendedScopeOpen"
          class="mt-2"
          :model-value="supporterModel"
          :disabled="editDisabled"
          :aria-label="t('scope_settings.supporter.label')"
          data-testid="org-supporter-enabled-toggle"
          @update:model-value="onSupporterToggle"
        />
        <p
          v-if="org.visibility?.visibility === 'PRIVATE'"
          class="mt-1 text-xs text-gray-500 dark:text-gray-400"
          data-testid="org-supporter-restricted-entry-notice"
        >
          {{ t('scope_settings.supporter.restrictedEntryNoticeOrg') }}
        </p>
      </div>
      <div
        v-if="reloadLock.showFailure.value"
        class="rounded-lg border border-amber-300 bg-amber-50 p-3 text-sm text-amber-800 dark:border-amber-700 dark:bg-amber-900/30 dark:text-amber-200"
        role="alert"
        data-testid="org-detail-reload-failed"
      >
        <p>
          {{ reloadLock.reason.value === 'conflict' ? t('scope_settings.reloadFailedAfterConflict') : t('scope_settings.savedButReloadFailed') }}
        </p>
        <Button
          class="mt-2"
          size="small"
          outlined
          :label="t('scope_settings.reloadRetry')"
          data-testid="org-detail-reload-retry"
          @click="reloadLock.retry()"
        />
      </div>
      <div v-if="org.description">
        <label class="text-sm font-medium text-gray-500">{{ t('teamDetail.description') }}</label>
        <p class="mt-1 whitespace-pre-wrap">
          {{ org.description }}
        </p>
      </div>
    </div>
  </div>
  <Dialog
    v-model:visible="visibilityConfirmVisible"
    modal
    :header="toPrivate ? t('scope_settings.visibility.confirmToPrivate.title') : t('scope_settings.visibility.confirmToPublic.title')"
    :style="{ width: 'min(32rem, calc(100vw - 2rem))' }"
    data-testid="org-visibility-confirm-dialog"
    @update:visible="(v: boolean) => { if (!v) onVisibilityCancel() }"
  >
    <p class="text-sm">
      {{ toPrivate ? t('scope_settings.visibility.confirmToPrivate.body') : t('scope_settings.visibility.confirmToPublic.body') }}
    </p>
    <template #footer>
      <Button
        :label="t('button.cancel')"
        text
        :disabled="saving"
        data-testid="org-visibility-cancel"
        @click="onVisibilityCancel"
      />
      <Button
        :label="t('scope_settings.visibility.save')"
        :loading="saving"
        :disabled="saving"
        data-testid="org-visibility-confirm"
        @click="onVisibilityConfirm"
      />
    </template>
  </Dialog>

  <Dialog
    v-model:visible="supporterConfirmVisible"
    modal
    :header="t('scope_settings.supporter.disableConfirm.title')"
    :style="{ width: 'min(32rem, calc(100vw - 2rem))' }"
    data-testid="org-supporter-disable-confirm-dialog"
    @update:visible="(v: boolean) => { if (!v) onSupporterDisableCancel() }"
  >
    <p class="text-sm">
      {{ t('scope_settings.supporter.disableConfirm.body') }}
    </p>
    <template #footer>
      <Button
        :label="t('button.cancel')"
        text
        :disabled="saving"
        data-testid="org-supporter-disable-cancel"
        @click="onSupporterDisableCancel"
      />
      <Button
        :label="t('scope_settings.supporter.disableConfirm.title')"
        severity="danger"
        :loading="saving"
        :disabled="saving"
        data-testid="org-supporter-disable-confirm"
        @click="onSupporterDisableConfirm"
      />
    </template>
  </Dialog>

  <OrgExtendedProfileDisplay
    :org-id="org.id"
    :is-admin-or-deputy="isAdmin"
  />
</template>
