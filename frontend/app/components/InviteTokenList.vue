<script setup lang="ts">
const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  /** メンバー限定（MEMBERS_AND_ABOVE）のチームか。true ならサポーター招待を選べない（CMP-261124-0159）。 */
  membersOnly?: boolean
}>()

/** 一覧の 1 行。平文トークンは持たない（サーバーにはハッシュしか残らず、再表示できない）。 */
interface InviteToken {
  id: number
  roleName: string
  expiresAt: string | null
  maxUses: number | null
  usedCount: number
  revokedAt: string | null
  createdAt: string
}

const { t } = useI18n()
const api = useApi()
const { downloadInviteTokenPdf } = useInviteTokenApi()
const notification = useNotification()
const { formatDateTime, formatDateTimeSeconds } = useDatetime()
const confirm = useConfirm()
const tokens = ref<InviteToken[]>([])
const loading = ref(false)
const showCreateDialog = ref(false)
/** 先行リリースの範囲外（閉鎖・未取得・取得失敗）ではサポーター招待を出さない（BE は 403 FEATURE_GATE_001）。 */
const extendedScopeOpen = useExtendedScopeOpen()

// 発行直後にだけ保持する平文。画面のメモリ上だけで扱い、ダイアログを閉じたら破棄する（保存領域には書かない）。
const issuedToken = ref<string | null>(null)
const showIssuedDialog = ref(false)
const pdfLoading = ref(false)

const issuedUrl = computed(() =>
  issuedToken.value ? `${window.location.origin}/invite/${issuedToken.value}` : '',
)

/** ダイアログを閉じたら平文を破棄する（二度と表示できない）。 */
function onIssuedVisibleChange(open: boolean) {
  showIssuedDialog.value = open
  if (!open) issuedToken.value = null
}

// 作成フォーム
const newToken = ref({
  roleId: 4, // MEMBER default
  expiresIn: '7d' as string | null,
  maxUses: null as number | null,
})

const expiresOptions = computed(() => [
  { label: t('inviteToken.oneDay'), value: '1d' },
  { label: t('inviteToken.sevenDays'), value: '7d' },
  { label: t('inviteToken.thirtyDays'), value: '30d' },
  { label: t('inviteToken.ninetyDays'), value: '90d' },
  { label: t('inviteToken.never'), value: null },
])

// 共有招待で付与できるのは MEMBER / SUPPORTER だけ（BE は他のロールを 422 ROLE_009 で拒否する。CMP-261124-0157）
// メンバー限定のチームでは SUPPORTER を出さない（BE は 403 TEAM_073 で拒否する）。
const supporterSelectable = computed(() => !props.membersOnly && extendedScopeOpen.value)
const roleOptions = computed(() => [
  { label: t('role.MEMBER'), value: 4 },
  ...(supporterSelectable.value ? [{ label: t('role.SUPPORTER'), value: 5 }] : []),
])

// 選んだ後に選べなくなった（閉鎖・メンバー限定化）ら、既定の MEMBER に戻す（作成要求に載せない）
watch(supporterSelectable, (selectable) => {
  if (!selectable && newToken.value.roleId === 5) newToken.value.roleId = 4
})

async function loadTokens() {
  loading.value = true
  try {
    const base = props.scopeType === 'team' ? 'teams' : 'organizations'
    const response = await api<{ data: InviteToken[] }>(
      `/api/v1/${base}/${props.scopeId}/invite-tokens`
    )
    tokens.value = response.data
  }
  catch {
    tokens.value = []
  }
  finally {
    loading.value = false
  }
}

