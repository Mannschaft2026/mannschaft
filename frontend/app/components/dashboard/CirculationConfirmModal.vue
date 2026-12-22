<script setup lang="ts">
import type { CirculationActionItem, ScopeTabType } from '~/types/dashboard-scope'
import type { ElectronicSeal } from '~/types/seal'

/**
 * 要対応ウィジェット — 回覧板確認モーダル。
 *
 * 回覧板アイテムをクリックしたときにページ遷移せず、このモーダルで押印できる。
 * - 印鑑あり → 「確認しました」ボタンで先頭の印鑑で押印・モーダル閉じ（印鑑の選択 UI は持たない。選ぶのは詳細モーダル）
 * - 印鑑なし → 設定ページ（/settings/seals）へのリンクを表示
 * - 印鑑一覧の取得失敗 → 印鑑なしと区別して失敗を表示し、押印は不可・スキップは可
 *
 * 先行リリース A4-5 T9（CMP-261201-2347）: 印鑑の一覧・再生成は範囲内（マスター裁可 2026-12-17 Q1）なので、
 * 閉鎖中も同じに動く。押印できるのは自分の印鑑だけ（BE が受信者本人の印鑑かを照合する）。
 *
 * 設計書: docs/features/F22.1_swipe_scope_dashboard/04_widgets.md §5
 */
const props = defineProps<{
  visible: boolean
  item: CirculationActionItem
  scopeType: ScopeTabType
  scopeId: string
}>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
  confirmed: []
}>()

const { t } = useI18n()
const { showError, showSuccess } = useNotification()
const authStore = useAuthStore()
const { getSeals } = useSealApi()
const { skipStamp, stampDocument } = useCirculationApi()

const userId = computed(() => authStore.currentUser?.id ?? null)
const seals = ref<ElectronicSeal[]>([])
const loadingSeals = ref(false)
/** 印鑑一覧の取得に失敗した（印鑑 0 件とは区別する）。 */
const sealLoadFailed = ref(false)
const stamping = ref(false)
const confirmingSkip = ref(false)
const skipping = ref(false)
const { formatDate } = useDatetime()

/** 印鑑が1つ以上あるか */
const hasSeal = computed(() => seals.value.length > 0)

/** デフォルトで使用する印鑑（最初の1件） */
const defaultSeal = computed(() => seals.value[0] ?? null)

function close() {
  if (skipping.value) return
  emit('update:visible', false)
}

function onDialogVisibleChange(value: boolean) {
  if (!value && skipping.value) return
  emit('update:visible', value)
}

async function loadSeals() {
  if (userId.value === null) return
  loadingSeals.value = true
  sealLoadFailed.value = false
  try {
    seals.value = await getSeals(userId.value)
  } catch {
    seals.value = []
    sealLoadFailed.value = true
  } finally {
    loadingSeals.value = false
  }
}

async function onConfirm() {
  if (!defaultSeal.value || stamping.value || skipping.value) return
  stamping.value = true
  try {
    const documentId = Number(props.item.id)
    await stampDocument(documentId, {
      sealId: defaultSeal.value.sealId,
      sealVariant: defaultSeal.value.variant,
    })
    showSuccess(t('swipeWidgets.actionRequired.circulationModal.stampSuccess'))
    emit('confirmed')
    close()
  } catch {
    showError(t('swipeWidgets.actionRequired.circulationModal.stampError'))
  } finally {
    stamping.value = false
  }
}

function openSkipConfirmation() {
  if (stamping.value || skipping.value) return
  confirmingSkip.value = true
}

function cancelSkipConfirmation() {
  if (skipping.value) return
  confirmingSkip.value = false
}

async function onSkipConfirm() {
  if (!confirmingSkip.value || stamping.value || skipping.value) return
  skipping.value = true
  try {
    await skipStamp(Number(props.item.id))
    showSuccess(t('circulation.detail.skip.success'))
    emit('confirmed')
    emit('update:visible', false)
  } catch {
    showError(t('circulation.detail.skip.failed'))
  } finally {
    skipping.value = false
  }
}

