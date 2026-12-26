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

/** 居住者（BE ResidentResponse）。転出済みかどうかは `moveOutDate` の有無で決まる。 */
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
  moveInDate: string
  moveOutDate: string | null
  ownershipRatio: number | null
  isPrimary: boolean
  isVerified: boolean
  verifiedBy: number | null
  verifiedAt: string | null
  notes: string | null
  createdAt: string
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
