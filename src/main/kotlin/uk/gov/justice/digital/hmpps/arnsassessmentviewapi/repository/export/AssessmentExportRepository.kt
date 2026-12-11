package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.repository.export

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export.AssessmentExportEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export.AssessmentExportId
import java.time.Instant
import java.util.UUID

@Repository
interface AssessmentExportRepository : JpaRepository<AssessmentExportEntity, AssessmentExportId> {
  // Moves the assessment's LATEST row to the new version in place. Returns 0 if it has none yet.
  @Modifying
  @Query(
    value = """
      UPDATE assessment_reporting.assessment_export
      SET version_timestamp = :versionTimestamp,
          oasys_set_pk = :oasysSetPk,
          export_timestamp = now(),
          product_version = :productVersion,
          assessment = CAST(:assessment AS jsonb),
          raw = CAST(:raw AS jsonb)
      WHERE assessment_uuid = :assessmentUuid AND assessment ->> 'state' = 'LATEST'
    """,
    nativeQuery = true,
  )
  fun updateLatest(
    @Param("assessmentUuid") assessmentUuid: UUID,
    @Param("versionTimestamp") versionTimestamp: Instant,
    @Param("oasysSetPk") oasysSetPk: Long,
    @Param("productVersion") productVersion: String,
    @Param("assessment") assessment: String,
    @Param("raw") raw: String,
  ): Int
}
