<script setup lang="ts">
import { useShiftBudgetAdminAccess } from '~/composables/shift/useShiftBudgetAdminAccess'
import { useShiftBudgetViewGuard } from '~/composables/shift/useShiftBudgetViewGuard'
import type { AlertResponse } from '~/types/shiftBudget'
import {
  parseAlertAlreadyAcknowledged,
  type AlertAlreadyAcknowledgedInfo,
} from '~/utils/shiftBudgetAlertError'

/**
 * F08.7 Phase 10-γ: 警告履歴一覧 (`/admin/shift-budget/alerts`)。
 *
 * <p>設計書 §6.2.5 / §7.5 に準拠。未承認警告を上に表示し、承認応答ボタンを提供する。</p>
 *
 * <p>確認済みの警告への確認は BE が 409（SHIFT_BUDGET_033）で拒否する。その場合は既存の確認者・時刻を
 * 示して上書きするかを確認し、上書きを選んだときだけ overwrite: true で再送する（CMP-260910-1607 ③）。</p>
 *
 * <p>権限:</p>
 * <ul>
 *   <li>BUDGET_VIEW: 一覧閲覧</li>
 *   <li>BUDGET_ADMIN: 承認応答（バックエンドが権限不足時 403）</li>
 * </ul>
 */
definePageMeta({ middleware: 'auth' })

const { t } = useI18n()
const { formatDateTime } = useDatetime()
const scopeStore = useScopeStore()
const notification = useNotification()
const api = useShiftBudgetApi()

// ストアの組織 ID は数値 ID（文字列）。BE のヘッダ X-Organization-Id は数値のみ受けるため number で扱う（CMP-261126-1100）
const organizationId = computed(() => {
  if (scopeStore.current.type !== 'organization') return null
  const id = Number(scopeStore.current.id)
  return Number.isSafeInteger(id) && id > 0 ? id : null
})

// 入口ガード（CMP-261121-2127）。BE の閲覧系 API と同じく「組織に在籍し BUDGET_VIEW を持つ」利用者だけを通す
// （組織の ADMIN / DEPUTY_ADMIN というロールでは判定しない）。判定が通るまで API を呼ばず本文も出さない。
// 組織スコープ以外は対象外で、ページ自身の「組織を選択」案内に任せる。
const budgetAccess = useShiftBudgetAdminAccess()
/**
 * 予算の管理操作（BUDGET_ADMIN）を出してよいかの判定。
 * BE は権限が無ければ 403 を返す（その防御は外していない）。ここでは弾かれる操作を
 * そもそも画面に出さないために使う。CMP-260913-1251。
 */
const { canManageBudget } = budgetAccess
const { ready } = useShiftBudgetViewGuard(budgetAccess)


const alerts = ref<AlertResponse[]>([])
const loading = ref(false)
/** 取得の失敗。空配列のまま空状態・KPI 0 件に化けさせないために保持する。 */
const loadError = ref<unknown>(null)
const loadFailed = ref(false)
const page = ref(0)
const pageSize = ref(20)

const ackDialogVisible = ref(false)
const ackTarget = ref<AlertResponse | null>(null)
const ackComment = ref('')
/** 確認操作の送信中。二重送信（同時に 2 回の確認）を防ぐ。 */
const ackSubmitting = ref(false)
/** 「確認済み」409 を受けたときの上書き確認ダイアログ。 */
const overwriteDialogVisible = ref(false)
const alreadyAcknowledged = ref<AlertAlreadyAcknowledgedInfo | null>(null)

async function load() {
  // 入口ガードの判定が通るまで API を呼ばない。
  if (!ready.value) return
  if (!organizationId.value) {
    alerts.value = []
    return
  }
  loading.value = true
  loadFailed.value = false
  loadError.value = null
  try {
    alerts.value = await api.listAlerts(organizationId.value, page.value, pageSize.value)
  }
  catch (error) {
    alerts.value = []
    loadError.value = error
    loadFailed.value = true
    notification.error(t('shiftBudget.alert.loadError'))
  }
  finally {
    loading.value = false
  }
}

function openAcknowledge(alert: AlertResponse) {
  ackTarget.value = alert
  ackComment.value = ''
  ackDialogVisible.value = true
}