async function createToken() {
  try {
    const base = props.scopeType === 'team' ? 'teams' : 'organizations'
    const response = await api<{ data: { token: string } }>(
      `/api/v1/${base}/${props.scopeId}/invite-tokens`,
      {
        method: 'POST',
        body: newToken.value,
      },
    )
    notification.success(t('inviteToken.createSuccess'))
    showCreateDialog.value = false
    newToken.value = { roleId: 4, expiresIn: '7d', maxUses: null }
    // 平文は発行応答にしか載らない。ここで一度だけ見せる。
    issuedToken.value = response.data.token
    showIssuedDialog.value = true
    await loadTokens()
  }
  catch (error) {
    // TEAM_073（メンバー限定のチームにサポーターは追加できない）は BE の文言をそのまま出す。
    const apiError = (error as { data?: { error?: { code?: string, message?: string } } } | null)?.data?.error
    notification.error(apiError?.code === 'TEAM_073' && apiError.message ? apiError.message : t('inviteToken.createError'))
  }
}

/** 無効化の確認は PrimeVue ConfirmDialog（app.vue 設置）で行い、承諾時のみ DELETE する。 */
function revokeToken(tokenId: number) {
  confirm.require({
    message: t('inviteToken.revokeConfirm'),
    header: t('inviteToken.revoke'),
    icon: 'pi pi-exclamation-triangle',
    acceptClass: 'p-button-danger',
    acceptLabel: t('inviteToken.revoke'),
    rejectLabel: t('button.cancel'),
    accept: () => doRevokeToken(tokenId),
  })
}

async function doRevokeToken(tokenId: number) {
  try {
    const base = props.scopeType === 'team' ? 'teams' : 'organizations'
    await api(`/api/v1/${base}/${props.scopeId}/invite-tokens/${tokenId}`, { method: 'DELETE' })
    notification.success(t('inviteToken.revokeSuccess'))
    await loadTokens()
  }
  catch {
    notification.error(t('inviteToken.revokeError'))
  }
}

async function downloadQrPdf() {
  const plaintext = issuedToken.value
  if (!plaintext) return
  pdfLoading.value = true
  try {
    const response = await downloadInviteTokenPdf(props.scopeType, props.scopeId, plaintext)
    const url = URL.createObjectURL(response)
    const a = document.createElement('a')
    a.href = url
    a.download = ''
    a.click()
    URL.revokeObjectURL(url)
  }
  catch {
    notification.error(t('inviteToken.printQrPdfError'))
  }
  finally {
    pdfLoading.value = false
  }
}

function isExpired(token: InviteToken): boolean {
  if (token.revokedAt) return true
  if (token.expiresAt && new Date(token.expiresAt) < new Date()) return true
  if (token.maxUses && token.usedCount >= token.maxUses) return true
  return false
}

function formatTokenDate(dateStr: string | null): string {
  if (!dateStr) return t('inviteToken.never')
  return formatDateTime(dateStr)
}

/** 発行日時は秒まで出す（同じ分に作ったリンクを一覧で見分けるため）。 */
function formatIssuedAt(dateStr: string): string {
  return formatDateTimeSeconds(dateStr)
}

onMounted(() => loadTokens())
</script>

