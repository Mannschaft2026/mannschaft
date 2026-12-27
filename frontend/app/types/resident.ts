export interface DwellingUnit {
  id: number
  teamId: number | null
  organizationId: number | null
  scopeType: string | null
  unitNumber: string
  floor: number | null
  unitType: string | null
  layout: string | null
  areaSqm: number | null
  notes: string | null
  residentCount: number
  createdAt: string
  updatedAt: string | null
}

/**
 * 居住者（BE ResidentResponse）。転出済みかどうかは `moveOutDate` の有無で決まる。
 * 管理者・副管理者以外が自室を見たときは、必ず入るのは id・dwellingUnitId・residentType・氏名だけで、見せない項目は null になる
 * （CMP-261226-0545）。
 */
export interface ResidentResponse {
  id: number
  dwellingUnitId: number
  userId: number | null
  residentType: string
  lastName: string
  firstName: string
  lastNameKana: string | null
  firstNameKana: string | null
  phone: string | null
  email: string | null
  emergencyContact: string | null
  moveInDate: string | null
  moveOutDate: string | null
  ownershipRatio: number | null
  isPrimary: boolean | null
  isVerified: boolean | null
  verifiedBy: number | null
  verifiedAt: string | null
  notes: string | null
  createdAt: string | null
}

export interface PropertyListing {
  id: number
  teamId: number
  dwellingUnitId: number | null
  title: string
  description: string | null
  rent: number | null
  deposit: number | null
  availableFrom: string | null
  status: 'ACTIVE' | 'CLOSED' | 'DRAFT'
  imageUrls: string[]
  createdAt: string
}