async function submitAcknowledge(overwrite: boolean) {
  if (ackSubmitting.value || !ackTarget.value || !organizationId.value) return
  ackSubmitting.value = true
  try {
    await api.acknowledgeAlert(organizationId.value, ackTarget.value.id, {
      comment: ackComment.value || null,
      ...(overwrite ? { overwrite: true } : {}),
    })
    notification.success(t('shiftBudget.alert.acknowledgeSuccess'))
    ackDialogVisible.value = false
    overwriteDialogVisible.value = false
    alreadyAcknowledged.value = null
    ackTarget.value = null
    await load()
  }
  catch (error) {
    const already = parseAlertAlreadyAcknowledged(error)
    if (already) {
      // 先に別の管理者が確認済み。黙って上書きせず、確認者・時刻を見せて上書きするかを尋ねる。
      alreadyAcknowledged.value = already
      ackDialogVisible.value = false
      overwriteDialogVisible.value = true
    }
    else {
      notification.error(t('shiftBudget.alert.acknowledgeError'))
    }
  }
  finally {
    ackSubmitting.value = false
  }
}

function confirmAcknowledge() {
  return submitAcknowledge(false)
}

function confirmOverwrite() {
  return submitAcknowledge(true)
}

/** 上書きを取りやめる。他の管理者の確認結果を反映するため一覧を取り直す。 */
async function cancelOverwrite() {
  overwriteDialogVisible.value = false
  alreadyAcknowledged.value = null
  ackTarget.value = null
  await load()
}

const overwriteMessage = computed(() => {
  const info = alreadyAcknowledged.value
  if (!info) return ''
  return t('shiftBudget.alert.alreadyAcknowledgedConfirm', {
    name: info.acknowledgedByName ?? t('shiftBudget.alert.unknownAcknowledger'),
    time: info.acknowledgedAt ? formatDateTime(info.acknowledgedAt) : '-',
  })
})

watch(organizationId, () => {
  load()
})
whenAdminGuardReady(ready, load)
</script>

<template>
  <div v-if="ready" class="mx-auto max-w-7xl">
    <PageHeader :title="t('shiftBudget.alert.title')" />

    <Message v-if="!organizationId" severity="warn" :closable="false" class="mb-4">
      {{ t('shiftBudget.scope.selectOrganization') }}
    </Message>

    <PageLoading v-else-if="loading" />

    <DashboardErrorState
      v-else-if="loadFailed"
      :error="loadError"
      testid="shift-budget-alerts-error-state"
      @retry="load"
    />

    <ThresholdAlertList v-else :alerts="alerts" :can-acknowledge="canManageBudget" @acknowledge="openAcknowledge" />

    <Dialog
      v-model:visible="ackDialogVisible"
      :header="t('shiftBudget.alert.acknowledge')"
      :style="{ width: '500px' }"
      :closable="!ackSubmitting"
      :close-on-escape="!ackSubmitting"
      modal
    >
      <div v-if="ackTarget" class="flex flex-col gap-4">
        <Message severity="info" :closable="false">
          {{ t('shiftBudget.alert.acknowledgeConfirm', { id: ackTarget.id }) }}
        </Message>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('shiftBudget.alert.comment') }}</label>
          <Textarea
            v-model="ackComment"
            rows="3"
            class="w-full"
            :placeholder="t('shiftBudget.alert.commentPlaceholder')"
            :maxlength="500"
          />
        </div>
      </div>
      <template #footer>
        <div class="flex justify-end gap-2">
          <Button
            :label="t('shiftBudget.allocation.form.cancel')"
            severity="secondary"
            :disabled="ackSubmitting"
            data-testid="alert-acknowledge-cancel"
            @click="ackDialogVisible = false"
          />
          <Button
            :label="t('shiftBudget.alert.acknowledge')"
            :loading="ackSubmitting"
            :disabled="ackSubmitting"
            data-testid="alert-acknowledge-submit"
            @click="confirmAcknowledge"
          />
        </div>
      </template>
    </Dialog>

    <Dialog
      v-model:visible="overwriteDialogVisible"
      :header="t('shiftBudget.alert.alreadyAcknowledgedHeader')"
      :style="{ width: '500px' }"
      :closable="false"
      :close-on-escape="false"
      modal
    >
      <Message severity="warn" :closable="false" data-testid="alert-overwrite-message">
        {{ overwriteMessage }}
      </Message>
      <template #footer>
        <div class="flex justify-end gap-2">
          <Button
            :label="t('shiftBudget.allocation.form.cancel')"
            severity="secondary"
            :disabled="ackSubmitting"
            data-testid="alert-overwrite-cancel"
            @click="cancelOverwrite"
          />
          <Button
            :label="t('shiftBudget.alert.overwrite')"
            :loading="ackSubmitting"
            :disabled="ackSubmitting"
            data-testid="alert-overwrite-submit"
            @click="confirmOverwrite"
          />
        </div>
      </template>
    </Dialog>
  </div>
</template>
