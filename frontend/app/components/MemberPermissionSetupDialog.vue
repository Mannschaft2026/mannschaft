<script setup lang="ts">
import {
  extendedScopeRejection,
  extendedScopeViewHeaders,
  fetchWithView,
  useExtendedScopeView,
  type ExtendedScopeView,
} from '~/composables/useExtendedScopeView'

interface MemberPermissionSetting {
  name: string
  enabled: boolean
  inherited?: boolean
}

interface MemberPermissionsResponse {
  permissions: MemberPermissionSetting[]
}

const props = defineProps<{
  scopeType: 'TEAM' | 'ORGANIZATION'
  scopeId?: number
  slug: string
  roleName: string | null
}>()

const api = useApi()
const { t } = useI18n()
const { success, warn, error: showError } = useNotification()
const { refreshClosure, syncClosure } = useExtendedScopeView()

const visible = ref(false)
const saving = ref(false)
const permissions = ref<MemberPermissionSetting[]>([])
/** 表示中の権限を取得したときの表示版。保存に添える。 */
const view = ref<ExtendedScopeView | null>(null)
const extendedScopeOpen = useExtendedScopeOpen()
/**
 * 注記が範囲外（料金）に触れる従来の文言を出せるか（陣 A4-7 T12）。公開フラグが開で、BE の表示版も CLOSED でないときだけ。
 * 閉鎖・未取得・取得失敗・表示版との食い違いは閉鎖用の文言にする（fail-closed）。
 */
const noteOpen = computed(() => extendedScopeOpen.value && view.value !== 'CLOSED')
const guideUrl = computed(() =>
  props.scopeType === 'TEAM'
    ? `/teams/${props.slug}/guide`
    : `/organizations/${props.slug}/guide`,
)
const dismissKey = computed(() => `member-permissions-setup:${props.scopeType}:${props.scopeId}`)
let requestId = 0

function dismiss(): void {
  visible.value = false
  sessionStorage.setItem(dismissKey.value, '1')
}

/** 既定権限を取得し、未設定（すべて継承）のときだけ案内を出す。表示版は権限と一緒に差し替える。 */
async function loadSettings(currentRequestId: number): Promise<void> {
  try {
    const response = await fetchWithView<{ data: MemberPermissionsResponse }>(
      api,
      '/api/v1/admin/member-permissions',
      { query: { scopeType: props.scopeType, scopeId: props.scopeId } },
    )
    if (currentRequestId !== requestId) return
    void syncClosure(response.view)
    const settings = response.data.data.permissions
    // 件数は固定しない。先行リリースの閉鎖中は範囲外の MANAGE_FILES を除いた 2 件、開放中は 3 件が返る。
    if (settings.length === 0 || !settings.every(setting => setting.inherited)) {
      visible.value = false
      return
    }
    permissions.value = settings.map(setting => ({ ...setting }))
    view.value = response.view
    visible.value = true
  }
  catch {
    // 初回案内の取得失敗で通常画面は塞がず、管理者へ取得失敗を知らせる。
    if (currentRequestId !== requestId) return
    visible.value = false
    showError(t('scopeGuide.setup.loadFailed'))
  }
}

async function checkInitialSetup(): Promise<void> {
  const currentRequestId = ++requestId
  visible.value = false
  permissions.value = []
  view.value = null
  if (props.roleName !== 'ADMIN' || !props.scopeId || typeof window === 'undefined') return
  if (sessionStorage.getItem(dismissKey.value) === '1') return
  await loadSettings(currentRequestId)
}

async function save(): Promise<void> {
  // 保存は GET で受け取った件数のまま送る（サーバーが閉鎖中 2 件・開放中 3 件の完全指定を検証する）。
  if (!props.scopeId || permissions.value.length === 0 || saving.value) return
  const requestedScopeType = props.scopeType
  const requestedScopeId = props.scopeId
  saving.value = true
  try {
    await api('/api/v1/admin/member-permissions', {
      method: 'PUT',
      query: { scopeType: requestedScopeType, scopeId: requestedScopeId },
      body: { permissions: permissions.value.map(({ name, enabled }) => ({ name, enabled })) },
      ...extendedScopeViewHeaders(view.value),
    })
    if (props.scopeType === requestedScopeType && props.scopeId === requestedScopeId) {
      success(t('scopeGuide.setup.saved'))
      dismiss()
    }
  }
  catch (cause) {
    if (!extendedScopeRejection(cause)) {
      showError(t('memberPermissions.saveFailed'))
      return
    }
    await refreshClosure()
    if (props.scopeType !== requestedScopeType || props.scopeId !== requestedScopeId) return
    warn(t('extended_scope.reloaded'))
    await loadSettings(++requestId)
  }
  finally {
    saving.value = false
  }
}

