<script setup lang="ts">
import type { ScopeDefault } from '~/types/seal'

definePageMeta({ middleware: 'auth' })

const { t } = useI18n()
const showDeletionPreviewDialog = ref(false)
const deletionPreviewDialogRef = ref<{ reloadPreview: () => Promise<void> } | null>(null)
const api = useApi()
const notification = useNotification()

async function handleDeleteAccount(currentPassword: string | null) {
  try {
    await api('/api/v1/users/me', {
      method: 'DELETE',
      body: { currentPassword: currentPassword ?? null },
    })
    notification.success(t('settings.delete_account.delete_success'))
    authStore.logout()
    setTimeout(() => navigateTo('/login'), 2000)
  } catch (err) {
    // 柱①「ADMINゼロ根治」§14: 唯一ADMINスコープが残っている場合、BE は 409 GDPR_011 を返す。
    // 握りつぶさず、退会プレビューダイアログを開き直して後任指名・アーカイブの導線を再提示する。
    const code = (err as { data?: { error?: { code?: string } } })?.data?.error?.code
    if (code === 'GDPR_011') {
      notification.error(t('settings.delete_account.gdpr_011_error'))
      showDeletionPreviewDialog.value = true
      await deletionPreviewDialogRef.value?.reloadPreview()
      return
    }
    notification.error(t('settings.delete_account.delete_error'))
  }
}

const authStore = useAuthStore()
const appearanceStore = useAppearanceStore()

const loading = ref(true)
// SSR/CSR 初期マークアップを一致させるためのマウントフラグ。
// SSR では authStore.user が未復元で userId が undefined になるため、
// マウント前は全コンテンツをローディング表示に統一して Hydration mismatch を防ぐ。
const isMounted = ref(false)
const userId = computed(() => authStore.user?.id)

const {
  profile,
  savingProfile,
  emailForm,
  submittingEmail,
  emailSent,
  canSubmitEmail,
  passwordForm,
  submittingPassword,
  redirecting,
  passwordError,
  canSubmitPassword,
  savingLocale,
  loadProfile,
  saveProfile,
  uploadAvatar,
  saveLocale,
  handleEmailChange,
  handlePasswordChange,
} = useAccountProfile()

const {
  sessions,
  credentials,
  renameDialog,
  newDeviceName,
  loginHistory,
  loginHistoryNextCursor,
  loginHistoryHasNext,
  loadingMoreHistory,
  loadSecurity,
  loadLoginHistory,
  handleRevokeSession,
  handleRevokeAllSessions,
  handleDeleteCredential,
  openRenameDialog,
  handleRenameCredential,
  isRegisteringPasskey,
  registerDialog,
  newPasskeyName,
  startPasskeyRegister,
  handlePasskeyRegister,
  passkeyReauth,
} = useAccountSecurity()

const {
  oauthProviders,
  lineStatus,
  lineLoadState,
  loadLinkedAccounts,
  handleUnlinkOAuth,
  handleUnlinkLine,
  handleLinkOAuth,
} = useAccountLinkedAccounts()

const {
  memberCards,
  selectedCard,
  memberCardActiveTab,
  loadMemberCards,
  handleSuspendCard,
  handleReactivateCard,
  handleSelectCard,
} = useAccountMemberCards()

const {
  socialProfiles,
  showSocialDialog,
  editingSocialProfile,
  socialForm,
  loadSocialProfiles,
  openCreateSocial,
  openEditSocial,
  saveSocial,
  handleDeleteSocial,
} = useAccountSocialProfile()

const {
  seals,
  scopeDefaults,
  regeneratingSeals,
  sealActiveTab,
  loadSeals,
  handleRegenerateSeals,
  handleSaveDefaults,
} = useAccountSeals()

const { gcalStatus, loadGcal } = useAccountGcal()

onMounted(async () => {
  isMounted.value = true
  await Promise.allSettled([
    loadProfile(),
    loadSecurity(),
    loadLinkedAccounts(),
    loadLoginHistory(),
    loadMemberCards(),
    loadSocialProfiles(),
    loadSeals(userId.value),
    loadGcal(),
    appearanceStore.loadFromServer(),
  ])
  loading.value = false
})
</script>

