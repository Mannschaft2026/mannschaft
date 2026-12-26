/** チーム・組織 API の基底パス。ID は既存のパス規則どおり無加工で連結する。 */
export function buildApiScopeBase(scopeType: 'team' | 'organization', scopeId: string): string {
  return scopeType === 'team' ? `/api/v1/teams/${scopeId}` : `/api/v1/organizations/${scopeId}`
}
