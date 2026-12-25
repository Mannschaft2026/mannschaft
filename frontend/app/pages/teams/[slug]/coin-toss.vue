<script setup lang="ts">
import type { CoinTossResponse } from '~/types/coin-toss'

definePageMeta({ layout: 'team', middleware: 'auth' })

const { t } = useI18n()
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate } = useTeamAccessGate(teamSlug)
const { toss, getHistory, shareToChat } = useCoinTossApi()
const { showError } = useNotification()
const { formatDateTime } = useDatetime()

type CoinMode = 'COIN' | 'DICE' | 'CUSTOM'
const mode = ref<CoinMode>('COIN')
const question = ref('')
const customOptions = ref<string[]>(['', ''])
const result = ref<CoinTossResponse | null>(null)
const animating = ref(false)
const history = ref<CoinTossResponse[]>([])
const showHistory = ref(false)

// 選択肢は表示中の言語切替に追従させる
const modeOptions = computed(() => [
  { label: t('familyTeam.coin_toss.mode.COIN'), value: 'COIN', icon: 'pi pi-circle' },
  { label: t('familyTeam.coin_toss.mode.DICE'), value: 'DICE', icon: 'pi pi-th-large' },
  { label: t('familyTeam.coin_toss.mode.CUSTOM'), value: 'CUSTOM', icon: 'pi pi-list' },
])

/** API はコインの面を日本語（表・裏）で返すため、結果の番号から表示中の言語の文言を引く */
function resultLabel(item: CoinTossResponse): string {
  if (item.mode !== 'COIN') return item.result
  if (item.resultIndex === 0) return t('familyTeam.coin_toss.side.heads')
  if (item.resultIndex === 1) return t('familyTeam.coin_toss.side.tails')
  return item.result
}

/** 既知のモードだけを訳し、未知のコードはそのまま出す */
function modeLabel(code: string): string {
  return modeOptions.value.find((o) => o.value === code)?.label ?? code
}

function addOption() {
  customOptions.value.push('')
}

function removeOption(index: number) {
  if (customOptions.value.length > 2) customOptions.value.splice(index, 1)
}

async function doToss() {
  animating.value = true
  result.value = null
  try {
    const body: Record<string, unknown> = { mode: mode.value }
    if (question.value) body.question = question.value
    if (mode.value === 'CUSTOM') body.options = customOptions.value.filter((o) => o.trim())
    const res = await toss(teamSlug, body as Record<string, unknown>)
    // アニメーション待ち
    await new Promise((resolve) => setTimeout(resolve, 1000))
    result.value = res.data
  } catch {
    showError(t('familyTeam.coin_toss.toss_failed'))
  } finally {
    animating.value = false
  }
}

async function loadHistory() {
  try {
    const res = await getHistory(teamSlug)
    history.value = res.data
    showHistory.value = true
  } catch {
    showError(t('familyTeam.common.history_load_failed'))
  }
}

async function share(item: CoinTossResponse) {
  try {
    await shareToChat(teamSlug, item.id)
  } catch {
    showError(t('familyTeam.coin_toss.share_failed'))
  }
}
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
        <div>
          <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
            <PageHeader :title="$t('familyTeam.coin_toss.title')" />
            <Button :label="$t('familyTeam.coin_toss.history')" icon="pi pi-history" text @click="loadHistory" />
          </div>

          <div class="mx-auto max-w-lg">
            <SectionCard>
              <!-- モード選択 -->
              <div class="mb-4">
                <label class="mb-2 block text-sm font-medium">{{ $t('familyTeam.coin_toss.mode_label') }}</label>
                <SelectButton
                  v-model="mode"
                  class="flex-wrap"
                  :options="modeOptions"
                  option-label="label"
                  option-value="value"
                />
              </div>

              <!-- 質問 -->
              <div class="mb-4">
                <label class="mb-1 block text-sm font-medium">{{ $t('familyTeam.coin_toss.question') }}</label>
                <InputText v-model="question" class="w-full" :placeholder="$t('familyTeam.coin_toss.question_placeholder')" />
              </div>

              <!-- カスタム選択肢 -->
              <div v-if="mode === 'CUSTOM'" class="mb-4">
                <label class="mb-2 block text-sm font-medium">{{ $t('familyTeam.coin_toss.options') }}</label>
                <div class="flex flex-col gap-2">
                  <div v-for="(_, index) in customOptions" :key="index" class="flex gap-2">
                    <InputText
                      v-model="customOptions[index]"
                      class="flex-1"
                      :placeholder="$t('familyTeam.coin_toss.option_placeholder', { number: index + 1 })"
                    />
                    <Button
                      v-if="customOptions.length > 2"
                      icon="pi pi-times"
                      text
                      rounded
                      size="small"
                      @click="removeOption(index)"
                    />
                  </div>
                  <Button :label="$t('familyTeam.coin_toss.add_option')" icon="pi pi-plus" text size="small" @click="addOption" />
                </div>
              </div>

              <!-- トスボタン -->
              <Button
                :label="
                  animating ? '...' : $t(`familyTeam.coin_toss.action.${mode}`)
                "
                :loading="animating"
                class="w-full"
                size="large"
                @click="doToss"
              />

              <!-- 結果表示 -->
              <div v-if="result" class="mt-6 text-center">
                <div class="mb-2 text-6xl">
                  {{
                    mode === 'COIN'
                      ? result.resultIndex === 0
                        ? '🪙'
                        : '💿'
                      : mode === 'DICE'
                        ? '🎲'
                        : '🎯'
                  }}
                </div>
                <p v-if="result.question" class="mb-1 text-sm text-surface-500">{{ result.question }}</p>
                <p class="text-2xl font-bold text-primary">{{ resultLabel(result) }}</p>
                <Button
                  v-if="!result.sharedToChat"
                  :label="$t('familyTeam.coin_toss.share')"
                  icon="pi pi-share-alt"
                  text
                  class="mt-2"
                  @click="share(result)"
                />
              </div>
            </SectionCard>
          </div>

          <!-- 履歴ダイアログ -->
          <Dialog v-model:visible="showHistory" :header="$t('familyTeam.coin_toss.history_title')" modal class="w-full max-w-lg">
            <div class="flex flex-col gap-2">
              <div
                v-for="item in history"
                :key="item.id"
                class="flex items-center justify-between rounded-lg border border-surface-100 p-3 dark:border-surface-600"
              >
                <div>
                  <p v-if="item.question" class="text-sm text-surface-500">{{ item.question }}</p>
                  <p class="font-semibold">{{ resultLabel(item) }}</p>
                  <p class="text-xs text-surface-400">
                    {{ formatDateTime(item.createdAt) }}
                  </p>
                </div>
                <Tag :value="modeLabel(item.mode)" severity="info" />
              </div>
              <div v-if="history.length === 0" class="py-4 text-center text-surface-400">
                {{ $t('familyTeam.common.history_empty') }}
              </div>
            </div>
          </Dialog>
        </div>
    </template>
  </div>
</template>
