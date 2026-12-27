package com.mannschaft.app.resident.mapper;

import com.mannschaft.app.resident.dto.DwellingUnitResponse;
import com.mannschaft.app.resident.dto.InquiryResponse;
import com.mannschaft.app.resident.dto.PropertyListingResponse;
import com.mannschaft.app.resident.dto.ResidentDocumentResponse;
import com.mannschaft.app.resident.dto.ResidentResponse;
import com.mannschaft.app.resident.entity.DwellingUnitEntity;
import com.mannschaft.app.resident.entity.PropertyListingEntity;
import com.mannschaft.app.resident.entity.PropertyListingInquiryEntity;
import com.mannschaft.app.resident.entity.ResidentDocumentEntity;
import com.mannschaft.app.resident.entity.ResidentRegistryEntity;
import org.mapstruct.BeanMapping;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;
import org.mapstruct.Named;

import java.util.List;

/**
 * 住民台帳の Entity → DTO 変換マッパー。
 */
@Mapper(componentModel = "spring")
public interface ResidentMapper {

    DwellingUnitResponse toDwellingUnitResponse(DwellingUnitEntity entity);

    /** 管理者以外に見せる居室（管理者用の備考を null にする）。 */
    @Named("dwellingUnitWithoutNotes")
    @Mapping(target = "notes", ignore = true)
    DwellingUnitResponse toDwellingUnitResponseWithoutNotes(DwellingUnitEntity entity);

    List<DwellingUnitResponse> toDwellingUnitResponseList(List<DwellingUnitEntity> entities);

    ResidentResponse toResidentResponse(ResidentRegistryEntity entity);

    /** 本人用 API で返す本人の居住者情報（管理者用の備考を null にする）。 */
    @Named("residentWithoutNotes")
    @Mapping(target = "notes", ignore = true)
    ResidentResponse toResidentResponseWithoutNotes(ResidentRegistryEntity entity);

    /** 会員が自室の居住者一覧で見る自分の行。ここに挙げた項目だけを返し、他は null にする（F09.1 §2）。 */
    @Named("ownResidentForMember")
    @BeanMapping(ignoreByDefault = true)
    @Mapping(target = "id", source = "id")
    @Mapping(target = "dwellingUnitId", source = "dwellingUnitId")
    @Mapping(target = "residentType", source = "residentType")
    @Mapping(target = "lastName", source = "lastName")
    @Mapping(target = "firstName", source = "firstName")
    @Mapping(target = "moveInDate", source = "moveInDate")
    @Mapping(target = "ownershipRatio", source = "ownershipRatio")
    @Mapping(target = "isVerified", source = "isVerified")
    @Mapping(target = "verifiedAt", source = "verifiedAt")
    ResidentResponse toOwnResidentResponseForMember(ResidentRegistryEntity entity);

    /** 会員が自室の居住者一覧で見る同居人の行。ここに挙げた項目だけを返し、他は null にする（F09.1 §2）。 */
    @Named("cohabitantForMember")
    @BeanMapping(ignoreByDefault = true)
    @Mapping(target = "id", source = "id")
    @Mapping(target = "dwellingUnitId", source = "dwellingUnitId")
    @Mapping(target = "residentType", source = "residentType")
    @Mapping(target = "lastName", source = "lastName")
    @Mapping(target = "firstName", source = "firstName")
    ResidentResponse toCohabitantResponseForMember(ResidentRegistryEntity entity);

    List<ResidentResponse> toResidentResponseList(List<ResidentRegistryEntity> entities);

    ResidentDocumentResponse toDocumentResponse(ResidentDocumentEntity entity);

    List<ResidentDocumentResponse> toDocumentResponseList(List<ResidentDocumentEntity> entities);

    PropertyListingResponse toPropertyListingResponse(PropertyListingEntity entity);

    List<PropertyListingResponse> toPropertyListingResponseList(List<PropertyListingEntity> entities);

    InquiryResponse toInquiryResponse(PropertyListingInquiryEntity entity);

    List<InquiryResponse> toInquiryResponseList(List<PropertyListingInquiryEntity> entities);
}
