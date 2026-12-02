package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export

import com.fasterxml.jackson.databind.JsonNode
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.IdClass
import jakarta.persistence.Table
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.io.Serializable
import java.time.Instant
import java.util.UUID

data class AssessmentExportId(
  val assessmentUuid: UUID = UUID.randomUUID(),
  val versionTimestamp: Instant = Instant.EPOCH,
) : Serializable

@Entity
@Table(name = "assessment_export", schema = "assessment_reporting")
@IdClass(AssessmentExportId::class)
class AssessmentExportEntity(
  @Id
  @Column(name = "assessment_uuid", nullable = false)
  val assessmentUuid: UUID,

  @Id
  @Column(name = "version_timestamp", nullable = false)
  val versionTimestamp: Instant,

  @Column(name = "oasys_set_pk", nullable = false)
  var oasysSetPk: Long,

  @Column(name = "export_timestamp", nullable = false)
  var exportTimestamp: Instant = Instant.now(),

  @Enumerated(EnumType.STRING)
  @Column(name = "assessment_type", nullable = false)
  var assessmentType: AssessmentType,

  @Column(name = "product_version", nullable = false)
  var productVersion: String,

  @JdbcTypeCode(SqlTypes.JSON)
  @Column(name = "assessment", nullable = false)
  var assessment: JsonNode,

  // The original AAP response
  @JdbcTypeCode(SqlTypes.JSON)
  @Column(name = "raw", nullable = false)
  var raw: JsonNode,
)