/**
 * 閉じた後のフォーカス復帰先。ダイアログ要素は消えるため、そのままだと body に落ちる。
 * ページ内の「メニュー」ボタン、無ければ main の先頭へ移す。
 */
function restoreFocusAfterClose(): void {
  // モバイル専用ボタンはデスクトップ幅では非表示のため、可視のときだけ復帰先にする
  const toggle = document.querySelector<HTMLElement>('[data-testid="scope-sidebar-toggle"]')
  const target = toggle && isElementVisible(toggle)
    ? toggle
    : document.querySelector<HTMLElement>('main')
  if (!target) return
  if (!target.matches('button, a[href], input, select, textarea, [tabindex]')) target.setAttribute('tabindex', '-1')
  target.focus()
}

watch(visible, (now, before) => {
  if (before && !now) nextTick(restoreFocusAfterClose)
})

watch(
  () => [props.scopeType, props.scopeId, props.slug, props.roleName] as const,
  checkInitialSetup,
)
onMounted(checkInitialSetup)
</script>

<template>
  <Dialog
    v-model:visible="visible"
    modal
    :closable="false"
    :close-on-escape="false"
    :header="t('scopeGuide.setup.title')"
    class="w-[min(95vw,34rem)]"
    data-testid="member-permission-setup"
  >
    <p class="mb-4 text-sm text-surface-600 dark:text-surface-300">
      {{ t('scopeGuide.setup.intro') }}
    </p>
    <div class="space-y-3">
      <div
        v-for="permission in permissions"
        :key="permission.name"
        class="flex min-h-11 items-center justify-between gap-3 rounded-lg border border-surface-200 p-3 dark:border-surface-700"
      >
        <div class="min-w-0">
          <p class="font-medium">{{ t(`memberPermissions.permissions.${permission.name}`) }}</p>
          <p class="text-sm text-surface-600 dark:text-surface-300">
            {{ t(`scopeGuide.setup.${permission.name}`) }}
          </p>
        </div>
        <ToggleSwitch
          v-model="permission.enabled"
          class="shrink-0"
          :disabled="saving"
          :aria-label="t(`memberPermissions.permissions.${permission.name}`)"
        />
      </div>
    </div>
    <p class="mt-4 text-sm text-surface-600 dark:text-surface-300" data-testid="member-permission-setup-note">
      {{ noteOpen ? t('scopeGuide.setup.note') : t('scopeGuide.setup.note_closed') }}
      <NuxtLink :to="guideUrl" class="ml-1 text-primary underline" @click="dismiss">
        {{ t('scopeGuide.setup.guideLink') }}
      </NuxtLink>
    </p>
    <template #footer>
      <!-- 初期フォーカスは非破壊な「あとで決める」（Enter 一発で権限を確定させない）。PrimeVue Dialog は [autofocus] にフォーカスする -->
      <!-- de の長い文言が単語途中で折れないよう、フッターは折返し可・ボタンは改行しない -->
      <div class="flex w-full flex-wrap justify-end gap-2" data-testid="member-permission-setup-footer">
        <Button
          :label="t('scopeGuide.setup.later')"
          class="shrink-0 whitespace-nowrap"
          text
          :disabled="saving"
          autofocus
          data-testid="member-permission-setup-later"
          @click="dismiss"
        />
        <Button
          :label="t('scopeGuide.setup.save')"
          class="shrink-0 whitespace-nowrap"
          icon="pi pi-check"
          :loading="saving"
          @click="save"
        />
      </div>
    </template>
  </Dialog>
</template>
