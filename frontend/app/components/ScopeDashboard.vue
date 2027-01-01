<script setup lang="ts">
import { featureForWidget } from '~/constants/featureDisplay'
import type { ViewerRole, WidgetVisibilitySetting } from '~/types/dashboard'
import type { SpotlightItem, SpotlightScopeType } from '~/composables/useSpotlightApi'

const props = withDefaults(
  defineProps<{
    scopeType: 'personal' | 'team' | 'organization'
    scopeId?: string
    /**
     * F09.19.4 Spotlight 掲載面用のスコープ数値 ID（BE は scopeId に Long を要求する）。
     * team/organization とも URL 識別子（scopeId プロパティ）は slug 文字列であり数値化できないため、
     * TeamResponse.numericId / OrgDetail.numericId（F09.19.10・BE 内部 BIGINT ID）を
     * 親ページが文字列化して渡す。未解決（null/undefined）の場合は掲載面を取得しない
     * （誤った ID を送らない・後述コメント参照）。
     */
    scopeNumericId?: string
    scopeName?: string
    scopeTemplate?: string
    viewerRole?: ViewerRole
    shiftAccessResolved?: boolean
    /** The parent confirmed public visibility and finished resolving the viewer role. */
    publicScope?: boolean
    isAdminOrDeputy?: boolean
    visibilityMap?: WidgetVisibilitySetting[]
  }>(),
  {
    scopeId: undefined,
    scopeNumericId: undefined,
    scopeName: undefined,
    scopeTemplate: undefined,
    viewerRole: undefined,
    shiftAccessResolved: false,
    publicScope: false,
    isAdminOrDeputy: false,
    visibilityMap: () => [],
  },
)

const { sortedWidgets: allSortedWidgets, visibleWidgets: allVisibleWidgets, isVisible, toggleWidget, reorder: reorderAll, ready: widgetsReady } =
  useDashboardWidgets(props.scopeType, props.scopeId, () => props.viewerRole, () => props.visibilityMap)

const featureVisibility = useScopeFeatureVisibility(
  () => props.scopeType === 'organization' ? 'organization' : 'team',
  () => props.scopeType === 'personal' ? undefined : props.scopeId,
  () => props.viewerRole,
)
const basePath = computed(() => {
  if (props.scopeType === 'personal' || !props.scopeId) return undefined
  return props.scopeType === 'team' ? `/teams/${props.scopeId}` : `/organizations/${props.scopeId}`
})

const { filterAvailable } = useRouteAvailability()

/** ウィジェットキー → 遷移先の対応表（閉鎖中の範囲外ページは下の filterAvailable で落とす）。 */
const widgetLinkEntries = computed<Array<[string, string]>>(() => {
  if (props.scopeType === 'personal') {
    return [
      ['upcoming-events', '/calendar'],
      ['todos', '/todos'],
      ['timeline', '/timeline'],
      ['chat', '/chat'],
      ['notifications', '/notifications'],
      ['blog', '/my/blog'],
      ['recruitment-feed', '/me/recruitment-feed'],
      ['my-recruitments', '/me/recruitment-listings'],
      // F09.8.1 Phase 4: 専用ページは Phase 5 で実装。先行してリンクのみ整える。
      ['my-corkboard', '/my/corkboard'],
    ]
  }
  const base = basePath.value!
  return [
    ['upcoming-events', `${base}/schedule`],
    ['todos', `${base}/todos`],
    ['timeline', `${base}/timeline`],
    ['bulletin', `${base}/bulletin`],
    ['blog', `${base}/blog`],
    ['chat', `${base}/chat`],
    ['schedule', `${base}/schedule`],
    ['activities', `${base}/activities`],
    ['gallery', `${base}/gallery`],
    ['circulation', `${base}/circulation`],
    ['surveys', `${base}/surveys`],
    ['survey-results', `${base}/surveys`],
    ['attendance-results', `${base}/schedule-attendance`],
    // F14.2: チームメンバー定期更新フォーム
    ['member-info', `${base}/member-info`],
    // F08.7.1: 成績ウィジェットの遷移先
    ['team-standings-record', `${base}/tournaments`],
    ['team-division-standings', `${base}/tournaments`],
    ['org-tournament-summary', `${base}/tournaments`],
    // F08.10: チーム試合サマリ → チーム分析ページ
    ['team-match-summary', `${base}/match-analytics`],
    // F02.3: プロジェクト
    ['projects', `${base}/projects`],
  ]
})

