/**
 * 募集の管理操作の立場（CMP-261217-1436 FE）。me/permissions の応答（EffectivePermissionsResponse）を立場ごとに固定する。
 *
 * - manage: BE の募集管理の門（RecruitmentManageAccessGate。在籍中の ADMIN か MANAGE_RECRUITMENTS を持つ在籍中の DEPUTY_ADMIN）を通るか
 * - inScope: スコープに在籍しているか（権限なしの表示を「権限がない」にするか「見つからない」にするか）
 * - scopeManager: ADMIN/DEPUTY_ADMIN か（キャンセルポリシーの管理は引き続きこの判定。F03.11 §13）
 *
 * SYSTEM_ADMIN はチームの外の人として扱う（部外者と同じ応答。docs/security/03_role_authority_model.md §3.6）。
 */
export interface RecruitmentManagePersona {
  label: string
  manage: boolean
  inScope: boolean
  scopeManager: boolean
  permissions: {
    roleName: string | null
    permissions: string[]
    scopeAdmin: boolean
    scopeAdminOrDeputy: boolean
    canManageRecruitments: boolean
  }
}

export const RECRUITMENT_MANAGE_PERSONAS: RecruitmentManagePersona[] = [
  {
    label: 'ADMIN',
    manage: true,
    inScope: true,
    scopeManager: true,
    permissions: {
      roleName: 'ADMIN', permissions: ['MANAGE_RECRUITMENTS', 'MANAGE_CONTENT'],
      scopeAdmin: true, scopeAdminOrDeputy: true, canManageRecruitments: true,
    },
  },
  {
    label: '権限ありの副管理者',
    manage: true,
    inScope: true,
    scopeManager: true,
    permissions: {
      roleName: 'DEPUTY_ADMIN', permissions: ['MANAGE_RECRUITMENTS'],
      scopeAdmin: false, scopeAdminOrDeputy: true, canManageRecruitments: true,
    },
  },
  {
    label: '権限なしの副管理者',
    manage: false,
    inScope: true,
    scopeManager: true,
    permissions: {
      roleName: 'DEPUTY_ADMIN', permissions: ['MANAGE_CONTENT'],
      scopeAdmin: false, scopeAdminOrDeputy: true, canManageRecruitments: false,
    },
  },
  {
    label: '一般メンバー',
    manage: false,
    inScope: true,
    scopeManager: false,
    permissions: {
      roleName: 'MEMBER', permissions: [],
      scopeAdmin: false, scopeAdminOrDeputy: false, canManageRecruitments: false,
    },
  },
  {
    label: 'サポーター',
    manage: false,
    inScope: true,
    scopeManager: false,
    permissions: {
      roleName: 'SUPPORTER', permissions: [],
      scopeAdmin: false, scopeAdminOrDeputy: false, canManageRecruitments: false,
    },
  },
  {
    label: 'SYSTEM_ADMIN（チーム外）',
    manage: false,
    inScope: false,
    scopeManager: false,
    permissions: {
      roleName: null, permissions: [],
      scopeAdmin: false, scopeAdminOrDeputy: false, canManageRecruitments: false,
    },
  },
]

/** 在籍を失ってロールと権限の行だけ残った ADMIN。権限の一覧は MANAGE_RECRUITMENTS を含むが、門は通らない。 */
export const RECRUITMENT_STALE_ADMIN: RecruitmentManagePersona = {
  label: '在籍していない ADMIN（ロールだけ残る）',
  manage: false,
  inScope: true,
  scopeManager: true,
  permissions: {
    roleName: 'ADMIN', permissions: ['MANAGE_RECRUITMENTS'],
    scopeAdmin: true, scopeAdminOrDeputy: true, canManageRecruitments: false,
  },
}
