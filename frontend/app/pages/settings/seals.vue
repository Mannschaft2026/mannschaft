<script setup lang="ts">
/**
 * 電子印鑑の設定画面（/settings/seals）。
 *
 * 先行リリース A4-5 T9（CMP-261201-2347）: 回覧板の押印に要る「自分の印鑑の一覧」と「再生成」は範囲内
 * （マスター裁可 2026-12-17 Q1）。「デフォルト設定」（スコープ別の既定）と「押印履歴」は範囲外のままなので、
 * 範囲外が開いているとき（`useExtendedScopeOpen()` が true）だけタブを描き、取得する。閉鎖中・未取得・取得失敗は
 * 描かず要求もしない（fail-closed）。取得は account の印鑑節と同じ `useAccountSeals`（一覧と既定を別々に取得し、
 * 既定の失敗に一覧を巻き込まない。未取得のあとで開放が確定したら既定を 1 回だけ取る）。
 */
definePageMeta({ middleware: 'auth' })

const authStore = useAuthStore()
const extendedScopeOpen = useExtendedScopeOpen()
const {
  seals,
  scopeDefaults,
  regeneratingSeals,
  sealActiveTab,
  loadSeals,
  handleRegenerateSeals,
  handleSaveDefaults,
} = useAccountSeals()

const loading = ref(true)
const showGuide = ref(false)

const userId = computed(() => authStore.user?.id)
/** 閉鎖中に既定・履歴のタブが選ばれていても、プレビューを出す。 */
const activeTab = computed({
  get: () => (extendedScopeOpen.value ? sealActiveTab.value : '0'),
  set: (value: string) => {
    sealActiveTab.value = value
  },
})

async function loadData() {
  loading.value = true
  await loadSeals(userId.value)
  loading.value = false
}

onMounted(loadData)
</script>

<template>
  <div class="mx-auto max-w-2xl">
    <PageHeader :title="$t('settings.seal.section_title')" help @help="showGuide = true" />

    <PageLoading v-if="loading" />

    <template v-else>
      <Tabs v-model:value="activeTab" class="fade-in">
        <TabList>
          <Tab value="0" data-testid="seal-tab-preview">{{ $t('settings.seal.tab_preview') }}</Tab>
          <template v-if="extendedScopeOpen">
            <Tab value="1" data-testid="seal-tab-defaults">{{ $t('settings.seal.tab_defaults') }}</Tab>
            <Tab value="2" data-testid="seal-tab-history">{{ $t('settings.seal.tab_history') }}</Tab>
          </template>
        </TabList>
        <TabPanels>
          <TabPanel value="0">
            <div class="space-y-4">
              <SealPreview :seals="seals" />
              <div class="flex justify-center">
                <Button
                  data-testid="seal-regenerate"
                  :label="$t('settings.seal.regenerate_button')"
                  icon="pi pi-refresh"
                  severity="secondary"
                  :loading="regeneratingSeals"
                  @click="handleRegenerateSeals(userId)"
                />
              </div>
              <p class="text-center text-xs text-surface-500">
                {{ $t('settings.seal.regenerate_hint') }}
              </p>
            </div>
          </TabPanel>
          <template v-if="extendedScopeOpen">
            <TabPanel value="1">
              <SealScopeDefaults :defaults="scopeDefaults" @save="handleSaveDefaults(userId, $event)" />
            </TabPanel>
            <TabPanel value="2">
              <StampLog v-if="userId" :user-id="userId" />
            </TabPanel>
          </template>
        </TabPanels>
      </Tabs>
    </template>

    <!-- 使い方説明モーダル -->
    <SealGuideModal v-model:visible="showGuide" />
  </div>
</template>
