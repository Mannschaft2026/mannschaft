import type { RecruitmentDistributionTargetType, RecruitmentVisibility } from '~/types/recruitment'

export const RECRUITMENT_TARGET_TYPES: readonly RecruitmentDistributionTargetType[] = [
  'MEMBERS', 'SUPPORTERS', 'FOLLOWERS', 'PUBLIC_FEED',
]

export function isRecruitmentTargetAllowed(visibility: RecruitmentVisibility, target: RecruitmentDistributionTargetType) {
  if (visibility === 'SCOPE_ONLY') return target !== 'PUBLIC_FEED'
  if (visibility === 'SUPPORTERS_ONLY') return target === 'SUPPORTERS'
  return true
}

export function canSaveRecruitmentTargets(
  visibility: RecruitmentVisibility,
  targets: readonly RecruitmentDistributionTargetType[],
) {
  return targets.length > 0 && targets.every(target => isRecruitmentTargetAllowed(visibility, target))
}

export function canPublishToRecruitmentTargets(
  visibility: RecruitmentVisibility,
  targets: readonly RecruitmentDistributionTargetType[],
) {
  if (visibility === 'FRIEND_TEAMS_ONLY') return true
  if (!canSaveRecruitmentTargets(visibility, targets)) return false
  if (visibility === 'PUBLIC') return targets.includes('PUBLIC_FEED')
  return true
}

export function getRecruitmentVisibilityKey(visibility: string | undefined) {
  switch (visibility) {
    case 'PUBLIC': return 'recruitment.visibility.public'
    case 'SCOPE_ONLY': return 'recruitment.visibility.scopeOnly'
    case 'SUPPORTERS_ONLY': return 'recruitment.visibility.supportersOnly'
    case 'FRIEND_TEAMS_ONLY': return 'recruitment.management.visibilityFriendTeams'
    case 'SELECTED_SCOPES': return 'recruitment.management.visibilitySelectedScopes'
    case 'CUSTOM_TEMPLATE': return 'recruitment.management.visibilityCustom'
    default: return 'recruitment.management.visibilityUnknown'
  }
}
