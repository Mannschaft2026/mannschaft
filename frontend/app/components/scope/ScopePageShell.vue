<script setup lang="ts">
import type { Component } from 'vue'
import type { ScopeTab } from '~/types/scopeShell'

/**
 * スコープ詳細「永続シェル」共通骨格（UI のみ）。
 *
 * # 責務
 *  ヘッダ（#header slot）＋ ルート連動タブバー ＋ 任意のサイドバー Drawer ＋
 *  本文（default slot: 親が <NuxtPage/> を渡す）を常駐描画する。
 *  データ取得・権限判定は一切持たない（親ページ / 各子タブの責務）。
 *
 * # 金型
 *  タブバーは VillageHeader.vue L391-411 のルート連動方式を移植:
 *    <Tabs :value="activeTab"><Tab as="div"><NuxtLink :to>
 *  これにより <NuxtPage/> だけが差し替わり、タブ遷移で白画面が出ない。
 *
 * # 注意
 *  pageTransition(out-in) はルート直下の単一「要素」を要求する。テンプレートの
 *  ルートは単一 <div> で始める（白画面回帰防止）。
 */
const props = withDefaults(
  defineProps<{
    /** 表示するタブ配列（visible!==false のもののみ描画）。 */
    tabs: ScopeTab[]
    /** 現在アクティブなタブ key（親がルート末尾セグメントから導出して渡す）。 */
    activeTab: string
    /** メンバー親タブ配下の一覧／紹介導線。親が既存の権限・モジュール判定を済ませて渡す。 */
    memberTabs?: ScopeTab[]
    /** メンバー導線で現在アクティブな子 key。 */
    memberTabActive?: string
    /** 共通メンバー導線のアクセシブルな名前。 */
    memberNavigationLabelKey?: string
    /** サイドバーに描画するコンポーネント（null 許容: 村など不要な場合）。 */
    sidebar?: Component | null
    /** サイドバーコンポーネントへ渡す props。 */
    sidebarProps?: Record<string, unknown>
    /** 現在のロールにサイドバーを見せるか。 */
    showSidebar?: boolean
    /** 管理者/メンバーレンズトグルを表示するか。 */
    showLens?: boolean
    /** レンズ状態（true=管理者ビュー / false=メンバービュー）。 */
    lens?: boolean
  }>(),
  {
    memberTabs: () => [],
    memberTabActive: '',
    memberNavigationLabelKey: 'common.menu',
    sidebar: null,
    sidebarProps: () => ({}),
    // 呼び出し元を増やしても従来の表示を変えない。権限で隠すページだけ false を渡す。
    showSidebar: true,
    showLens: false,
    lens: false,
  },
)

const emit = defineEmits<{
  'update:lens': [value: boolean]
}>()

const route = useRoute()
const { filterAvailable } = useRouteAvailability()

/**
 * 描画対象のタブ（visible が明示的に false のもの、遷移先が閉鎖中・機能別キー OFF のものを除外）。
 * 閉鎖先の判定は共通部品に一本化している（先行リリース A4-2。CMP-261201-2347）。
 */
const visibleTabs = computed<ScopeTab[]>(() =>
  filterAvailable(props.tabs.filter(tab => tab.visible !== false), tab => tab.to),
)

/** 親が許可したメンバー導線だけを描画する（閉鎖先は除く）。片方だけでも行き止まりを作らない。 */
const visibleMemberTabs = computed<ScopeTab[]>(() =>
  filterAvailable(props.memberTabs.filter(tab => tab.visible !== false), tab => tab.to),
)

/** サイドバー Drawer の開閉。ルート変更時に閉じる（layouts/team.vue L13-15 のパターン）。 */
const showSidebarDrawer = ref(false)
watch(() => route.path, () => {
  showSidebarDrawer.value = false
})

/** レンズ v-model 配線。 */
const lensModel = computed<boolean>({
  get: () => props.lens ?? false,
  set: (value: boolean) => emit('update:lens', value),
})
</script>