// immediate: true が必須。利用側（ScopeActionRequiredWidget / WidgetCommandCenter）は
// v-if="item" と visible=true を同時にセットするため、初回マウント時に visible の
// false→true 遷移が発生せず、immediate なしでは watch が不発になり印鑑ロードが走らない
// （印鑑登録済みでも「印鑑が設定されていません」誤表示・実機E2Eで捕捉）。
// visible=false でマウントされた場合は if (visible) ガードによりロードしない。再表示または
// 別アイテムへの切替時には、前の文書のスキップ確認を残さない。
watch(
  [() => props.visible, () => props.item.id],
  ([visible]) => {
    if (!skipping.value) confirmingSkip.value = false
    if (visible) {
      loadSeals()
    }
  },
  { immediate: true },
)
</script>

<template>
  <Dialog
    :visible="visible"
    :header="$t('swipeWidgets.actionRequired.circulationModal.title')"
    modal
    class="w-full max-w-md"
    :closable="!skipping"
    :close-on-escape="!skipping"
    @update:visible="onDialogVisibleChange"
  >
    <div class="space-y-3">
      <div>
        <p class="text-sm font-semibold text-surface-900 dark:text-surface-0">
          {{ item.title }}
        </p>
      </div>

      <div class="flex flex-col gap-1 text-xs text-surface-500">
        <span>
          <i class="pi pi-calendar mr-1" />
          {{ $t('swipeWidgets.actionRequired.circulationModal.circulatedAt') }}:
          {{ formatDate(item.circulatedAt) }}
        </span>
        <span v-if="item.deadline">
          <i class="pi pi-clock mr-1" />
          {{ $t('swipeWidgets.actionRequired.circulationModal.deadline') }}:
          {{ formatDate(item.deadline) }}
        </span>
      </div>

      <div v-if="loadingSeals" class="text-center py-2">
        <i class="pi pi-spin pi-spinner text-surface-400" />
      </div>

      <div
        v-else-if="sealLoadFailed"
        data-testid="circulation-seal-load-error"
        class="rounded border border-red-200 bg-red-50 dark:bg-red-900/20 p-3 text-sm"
      >
        <p class="text-red-700 dark:text-red-300">
          {{ $t('swipeWidgets.actionRequired.circulationModal.sealLoadError') }}
        </p>
      </div>

      <div
        v-else-if="!hasSeal"
        data-testid="circulation-no-seal"
        class="rounded border border-amber-200 bg-amber-50 dark:bg-amber-900/20 p-3 text-sm"
      >
        <p class="text-amber-700 dark:text-amber-300">
          {{ $t('swipeWidgets.actionRequired.circulationModal.noSealMessage') }}
        </p>
        <GuardedLink
          to="/settings/seals"
          class="mt-2 inline-flex items-center text-primary hover:underline text-xs"
          @click="close"
        >
          <i class="pi pi-arrow-right mr-1" />
          {{ $t('swipeWidgets.actionRequired.circulationModal.goToSealSettings') }}
        </GuardedLink>
      </div>

      <div v-if="confirmingSkip" class="rounded border border-surface-200 p-3 text-sm dark:border-surface-700">
        <p>{{ $t('circulation.detail.skip.confirm_self') }}</p>
      </div>
    </div>

    <template #footer>
      <template v-if="confirmingSkip">
        <Button
          data-testid="circulation-skip-cancel"
          :label="$t('circulation.detail.cancel')"
          severity="secondary"
          :disabled="skipping"
          @click="cancelSkipConfirmation"
        />
        <Button
          data-testid="circulation-skip-confirm"
          :label="$t('circulation.detail.skip.confirm')"
          :loading="skipping"
          :disabled="skipping"
          @click="onSkipConfirm"
        />
      </template>
      <template v-else>
        <Button
          :label="$t('button.cancel')"
          severity="secondary"
          :disabled="skipping"
          @click="close"
        />
        <Button
          data-testid="circulation-skip-self"
          :label="$t('circulation.detail.skip.button')"
          severity="secondary"
          :disabled="stamping || skipping"
          @click="openSkipConfirmation"
        />
        <Button
          v-if="hasSeal"
          data-testid="circulation-confirm-submit"
          :label="$t('swipeWidgets.actionRequired.circulationModal.confirm')"
          :loading="stamping"
          :disabled="skipping"
          icon="pi pi-verified"
          @click="onConfirm"
        />
      </template>
    </template>
  </Dialog>
</template>