<template>
  <div class="min-w-0 max-w-full">
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2" data-testid="invite-token-header">
      <h3 class="text-lg font-semibold">{{ t('inviteToken.title') }}</h3>
      <Button
        :label="t('inviteToken.createNew')"
        class="!min-h-11 !min-w-11 shrink-0 whitespace-nowrap"
        icon="pi pi-plus"
        size="small"
        @click="showCreateDialog = true"
      />
    </div>

    <!-- 発行済みリンクはサーバーにハッシュしか残らないため、一覧からコピー・QR-PDF はできない。 -->
    <p class="mb-1 text-sm text-surface-500">{{ t('secret_token.list.not_shown_hint') }}</p>
    <!-- 見分けがつかない行は作成日時で区別する。失くしたら再発行、不要な古いリンクは × で無効にする。 -->
    <p class="mb-2 text-sm text-surface-500" data-testid="invite-token-links-hint">
      {{ t('secret_token.list.links_hint') }}
    </p>

    <!-- 操作列（無効化 ×）は先頭に置く。frozen にすると 390px 幅で他列に重なり、末尾だと横スクロールの外に隠れるため。 -->
    <DataTable
      :value="tokens"
      :loading="loading"
      data-key="id"
      class="max-w-full"
      table-class="min-w-[640px] sm:min-w-[800px]"
      scrollable
    >
      <Column
        :header="t('label.actions')"
        header-class="w-[96px] whitespace-nowrap"
        body-class="w-[96px]"
      >
        <template #body="{ data }">
          <div class="flex flex-wrap gap-1">
            <Button
              v-if="!isExpired(data)"
              v-tooltip.top="t('inviteToken.revoke')"
              :aria-label="t('inviteToken.revoke')"
              class="!min-h-11 !min-w-11 shrink-0"
              icon="pi pi-times"
              severity="danger"
              text
              rounded
              size="small"
              @click="revokeToken(data.id)"
            />
          </div>
        </template>
      </Column>
      <Column :header="t('inviteToken.role')" style="width: 120px">
        <template #body="{ data }">
          <RoleBadge :role="data.roleName" />
        </template>
      </Column>
      <Column :header="t('inviteToken.expiry')" style="width: 120px">
        <template #body="{ data }">
          <span :class="{ 'text-red-500 line-through': isExpired(data) }">
            {{ formatTokenDate(data.expiresAt) }}
          </span>
        </template>
      </Column>
      <Column :header="t('inviteToken.uses')" style="width: 120px">
        <template #body="{ data }"> {{ data.usedCount }} / {{ data.maxUses ?? '∞' }} </template>
      </Column>
      <Column :header="t('secret_token.list.created_at')" style="width: 180px">
        <template #body="{ data }">
          <span class="whitespace-nowrap">{{ formatIssuedAt(data.createdAt) }}</span>
        </template>
      </Column>
      <template #empty>
        <div v-if="!loading" class="p-4 text-center text-surface-500">
          {{ t('inviteToken.empty') }}
        </div>
      </template>
    </DataTable>

    <!-- 発行直後にだけ平文のリンクを見せる -->
    <SecretIssuedDialog
      v-if="issuedToken"
      :visible="showIssuedDialog"
      :url="issuedUrl"
      @update:visible="onIssuedVisibleChange"
    >
      <template v-if="props.scopeType === 'team'" #actions>
        <Button
          :label="t('secret_token.issued_dialog.pdf_download')"
          icon="pi pi-file-pdf"
          class="!min-h-11 w-full whitespace-normal"
          outlined
          :loading="pdfLoading"
          @click="downloadQrPdf"
        />
      </template>
    </SecretIssuedDialog>

    <!-- 作成ダイアログ -->
    <Dialog
      v-model:visible="showCreateDialog"
      :header="t('inviteToken.createTitle')"
      :close-button-props="{ 'aria-label': t('button.close') }"
      :pt="{ pcCloseButton: { root: { class: '!min-h-11 !min-w-11' } } }"
      :style="{ width: '400px' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('inviteToken.inviteRole') }}</label>
          <p
            v-if="membersOnly"
            class="mb-2 text-xs text-surface-500 dark:text-surface-400"
            data-testid="invite-supporter-disabled"
          >
            {{ t('team_visibility.supporterInviteDisabled') }}
          </p>
          <Select
            v-model="newToken.roleId"
            :options="roleOptions"
            option-label="label"
            option-value="value"
            class="min-h-11 w-full"
            :pt="{ option: { class: 'min-h-11' } }"
          />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('inviteToken.expiry') }}</label>
          <Select
            v-model="newToken.expiresIn"
            :options="expiresOptions"
            option-label="label"
            option-value="value"
            class="min-h-11 w-full"
            :pt="{ option: { class: 'min-h-11' } }"
          />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('inviteToken.maxUses') }}</label>
          <InputNumber v-model="newToken.maxUses" :min="1" class="w-full" input-class="min-h-11" />
        </div>
      </div>
      <template #footer>
        <Button
          :label="t('button.cancel')"
          class="!min-h-11 !min-w-11"
          text
          @click="showCreateDialog = false"
        />
        <Button
          :label="t('button.create')"
          class="!min-h-11 !min-w-11"
          icon="pi pi-check"
          @click="createToken"
        />
      </template>
    </Dialog>
  </div>
</template>
