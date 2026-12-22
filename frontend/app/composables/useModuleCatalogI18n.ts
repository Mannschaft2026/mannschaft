import type { ModuleCatalogItem } from '~/composables/useAdminDashboardApi'

/** API の原文を保ちながら、現在の言語にある機能カタログ翻訳を使う。 */
export function useModuleCatalogI18n() {
  const { locale, t, te } = useI18n()

  function translated(item: ModuleCatalogItem, field: 'name' | 'description'): string {
    const original = item[field] ?? ''
    if (locale.value === 'ja' || !item.slug) return original
    const key = `module_catalog.${item.slug}.${field}`
    const translation = te(key, locale.value) ? t(key) : ''
    return translation.trim() ? translation : original
  }

  return {
    moduleName: (item: ModuleCatalogItem) => translated(item, 'name'),
    moduleDescription: (item: ModuleCatalogItem) => translated(item, 'description'),
  }
}
