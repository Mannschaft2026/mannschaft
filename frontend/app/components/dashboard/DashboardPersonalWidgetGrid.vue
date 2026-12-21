<script setup lang="ts">
import type { WidgetDefinition } from '~/composables/useDashboardWidgets'

const props = withDefaults(defineProps<{
  widgets: WidgetDefinition[]
  collapsedKeys: Set<string>
  active?: boolean
}>(), { active: true })

const emit = defineEmits<{ 'toggle-collapse': [key: string] }>()

// 範囲外（コルクボード・村）へのカードリンクは、遷移先が出せるときだけ付ける（閉鎖中は付けない。A4-2）
const { filterAvailable } = useRouteAvailability()
const corkboardTo = computed(() => filterAvailable(['/my/corkboard'], (path) => path)[0])
const villagesTo = computed(() => filterAvailable(['/villages'], (path) => path)[0])
function updateRanchCollapse(key: string, collapsed: boolean) {
  if (props.collapsedKeys.has(key) !== collapsed) emit('toggle-collapse', key)
}
const dismissalHasContent = ref(false)

const dataWidgetKeys = new Set([
  'dinosaur-ranch',
  'my-calendar',
  'timetable-today',
  'quick-memo',
  'event-dismissal-reminder',
  'notices',
  'upcoming-events',
  'return-stay-plan',
  'personal-todo',
  'weather',
  'todo-countdown',
  'reflection-today',
  'unread-threads',
  'team-announcements',
  'org-announcements',
  'my-blog',
  'my-teams',
  'my-organizations',
  'favorites',
  'my-timeline',
  'recent-activity',
  'recruitment-feed',
  'my-recruitments',
  'my-corkboard',
  'village-lobby-digest',
  'personal-effort',
])

function isDataWidget(key: string): boolean {
  return dataWidgetKeys.has(key)
}

function linkTo(key: string): string | undefined {
  return {
    'event-dismissal-reminder': '/events',
    notices: '/notifications',
    'upcoming-events': '/calendar',
    'personal-todo': '/todos',
    weather: '/settings/profile',
    'todo-countdown': '/todos',
    'reflection-today': '/my/reflection',
    'unread-threads': '/chat',
    'team-announcements': '/notifications',
    'org-announcements': '/notifications',
    'my-blog': '/my/blog',
    'personal-effort': '/my/effort-records',
    'my-teams': '/teams',
    'my-organizations': '/organizations',
    favorites: '/my/favorites',
    'recent-activity': '/timeline',
  }[key]
}
</script>