/** 遷移先が出せる（閉鎖中の範囲外ではない）ウィジェットだけの対応表。 */
const widgetLinks = computed(
  () => new Map(filterAvailable(widgetLinkEntries.value, ([, path]) => path)),
)

function linkTo(widgetKey: string): string | undefined {
  return widgetLinks.value.get(widgetKey)
}

/** 遷移先が閉鎖先（範囲外）で出せないナビ型ウィジェットか。押しても何も起きないカードにしないため一覧から外す。 */
const closedLinkWidgetKeys = computed(() => {
  const open = widgetLinks.value
  return new Set(widgetLinkEntries.value.map(([key]) => key).filter((key) => !open.has(key)))
})

const sortedWidgets = computed(() => allSortedWidgets.value.filter(widget =>
  featureVisibility.isVisible(featureForWidget(widget.key)) && !closedLinkWidgetKeys.value.has(widget.key),
))
const visibleWidgets = computed(() => allVisibleWidgets.value.filter(widget =>
  featureVisibility.isVisible(featureForWidget(widget.key)) && !closedLinkWidgetKeys.value.has(widget.key),
))
const ready = computed(() => widgetsReady.value && featureVisibility.ready.value)
const scopeBlogLink = computed(() => {
  if (!basePath.value || !ready.value) return undefined
  if (!visibleWidgets.value.some(widget => widget.key === 'blog')) return undefined
  return linkTo('blog')
})

function reorder(from: number, to: number) {
  const source = sortedWidgets.value[from]
  const target = sortedWidgets.value[to]
  if (!source || !target) return
  reorderByKey(source.key, target.key)
}
function reorderByKey(sourceKey: string, targetKey: string) {
  const from = allSortedWidgets.value.findIndex(widget => widget.key === sourceKey)
  const to = allSortedWidgets.value.findIndex(widget => widget.key === targetKey)
  if (from >= 0 && to >= 0) reorderAll(from, to)
}

const publicHintDismissed = ref(false)
const publicHintStorageKey = computed(
  () => `dashboard-public-hint-dismissed:${props.scopeType}:${props.scopeId ?? 0}`,
)

const showPublicHint = computed(
  () =>
    props.viewerRole === 'PUBLIC' && props.scopeType !== 'personal' && !publicHintDismissed.value,
)

function dismissPublicHint() {
  publicHintDismissed.value = true
  if (import.meta.client) {
    localStorage.setItem(publicHintStorageKey.value, '1')
  }
}

onMounted(() => {
  if (import.meta.client && localStorage.getItem(publicHintStorageKey.value) === '1') {
    publicHintDismissed.value = true
  }
})

// ── F09.19.4 Spotlight 掲載面（DASHBOARD_TILE・末尾固定 2 枠） ──────────────
// 親が 1 回だけ count=2 で取得し items[0]→Primary・items[1]→Secondary に配る。
// spotlightPrimary/Secondary は v-for 外の固定 order-last 描画であり KEYS/linkTo には登録しない
// （結線パリティ規約 project_dashboard_personal_panel_widget_wiring_parity は本 2 枠に非適用）。
// scopeId には数値 ID が必須（BE Long）。team/organization とも URL 識別子（scopeId プロパティ）は
// slug 文字列で数値化できないため、親ページが numericId（F09.19.10）由来の scopeNumericId を渡す。
// 未解決の場合は掲載面を取得しない（誤った ID を送らない）。
const spotlightApi = useSpotlightApi()
// 広告枠は範囲外（先行リリース A4-5 T2）。閉鎖・未取得・取得失敗では描かず、取得もしない（fail-closed）。
const scopeOpen = useExtendedScopeOpen()
const spotlightItems = ref<SpotlightItem[]>([])
// 候補なしは枠ごと非表示: primary=items[0] / secondary=items[1]（存在時のみ描画）
const spotlightPrimary = computed(() => spotlightItems.value[0])
const spotlightSecondary = computed(() => spotlightItems.value[1])

