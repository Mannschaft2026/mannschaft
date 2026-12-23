<script setup lang="ts">
import type { ElectronicSeal, ScopeDefault } from '~/types/seal'

/**
 * account の印鑑節。
 *
 * 先行リリース A4-5 T9（CMP-261201-2347）: 印鑑の一覧・再生成は範囲内（マスター裁可 2026-12-17 Q1）。
 * 「デフォルト設定」（スコープ別の既定）と「押印履歴」は範囲外のままなので、範囲外が開いているとき
 * （`useExtendedScopeOpen()` が true）だけタブを描く。閉鎖中・未取得・取得失敗は描かず、押印履歴も取りに行かない。
 */
const props = defineProps<{
  seals: ElectronicSeal[]
  scopeDefaults: ScopeDefault[]
  regeneratingSeals: boolean
  sealActiveTab: string
  userId: number | undefined
}>()

defineEmits<{
  regenerateSeals: []
  saveDefaults: [defaults: ScopeDefault[]]
  'update:sealActiveTab': [value: string]
}>()

const extendedScopeOpen = useExtendedScopeOpen()
/** 閉鎖中に既定・履歴のタブが選ばれていても、プレビューを出す。 */
const activeTab = computed(() => (extendedScopeOpen.value ? props.sealActiveTab : '0'))
</script>

<template>
  <SectionCard :title="$t('settings.seal.section_title')">
    <Tabs
      :value="activeTab"
      @update:value="$emit('update:sealActiveTab', $event as string)"
    >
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
                translate="no"
                data-testid="seal-regenerate"
                :label="$t('settings.seal.regenerate_button')"
                icon="pi pi-refresh"
                severity="secondary"
                :loading="regeneratingSeals"
                @click="$emit('regenerateSeals')"
              />
            </div>
            <p class="text-center text-xs text-surface-500">
              {{ $t('settings.seal.regenerate_hint') }}
            </p>
          </div>
        </TabPanel>
        <template v-if="extendedScopeOpen">
          <TabPanel value="1">
            <SealScopeDefaults :defaults="scopeDefaults" @save="$emit('saveDefaults', $event)" />
          </TabPanel>
          <TabPanel value="2">
            <StampLog v-if="userId" :user-id="userId" />
          </TabPanel>
        </template>
      </TabPanels>
    </Tabs>
  </SectionCard>
</template>