<template>
  <div class="mx-auto max-w-2xl">
    <!-- パスワード変更後のリダイレクト中オーバーレイ（フェードイン表示） -->
    <Teleport to="body">
      <Transition name="fade">
        <div
          v-if="redirecting"
          class="fixed inset-0 z-[9999] flex flex-col items-center justify-center gap-4 bg-surface-0 dark:bg-surface-900"
        >
          <LoadingBounce />
          <p class="text-sm font-medium text-surface-600 dark:text-surface-300">
            {{ $t('settings.password.redirecting') }}
          </p>
        </div>
      </Transition>
    </Teleport>

    <PageHeader :title="$t('settings.account.page_title')" />

    <PageLoading v-if="!isMounted || loading" />

    <div v-else class="fade-in space-y-8">
      <SettingsProfileSection
        v-model:profile="profile"
        :saving-profile="savingProfile"
        @save="saveProfile"
        @upload-avatar="uploadAvatar"
      />

      <SettingsEmailSection
        v-model:email-form="emailForm"
        :current-email="profile.email"
        :submitting-email="submittingEmail"
        :email-sent="emailSent"
        :can-submit-email="canSubmitEmail"
        @submit="handleEmailChange"
      />

      <SettingsPasswordSection
        v-model:password-form="passwordForm"
        :has-password="profile.hasPassword"
        :submitting-password="submittingPassword || redirecting"
        :can-submit-password="canSubmitPassword"
        :password-error="passwordError"
        @submit="handlePasswordChange"
      />

      <SettingsLocaleSection
        v-model:profile="profile"
        :saving-locale="savingLocale"
        @save="saveLocale"
      />

      <SettingsAppearanceSection />

      <SectionCard :title="$t('settings.account.notification_settings')">
        <NotificationPreferences />
      </SectionCard>

      <SettingsTwoFactorSection :has-password="profile.hasPassword" />

      <SettingsSecuritySection
        v-model:rename-dialog="renameDialog"
        v-model:new-device-name="newDeviceName"
        v-model:register-dialog="registerDialog"
        v-model:new-passkey-name="newPasskeyName"
        :is-registering-passkey="isRegisteringPasskey"
        :sessions="sessions"
        :credentials="credentials"
        @revoke-session="handleRevokeSession"
        @revoke-all-sessions="handleRevokeAllSessions"
        @delete-credential="handleDeleteCredential"
        @open-rename-dialog="openRenameDialog"
        @rename-credential="handleRenameCredential"
        @passkey-register-start="startPasskeyRegister"
        @passkey-register="handlePasskeyRegister"
      />

      <SettingsPasskeyReauthRetryDialog
        :visible="passkeyReauth.retryVisible.value"
        :leftover-note="passkeyReauth.retryLeftoverNote.value"
        @retry="passkeyReauth.confirmRetry"
        @update:visible="passkeyReauth.onRetryVisibleChange"
      />

      <!-- パスキー登録・削除の前の本人確認（パスキー保有者は OS の認証ダイアログで済むため出ない） -->
      <SettingsPasskeyReauthDialog
        :visible="passkeyReauth.dialogVisible.value"
        :method="passkeyReauth.dialogMethod.value"
        :busy="passkeyReauth.busy.value"
        :error-message="passkeyReauth.errorMessage.value"
        :reauth-email="passkeyReauth.reauthEmail.value"
        :two-fa-method="passkeyReauth.twoFaMethod.value"
        @submit="passkeyReauth.submit"
        @send-email="passkeyReauth.sendEmail"
        @update:visible="passkeyReauth.onDialogVisibleChange"
      />

      <SettingsLinkedAccountsSection
        :oauth-providers="oauthProviders"
        :line-status="lineStatus"
        :line-load-state="lineLoadState"
        @unlink-o-auth="handleUnlinkOAuth"
        @unlink-line="handleUnlinkLine"
        @link-o-auth="handleLinkOAuth"
      />

      <SettingsMemberCardSection
        v-model:member-card-active-tab="memberCardActiveTab"
        :member-cards="memberCards"
        :selected-card="selectedCard"
        @select-card="handleSelectCard"
        @suspend-card="handleSuspendCard"
        @reactivate-card="handleReactivateCard"
      />

      <SettingsSocialProfileSection
        v-model:show-social-dialog="showSocialDialog"
        v-model:social-form="socialForm"
        :social-profiles="socialProfiles"
        :editing-social-profile="editingSocialProfile"
        @create-social="openCreateSocial"
        @edit-social="openEditSocial"
        @delete-social="handleDeleteSocial"
        @save-social="saveSocial"
      />

      <SettingsSealSection
        v-model:seal-active-tab="sealActiveTab"
        :seals="seals"
        :scope-defaults="scopeDefaults"
        :regenerating-seals="regeneratingSeals"
        :user-id="userId"
        @regenerate-seals="handleRegenerateSeals(userId)"
        @save-defaults="(defaults: ScopeDefault[]) => handleSaveDefaults(userId, defaults)"
      />

      <SettingsLoginHistorySection
        :login-history="loginHistory"
        :login-history-has-next="loginHistoryHasNext"
        :loading-more-history="loadingMoreHistory"
        :login-history-next-cursor="loginHistoryNextCursor"
        @load-more="loadLoginHistory"
      />

      <SettingsGcalSection :gcal-status="gcalStatus" />

      <SettingsDataExportSection />

      <SettingsDeleteAccountSection @show-deletion-preview="showDeletionPreviewDialog = true" />

      <SettingsDeletionPreviewDialog
        ref="deletionPreviewDialogRef"
        v-model:visible="showDeletionPreviewDialog"
        :has-password="profile.hasPassword"
        @confirmed="handleDeleteAccount"
      />
    </div>
  </div>
</template>
