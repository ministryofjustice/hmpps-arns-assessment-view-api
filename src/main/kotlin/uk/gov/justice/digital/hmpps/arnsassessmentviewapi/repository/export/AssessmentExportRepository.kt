package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.repository.export

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export.AssessmentExportEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export.AssessmentExportId
import java.time.Instant
import java.util.UUID

@Repository
interface AssessmentExportRepository : JpaRepository<AssessmentExportEntity, AssessmentExportId> {
  // Moves the assessment's LATEST row to the new version in place. Returns 0 if it has none yet.
  // A SOFT_DELETED row counts too, so an undeleted assessment goes back to LATEST in the same row.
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
      WHERE assessment_uuid = :assessmentUuid AND assessment ->> 'state' IN ('LATEST', 'SOFT_DELETED')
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

  @Transactional
  @Modifying
  @Query(
    value = """
      UPDATE assessment_reporting.assessment_export
      SET assessment = jsonb_set(assessment, '{state}', '"SOFT_DELETED"'),
          export_timestamp = now()
      WHERE assessment_uuid IN (:assessmentUuids) AND assessment ->> 'state' = 'LATEST'
    """,
    nativeQuery = true,
  )
  fun markLatestSoftDeleted(@Param("assessmentUuids") assessmentUuids: Collection<UUID>): Int
}