<template>
  <div>
    <!-- ヘッダ（親が TeamPageHeader 等を注入） -->
    <slot name="header" />

    <!-- 任意の注意書き（凍結案内など） -->
    <slot name="notice" />

    <!-- ============================================================== -->
    <!-- タブナビ（ルート連動 / 村方式）                                   -->
    <!-- ============================================================== -->
    <div class="border-b border-surface-200 dark:border-surface-700 bg-surface-0 dark:bg-surface-900">
      <!-- モバイルでは切替操作を次の行へ置き、タブのスクロール領域を確保する。 -->
      <div class="flex flex-wrap items-center md:flex-nowrap">
        <div class="w-full min-w-0 overflow-x-auto md:w-auto md:flex-1">
          <Tabs :value="activeTab">
            <TabList :pt="{ prevButton: { class: 'min-h-11 min-w-11' }, nextButton: { class: 'min-h-11 min-w-11' } }">
              <Tab
                v-for="tab in visibleTabs"
                :key="tab.key"
                :value="tab.key"
                as="div"
                class="scope-shell__tab"
              >
                <NuxtLink
                  :to="tab.to"
                  class="flex items-center gap-2 min-h-11 no-underline text-inherit"
                >
                  <i :class="tab.icon" />
                  <span>{{ $t(tab.labelKey) }}</span>
                </NuxtLink>
              </Tab>
            </TabList>
          </Tabs>
        </div>

        <!-- サイドバー起動ハンバーガー（閲覧可能なロールにのみ表示） -->
        <div v-if="sidebar && showSidebar" class="shrink-0 px-1">
          <Button
            icon="pi pi-bars"
            text
            rounded
            size="small"
            class="min-h-11 min-w-11"
            :aria-label="$t('common.menu')"
            data-testid="scope-sidebar-toggle"
            @click="showSidebarDrawer = true"
          />
        </div>

        <!-- 管理者/メンバーレンズトグル -->
        <div v-if="showLens" class="shrink-0 px-3">
          <ScopeLensToggle v-model="lensModel" />
        </div>
      </div>
    </div>

    <!-- メンバー親タブ配下の共通導線。名簿／紹介それぞれの既存ルートを再利用する。 -->
    <nav
      v-if="visibleMemberTabs.length > 0"
      class="flex gap-2 border-b border-surface-200 bg-surface-50 px-6 py-2 text-sm dark:border-surface-700 dark:bg-surface-800"
      :aria-label="$t(memberNavigationLabelKey)"
      data-testid="scope-member-subnav"
    >
      <NuxtLink
        v-for="tab in visibleMemberTabs"
        :key="tab.key"
        :to="tab.to"
        class="min-h-11 rounded px-3 py-2 no-underline"
        :class="tab.key === memberTabActive
          ? 'bg-primary-100 font-medium text-primary-800 dark:bg-primary-900 dark:text-primary-100'
          : 'text-surface-700 hover:bg-surface-100 dark:text-surface-200 dark:hover:bg-surface-700'"
        :aria-current="tab.key === memberTabActive ? 'page' : undefined"
        :data-testid="`scope-member-subnav-${tab.key}`"
      >
        <i :class="tab.icon" aria-hidden="true" />
        <span class="ml-2">{{ $t(tab.labelKey) }}</span>
      </NuxtLink>
    </nav>

    <!-- タブ本体（子）— 永続シェル下で差し替え -->
    <div class="px-6 pb-6">
      <slot />
    </div>

    <!-- サイドバー Drawer -->
    <Drawer
      v-if="sidebar && showSidebar"
      v-model:visible="showSidebarDrawer"
      position="left"
      class="!w-72"
      :pt="{ pcCloseButton: { root: { class: 'min-h-11 min-w-11' } } }"
    >
      <template #header>
        <span class="font-semibold">{{ $t('common.menu') }}</span>
      </template>
      <component :is="sidebar" v-bind="sidebarProps" />
    </Drawer>
  </div>
</template>