const spotlightScopeType = computed<SpotlightScopeType>(() => {
  if (props.scopeType === 'team') return 'TEAM'
  if (props.scopeType === 'organization') return 'ORGANIZATION'
  return 'PERSONAL'
})

const spotlightScopeId = computed<number | undefined>(() => {
  if (props.scopeNumericId == null || props.scopeNumericId === '') return undefined
  const n = Number(props.scopeNumericId)
  return Number.isFinite(n) ? n : undefined
})

async function loadSpotlight() {
  if (!scopeOpen.value) {
    spotlightItems.value = []
    return
  }
  // TEAM / ORGANIZATION は数値 scopeId が無いと BE が 400 を返すため取得を見送る。
  if (spotlightScopeId.value == null) {
    spotlightItems.value = []
    return
  }
  spotlightItems.value = await spotlightApi.fetchContent('DASHBOARD_TILE', 2, {
    scopeType: spotlightScopeType.value,
    scopeId: spotlightScopeId.value,
    template: props.scopeTemplate,
  })
}

onMounted(() => {
  void loadSpotlight()
})
// 閉鎖状態が後から確定したとき（未取得→開／開→閉）に追従する
watch(scopeOpen, () => {
  void loadSpotlight()
})

const showConfig = ref(false)
const dragIndex = ref<number | null>(null)
const dropTargetIndex = ref<number | null>(null)
const collapsedKeys = ref<Set<string>>(new Set())
// 対象2: team/organization は SSR（useAsyncData）で保存順を確定させるため、初回描画時点で
// 既に保存順になっており、マウント後の再ソートが発生しない＝TransitionGroup の move アニメも
// 初回は発火しない。よって旧 isReady による move-class 抑制は不要になったため撤廃した。
onMounted(() => {
  nextTick(() => {
    // モバイルでは全ウィジェットをデフォルト折り畳み状態にする
    if (window.innerWidth < 768) {
      collapsedKeys.value = new Set(visibleWidgets.value.map((w) => w.key))
    }
  })
})

function toggleCollapse(key: string) {
  if (collapsedKeys.value.has(key)) {
    collapsedKeys.value.delete(key)
  } else {
    collapsedKeys.value.add(key)
  }
  // trigger reactivity
  collapsedKeys.value = new Set(collapsedKeys.value)
}

const DATA_WIDGET_KEYS = new Set([
  'survey-results',
  'attendance-results',
  'recruitment-feed',
  'my-recruitments',
  'schedule',
  // F09.8.1 Phase 4: マイコルクボードはデータ表示型ウィジェット
  'my-corkboard',
  // F14.2: チームメンバー定期更新フォーム
  'member-info',
  // F17.1 §3.12.5: 井戸端ダイジェストはデータ表示型ウィジェット
  'village-lobby-digest',
  // F08.7.1: 成績ウィジェット 3 種はデータ表示型（横長 col-span=2）
  'team-standings-record',
  'team-division-standings',
  'org-tournament-summary',
  // F08.10: チーム試合サマリはデータ表示型
  'team-match-summary',
])

function isDataWidget(key: string): boolean {
  return DATA_WIDGET_KEYS.has(key)
}

function widgetIndex(key: string): number {
  return visibleWidgets.value.findIndex((widget) => widget.key === key)
}

function onDragStart(key: string, e: DragEvent) {
  dragIndex.value = widgetIndex(key)
  if (e.dataTransfer) {
    e.dataTransfer.effectAllowed = 'move'
  }
}

function onDragOver(key: string, e: DragEvent) {
  e.preventDefault()
  if (e.dataTransfer) e.dataTransfer.dropEffect = 'move'
  dropTargetIndex.value = widgetIndex(key)
}

function onDragLeave(e: DragEvent) {
  // 子要素への移動時は無視
  const target = e.currentTarget as HTMLElement
  if (target.contains(e.relatedTarget as Node)) return
  dropTargetIndex.value = null
}

function onDrop(key: string) {
  const index = widgetIndex(key)
  if (dragIndex.value !== null && dragIndex.value !== index) {
    const source = visibleWidgets.value[dragIndex.value]
    if (source) reorderByKey(source.key, key)
  }
  dragIndex.value = null
  dropTargetIndex.value = null
}