<template>
  <div>
    <template v-for="widget in widgets" :key="widget.key">
      <div
        v-show="widget.key !== 'event-dismissal-reminder' || dismissalHasContent"
        class="personal-widget-grid-item min-w-0"
        :class="
          [
            widget.key === 'notices' || widget.key === 'my-calendar'
              ? 'col-span-1 md:col-span-2'
              : '',
            collapsedKeys.has(widget.key) ? 'max-md:col-span-full' : '',
          ]
        "
      >
        <template v-if="isDataWidget(widget.key)">
          <SectionCard v-if="widget.key === 'my-calendar'"><WidgetMyCalendar /></SectionCard>
          <DashboardExtendedScopeWidget v-else-if="widget.key === 'timetable-today'" widget-key="timetable-today" />
          <LazyDashboardQuickMemoWidget v-else-if="widget.key === 'quick-memo'" />
          <!-- 先行リリース 陣 A3-3: 範囲外の機能のウィジェットは DashboardExtendedScopeWidget（遅延読み込みの部品表）経由で描画する -->
          <DashboardExtendedScopeWidget
            v-else-if="widget.key === 'event-dismissal-reminder'"
            widget-key="event-dismissal-reminder"
            @has-content="dismissalHasContent = $event"
          />
          <DashboardExtendedScopeWidget v-else-if="widget.key === 'dinosaur-ranch'" widget-key="dinosaur-ranch" :active="active && !collapsedKeys.has(widget.key)" :collapsed="collapsedKeys.has(widget.key)" @update:collapsed="updateRanchCollapse(widget.key, $event)" />
          <WidgetNotices v-else-if="widget.key === 'notices'" />
          <LazyWidgetUpcomingEvents v-else-if="widget.key === 'upcoming-events'" />
          <DashboardExtendedScopeWidget v-else-if="widget.key === 'return-stay-plan'" widget-key="return-stay-plan" />
          <LazyWidgetPersonalTodo v-else-if="widget.key === 'personal-todo'" />
          <LazyWidgetWeather v-else-if="widget.key === 'weather'" />
          <LazyWidgetTodoCountdown v-else-if="widget.key === 'todo-countdown'" />
          <DashboardExtendedScopeWidget v-else-if="widget.key === 'reflection-today'" widget-key="reflection-today" />
          <LazyWidgetUnreadThreads v-else-if="widget.key === 'unread-threads'" />
          <LazyWidgetTeamAnnouncements v-else-if="widget.key === 'team-announcements'" />
          <LazyWidgetOrgAnnouncements v-else-if="widget.key === 'org-announcements'" />
          <LazyWidgetMyBlog v-else-if="widget.key === 'my-blog'" />
          <LazyWidgetPersonalEffort v-else-if="widget.key === 'personal-effort'" />
          <LazyWidgetMyTeams v-else-if="widget.key === 'my-teams'" />
          <LazyWidgetMyOrganizations v-else-if="widget.key === 'my-organizations'" />
          <DashboardExtendedScopeWidget v-else-if="widget.key === 'favorites'" widget-key="favorites" />
          <LazyWidgetMyTimeline v-else-if="widget.key === 'my-timeline'" />
          <LazyWidgetRecentActivity v-else-if="widget.key === 'recent-activity'" />
          <DashboardExtendedScopeWidget v-else-if="widget.key === 'recruitment-feed'" widget-key="recruitment-feed" />
          <DashboardExtendedScopeWidget v-else-if="widget.key === 'my-recruitments'" widget-key="my-recruitments" />
          <DashboardWidgetCard
            v-else-if="widget.key === 'my-corkboard'"
            :title="$t(widget.labelKey)"
            :icon="widget.icon"
            :to="corkboardTo"
            :scrollable="false"
            ><DashboardExtendedScopeWidget widget-key="my-corkboard"
          /></DashboardWidgetCard>
          <DashboardWidgetCard
            v-else-if="widget.key === 'village-lobby-digest'"
            :title="$t(widget.labelKey)"
            :icon="widget.icon"
            :to="villagesTo"
            :scrollable="false"
            ><DashboardExtendedScopeWidget widget-key="village-lobby-digest"
          /></DashboardWidgetCard>
        </template>
        <DashboardWidgetCard
          v-else
          title=""
          :scrollable="false"
          @click="linkTo(widget.key) && navigateTo(linkTo(widget.key)!)"
        >
          <div class="flex items-center gap-3" :class="collapsedKeys.has(widget.key) ? '' : 'mb-3'">
            <div
              class="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-primary/10 text-primary"
            >
              <i :class="widget.icon" class="text-xl" />
            </div>
            <NuxtLink v-if="linkTo(widget.key)" :to="linkTo(widget.key)" class="flex-1" @click.stop
              ><h3 class="text-[20px] font-semibold text-surface-700 dark:text-surface-200">
                {{ $t(widget.labelKey) }}
              </h3></NuxtLink
            >
            <h3
              v-else
              class="flex-1 text-[20px] font-semibold text-surface-700 dark:text-surface-200"
            >
              {{ $t(widget.labelKey) }}
            </h3>
            <button
              type="button"
              class="md:hidden flex items-center justify-center rounded-lg p-1.5 text-surface-400"
              :aria-label="$t(widget.labelKey)"
              @click.stop="emit('toggle-collapse', widget.key)"
            >
              <i
                class="pi text-sm"
                :class="collapsedKeys.has(widget.key) ? 'pi-chevron-down' : 'pi-chevron-up'"
              />
            </button>
            <i class="pi pi-chevron-right hidden text-xs text-surface-400 md:block" />
          </div>
          <div
            class="grid transition-[grid-template-rows,opacity] duration-200 motion-reduce:transition-none md:grid-rows-[1fr] md:opacity-100"
            :class="collapsedKeys.has(widget.key) ? 'grid-rows-[0fr] opacity-0' : 'grid-rows-[1fr] opacity-100'"
          >
            <div class="min-h-0 overflow-hidden">
              <p class="text-xs text-surface-500">{{ $t(widget.descriptionKey) }}</p>
            </div>
          </div>
        </DashboardWidgetCard>
      </div>
    </template>
  </div>
</template>

<style scoped>
:global(.personal-widget-grid-item:has([data-widget-collapsed='true'])) {
  grid-column: 1 / -1;
}
</style>
