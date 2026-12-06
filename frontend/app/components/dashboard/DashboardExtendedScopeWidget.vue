<script setup lang="ts">
/**
 * 先行リリース（戦役 CMP-261201-2347 陣 A3-3）: 範囲外の機能に属するダッシュボードウィジェットを描画する入口。
 *
 * 部品は `utils/extendedScopeWidgets.ts` の部品表から遅延読み込みする（ダッシュボードから静的に参照しない）。
 * 親（ScopeDashboard・DashboardPersonalWidgetGrid）は BE のウィジェット一覧に載ったウィジェットだけを渡す
 * （閉鎖中は BE が載せないので本部品は描画されず、範囲外の部品の読み込みも API 呼び出しも起きない）。
 * props・イベントは `$attrs` のまま部品へ渡す。
 */
import { extendedScopeWidgetComponent } from '~/utils/extendedScopeWidgets'

defineOptions({ inheritAttrs: false })

const props = defineProps<{ widgetKey: string }>()

const component = computed(() => extendedScopeWidgetComponent(props.widgetKey))
</script>

<template>
  <component :is="component" v-if="component" v-bind="$attrs" />
</template>
