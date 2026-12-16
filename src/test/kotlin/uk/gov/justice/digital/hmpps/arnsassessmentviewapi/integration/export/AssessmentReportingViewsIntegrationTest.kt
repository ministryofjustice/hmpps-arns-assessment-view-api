package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.export

import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export.AssessmentExportEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export.AssessmentType
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.IntegrationTestBase
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.repository.export.AssessmentExportRepository
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDateTime
import java.util.UUID

class AssessmentReportingViewsIntegrationTest : IntegrationTestBase() {

  @Autowired
  private lateinit var repository: AssessmentExportRepository

  @Autowired
  private lateinit var objectMapper: ObjectMapper

  @Autowired
  private lateinit var jdbcTemplate: JdbcTemplate

  @BeforeEach
  fun setUp() {
    repository.deleteAllInBatch()
    repository.save(
      AssessmentExportEntity(
        assessmentUuid = ASSESSMENT_UUID,
        versionTimestamp = VERSION,
        oasysSetPk = 1000001L,
        assessmentType = AssessmentType.SAN,
        productVersion = "v1.0",
        assessment = objectMapper.readTree(ASSESSMENT_JSON),
        raw = objectMapper.createObjectNode(),
      ),
    )
  }

  @Test
  fun `assessment_vw exposes one row per export with the parsed fields`() {
    val row: Map<String, Any?> = jdbcTemplate.queryForMap("SELECT * FROM assessment_reporting.assessment_vw")

    assertThat(row["assessment_uuid"]).isEqualTo(ASSESSMENT_UUID)
    assertThat((row["version_timestamp"] as Timestamp).toInstant()).isEqualTo(VERSION)
    assertThat(row["oasys_set_pk"]).isEqualTo(1000001L)
    assertThat(row["assessment_type"]).isEqualTo("SAN")
    assertThat(row["product_version"]).isEqualTo("v1.0")
    assertThat((row["assessment_created"] as Timestamp).toLocalDateTime()).isEqualTo(LocalDateTime.parse("2026-11-02T09:12:03.123456"))
    assertThat((row["last_updated"] as Timestamp).toLocalDateTime()).isEqualTo(LocalDateTime.parse("2026-11-20T14:01:55.000001"))
    assertThat(row["state"]).isEqualTo("LATEST")
    assertThat(row["pathway"]).isNull()
    assertThat(row["created_by"]).isEqualTo("OASYS_CREATOR")
    assertThat(row["updated_by"]).isEqualTo("OASYS_UPDATER")
    assertThat(row["crn"]).isEqualTo("X123456")
    assertThat(row["noms"]).isEqualTo("A1234BC")
    assertThat(row["pnc"]).isEqualTo("2012/0123456A")
  }

  @Test
  fun `question_vw gives one row per answer, with collection items kept apart`() {
    val rows: List<Map<String, Any?>> = jdbcTemplate.queryForList(
      "SELECT * FROM assessment_reporting.question_vw ORDER BY question_code, collection_item_id, question_answer",
    )

    assertThat(rows.map { listOf(it["question_code"], it["question_answer"], it["collection_name"], it["collection_item_id"]) })
      .containsExactly(
        listOf("current_accommodation", "TEMPORARY", null, null),
        listOf("living_with", "FAMILY", null, null),
        listOf("living_with", "PARTNER", null, null),
        listOf("offence_analysis_victim_age", "AGE_18_TO_24", "OFFENCE_ANALYSIS_VICTIM", VICTIM_1),
        listOf("offence_analysis_victim_age", "AGE_65_AND_OVER", "OFFENCE_ANALYSIS_VICTIM", VICTIM_2),
      )
    val living: Map<String, Any?> = rows[1]
    assertThat(living["assessment_uuid"]).isEqualTo(ASSESSMENT_UUID)
    assertThat(living["section"]).isEqualTo("accommodation")
    assertThat(living["question_text"]).isEqualTo("Who is %1 living with?")
  }

  @Test
  fun `no view column uses an enum or other user-defined type`() {
    val userDefined: List<String?> = jdbcTemplate.queryForList(
      """
      SELECT table_name || '.' || column_name FROM information_schema.columns
      WHERE table_schema = 'assessment_reporting' AND table_name LIKE '%\_vw' AND data_type = 'USER-DEFINED'
      """,
      String::class.java,
    )

    assertThat(userDefined).isEmpty()
  }

  private companion object {
    val ASSESSMENT_UUID: UUID = UUID.fromString("5f2c1d4e-8a7b-4c3d-9e1f-0a1b2c3d4e5f")
    val VERSION: Instant = Instant.parse("2026-11-20T14:01:55.000001Z")
    const val VICTIM_1 = "2c3d4e5f-6a7b-4c8d-9e0f-1a2b3c4d5e6f"
    const val VICTIM_2 = "3d4e5f6a-7b8c-4d9e-8f0a-1b2c3d4e5f6a"

    val ASSESSMENT_JSON = """
      {
        "state": "LATEST",
        "createdAt": "2026-11-02T09:12:03.123456",
        "updatedAt": "2026-11-20T14:01:55.000001",
        "pathway": null,
        "createdBy": { "userId": "OASYS_CREATOR", "authSource": "OASYS" },
        "updatedBy": { "userId": "OASYS_UPDATER", "authSource": "OASYS" },
        "offender": { "crn": "X123456", "nomisId": "A1234BC", "pnc": "2012/0123456A" },
        "sections": [ { "key": "accommodation", "complete": true } ],
        "questions": [
          { "code": "current_accommodation", "section": "accommodation", "collection": null, "itemId": null,
            "text": "What type of accommodation does %1 currently have?", "values": ["TEMPORARY"] },
          { "code": "living_with", "section": "accommodation", "collection": null, "itemId": null,
            "text": "Who is %1 living with?", "values": ["FAMILY", "PARTNER"] },
          { "code": "offence_analysis_victim_age", "section": "offence-analysis",
            "collection": "OFFENCE_ANALYSIS_VICTIM", "itemId": "$VICTIM_1",
            "text": "Approximate age", "values": ["AGE_18_TO_24"] },
          { "code": "offence_analysis_victim_age", "section": "offence-analysis",
            "collection": "OFFENCE_ANALYSIS_VICTIM", "itemId": "$VICTIM_2",
            "text": "Approximate age", "values": ["AGE_65_AND_OVER"] }
        ]
      }
    """
  }
}