function onDragEnd() {
  dragIndex.value = null
  dropTargetIndex.value = null
}
</script>

<template>
  <div class="space-y-6">
    <!-- PUBLIC 閲覧者向けヒントバナー (§3.6 / §6 設計書) -->
    <Message
      v-if="showPublicHint"
      severity="info"
      :closable="true"
      class="text-sm"
      @close="dismissPublicHint"
    >
      {{
        $t(
          scopeType === 'organization'
            ? 'dashboard.widget_visibility.public_viewer_hint_organization'
            : 'dashboard.widget_visibility.public_viewer_hint',
        )
      }}
    </Message>

    <GuardedLink
      v-if="publicScope && viewerRole === 'PUBLIC' && basePath"
      :to="`${basePath}/activities`"
      class="inline-flex min-h-11 items-center gap-2 text-sm font-medium text-primary hover:underline"
      data-testid="public-activity-access-guide"
    >
      <i class="pi pi-info-circle" aria-hidden="true" />
      {{ $t('activity.accessGuideLink') }}
    </GuardedLink>

    <ShiftListShortcut v-if="scopeType === 'team' && shiftAccessResolved" :slug="scopeId" :role="viewerRole" :visible="featureVisibility.ready.value && featureVisibility.isVisible('shifts')" />

    <div class="flex flex-wrap items-center gap-3">
      <GuardedLink
        v-if="scopeBlogLink"
        :to="scopeBlogLink"
        class="group block w-full rounded-xl focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-primary sm:w-64"
        data-testid="scope-blog-shortcut"
      >
        <DashboardWidgetCard :scrollable="false">
          <div class="flex items-center gap-3">
            <span
              class="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-primary/10 text-primary transition-colors group-hover:bg-primary/20"
            >
              <i class="pi pi-book text-xl" aria-hidden="true" />
            </span>
            <h3
              class="min-w-0 flex-1 text-[20px] font-semibold text-surface-700 transition-colors group-hover:text-primary dark:text-surface-200"
            >
              {{ $t(scopeType === 'team' ? 'dashboard.scope_blog_link.team' : 'dashboard.scope_blog_link.organization') }}
            </h3>
            <i class="pi pi-chevron-right shrink-0 text-xs text-surface-400" aria-hidden="true" />
          </div>
        </DashboardWidgetCard>
      </GuardedLink>
      <Button
        :label="$t('dashboard.widget_settings.config_button')"
        icon="pi pi-cog"
        text
        size="small"
        class="ms-auto"
        @click="showConfig = true"
      />
    </div>

    <!-- 並び順確定前: スケルトン（位置ジャンプ防止のためウィジェット本体は描画しない） -->
    <div
      v-if="!ready && !featureVisibility.error.value"
      class="grid grid-cols-1 gap-4 md:grid-cols-2 lg:grid-cols-3"
      aria-hidden="true"
      data-testid="dashboard-widgets-skeleton"
    >
      <div
        v-for="n in 6"
        :key="`widget-skeleton-${n}`"
        class="h-40 animate-pulse rounded-xl bg-surface-100 dark:bg-surface-800"
      />
    </div>

    <!-- 並び順確定後: 保存順で初描画（ここで初めてマウントするためジャンプしない） -->
    <!-- ウィジェットグリッド -->
    <DashboardErrorState v-else-if="featureVisibility.error.value" :error="featureVisibility.error.value" @retry="featureVisibility.refresh(true)" />
    <DashboardScopeAccordion
      v-else
      :widgets="visibleWidgets"
      :scope-type="scopeType"
      :scope-id="scopeId"
      @configure="showConfig = true">
      <template #default="{ widgets }">
        <TransitionGroup
          tag="div"
          class="grid grid-cols-1 gap-4 md:grid-cols-2 lg:grid-cols-3"
          move-class="transition-all duration-[350ms] ease-in-out"
        >
          <!-- セクション内ウィジェット -->
          <DashboardWidgetCard
            v-for="w in widgets"
            :key="w.key"
            :data-widget-key="w.key"
            title=""
            class="group cursor-default transition-all"
            :col-span="isDataWidget(w.key) ? 2 : 1"
            :scrollable="false"
            :is-dragging="dragIndex === widgetIndex(w.key)"
            :is-drop-target="
              dropTargetIndex === widgetIndex(w.key) && dragIndex !== widgetIndex(w.key)
            "
            draggable="true"
            @dragstart="onDragStart(w.key, $event)"
            @dragover="onDragOver(w.key, $event)"
            @dragleave="onDragLeave($event)"
            @drop.prevent="onDrop(w.key)"
            @dragend="onDragEnd"
            @click="!isDataWidget(w.key) && dragIndex === null && linkTo(w.key) && navigateTo(linkTo(w.key)!)"
          >
            <!-- ドラッグハンドル（hover時に表示） -->
            <i
              class="pi pi-ellipsis-v absolute right-3 top-3 cursor-grab text-sm text-surface-300 opacity-0 transition-opacity group-hover:opacity-100 active:cursor-grabbing dark:text-surface-600"
            />

            <div
              class="flex items-center gap-3"
              :class="collapsedKeys.has(w.key) || isDataWidget(w.key) ? '' : 'mb-3'"
            >
              <div
                class="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-primary/10 text-primary transition-colors group-hover:bg-primary/20"
              >
                <i :class="w.icon" class="text-xl" />
              </div>
              <NuxtLink
                v-if="linkTo(w.key)"
                :to="linkTo(w.key)"
                class="group/title flex-1"
                :class="w.key === 'attendance-results' ? 'flex min-h-11 min-w-0 items-center' : ''"
                @click.stop
              >
                <h3
                  class="text-[20px] font-semibold text-surface-700 transition-colors group-hover/title:text-primary dark:text-surface-200"
                >
                  {{ $t(w.labelKey) }}
                </h3>
              </NuxtLink>
              <h3
                v-else
                class="flex-1 text-[20px] font-semibold text-surface-700 dark:text-surface-200"
              >
                {{ $t(w.labelKey) }}
              </h3>
              <!-- 折り畳みボタン (モバイルのみ) -->
              <button
                class="md:hidden flex items-center justify-center rounded-lg p-1.5 text-surface-400 transition-colors hover:bg-surface-100"
                @click.stop="toggleCollapse(w.key)"
              >
                <i
                  class="pi text-sm transition-transform duration-200"
                  :class="collapsedKeys.has(w.key) ? 'pi-chevron-down' : 'pi-chevron-up'"
                />
              </button>
              <!-- ナビゲーション矢印 (ナビゲーションウィジェットのみ) -->
              <i
                v-if="!isDataWidget(w.key)"
                class="pi pi-chevron-right hidden md:block text-xs text-surface-400 opacity-0 transition-opacity group-hover:opacity-100"
              />
              <!-- データウィジェット: ページリンク -->
              <NuxtLink
                v-else-if="linkTo(w.key)"
                :to="linkTo(w.key)"
                class="shrink-0 text-xs text-surface-400 hover:text-primary"
                :class="w.key === 'attendance-results' ? 'flex min-h-11 min-w-11 items-center justify-center' : ''"
                @click.stop
              >
                {{ $t('dashboard.widget_detail_link') }} <i class="pi pi-external-link text-[10px]" />
              </NuxtLink>
            </div>

            <!-- ナビゲーションウィジェット: 説明文 -->
            <p
              v-if="!isDataWidget(w.key)"
              class="text-xs text-surface-500"
              :class="collapsedKeys.has(w.key) ? 'hidden md:block' : ''"
            >
              {{ $t(w.descriptionKey) }}
            </p>

            <!-- データウィジェット: 実コンテンツ -->
            <template v-if="isDataWidget(w.key)">
              <div
                class="mt-3"
                :class="[
                  w.key === 'schedule' ? 'min-h-[28rem]' : 'max-h-96 overflow-y-auto pr-1',
                  collapsedKeys.has(w.key) ? 'hidden md:block' : '',
                ]"
              >
                <WidgetSurveyResults
                  v-if="w.key === 'survey-results' && scopeId"
                  :scope-type="(scopeType as 'team' | 'organization')"
                  :scope-id="scopeId"
                />
                <WidgetAttendanceResults
                  v-else-if="w.key === 'attendance-results' && scopeId"
                  :scope-type="(scopeType as 'team' | 'organization')"
                  :scope-id="scopeId"
                />
                <!-- Phase 2: F03.11 募集型予約ウィジェット -->
                <!-- 先行リリース 陣 A3-3: 範囲外の機能のウィジェットは DashboardExtendedScopeWidget（遅延読み込みの部品表）経由で描画する。
                     BE のウィジェット一覧に載ったときだけ visibleWidgets に入るため、閉鎖中は描画も API 呼び出しも起きない。 -->
                <DashboardExtendedScopeWidget v-else-if="w.key === 'recruitment-feed'" widget-key="recruitment-feed" />
                <DashboardExtendedScopeWidget v-else-if="w.key === 'my-recruitments'" widget-key="my-recruitments" />
                <!-- スケジュールカレンダー (team/organization スコープのみ) -->
                <WidgetScheduleCalendar
                  v-else-if="w.key === 'schedule' && scopeId"
                  :scope-type="(scopeType as 'team' | 'organization')"
                  :scope-id="scopeId"
                />
                <!-- F09.8.1 Phase 4: マイコルクボード -->
                <DashboardExtendedScopeWidget
                  v-else-if="w.key === 'my-corkboard' && scopeType === 'personal'"
                  widget-key="my-corkboard"
                />
                <!-- F14.2: チームメンバー定期更新フォーム -->
                <WidgetMemberInfo
                  v-else-if="w.key === 'member-info' && scopeId && scopeType === 'team'"
                  :scope-type="scopeType"
                  :scope-id="scopeId"
                />
                <!-- F17.1 §3.12.5: 井戸端ダイジェスト（個人ダッシュボードのみ） -->
                <DashboardExtendedScopeWidget
                  v-else-if="w.key === 'village-lobby-digest' && scopeType === 'personal'"
                  widget-key="village-lobby-digest"
                />
                <!-- F08.7.1: 自チーム成績（team スコープのみ） -->
                <DashboardExtendedScopeWidget
                  v-else-if="w.key === 'team-standings-record' && scopeId && scopeType === 'team'"
                  widget-key="team-standings-record"
                  :team-id="scopeId"
                />
                <!-- F08.7.1: 順位表（team スコープのみ） -->
                <DashboardExtendedScopeWidget
                  v-else-if="w.key === 'team-division-standings' && scopeId && scopeType === 'team'"
                  widget-key="team-division-standings"
                  :team-id="scopeId"
                />
                <!-- F08.7.1: 主催大会サマリ（organization スコープのみ） -->
                <DashboardExtendedScopeWidget
                  v-else-if="
                    w.key === 'org-tournament-summary' && scopeId && scopeType === 'organization'
                  "
                  widget-key="org-tournament-summary"
                  :org-id="scopeId"
                />
                <!-- F08.10: チーム試合サマリ（team スコープのみ） -->
                <DashboardExtendedScopeWidget
                  v-else-if="w.key === 'team-match-summary' && scopeId && scopeType === 'team'"
                  widget-key="team-match-summary"
                  :team-id="scopeId"
                />
              </div>
            </template>
          </DashboardWidgetCard>
        </TransitionGroup>
      </template>
    </DashboardScopeAccordion>

    <!-- 広告タイル（Spotlight 掲載面・非表示不可・常に最後・並び替え対象外） -->
    <!-- 候補なしは枠ごと非表示（items.length=1→Secondary 非描画・0→両方非描画）。スケルトンも確保しない（末尾のため CLS 許容）。 -->
    <!-- key は placement 値ベース。KEYS/linkTo には登録しない固定描画。 -->
    <div
      v-if="scopeOpen && (spotlightPrimary || spotlightSecondary)"
      class="grid grid-cols-1 gap-4 md:grid-cols-2 lg:grid-cols-3"
    >
      <WidgetSpotlightPrimary v-if="spotlightPrimary" :item="spotlightPrimary" />
      <WidgetSpotlightSecondary v-if="spotlightSecondary" :item="spotlightSecondary" />
    </div>

    <!-- 設定ダイアログ -->
    <DashboardConfigDialog
      v-model:visible="showConfig"
      :widgets="sortedWidgets"
      :is-visible="isVisible"
      @toggle="toggleWidget"
      @reorder="reorder"
    />
  </div>
</template>
