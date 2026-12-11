package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.export

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestPropertySource
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export.AssessmentExportEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.IntegrationTestBase
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.wiremock.AapApiExtension
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.wiremock.AapApiExtension.Companion.aapApi
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.wiremock.AapUiExtension
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.wiremock.AapUiExtension.Companion.aapUi
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.wiremock.CoordinatorApiExtension
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.wiremock.CoordinatorApiExtension.Companion.coordinatorApi
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.wiremock.HmppsAuthApiExtension.Companion.hmppsAuth
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.repository.export.AssessmentExportRepository
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service.export.SanExportSyncService
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

@ExtendWith(AapApiExtension::class, CoordinatorApiExtension::class, AapUiExtension::class)
@TestPropertySource(
  properties = [
    "app.services.coordinator-api.base-url=http://localhost:8091",
    "app.services.aap-api.base-url=http://localhost:8092",
    "app.client.id=test-client",
    "app.client.secret=test-secret",
  ],
)
class SanExportSyncIntegrationTest : IntegrationTestBase() {

  @Autowired
  private lateinit var syncService: SanExportSyncService

  @Autowired
  private lateinit var repository: AssessmentExportRepository

  @Autowired
  private lateinit var objectMapper: ObjectMapper

  @Autowired
  private lateinit var jdbcTemplate: JdbcTemplate

  @BeforeEach
  fun setUp() {
    repository.deleteAllInBatch()
    jdbcTemplate.update("DELETE FROM sync_state WHERE id = 'san_export'")
    aapApi.resetAll()
    coordinatorApi.resetAll()
    aapUi.resetAll()
    hmppsAuth.stubGrantToken()
    coordinatorApi.stubEntityAssociations("""{"$ASSESSMENT_UUID": {"oasysAssessmentPk": "1000001", "regionPrisonCode": "LDN", "baseVersion": 1}}""")
    aapUi.stubQuestionSet("strengths-and-needs", "v1.0", fixture("aap-ui-san-question-set-sync.json"))
  }

  @Test
  fun `writes the LATEST row with the AAP response untouched and the parsed assessment`() {
    stubModifiedSince(sanAssessment())

    syncService.sync()

    val row: AssessmentExportEntity = repository.findAll().single()
    assertThat(row.assessmentUuid).isEqualTo(ASSESSMENT_UUID)
    assertThat(row.versionTimestamp).isEqualTo(LocalDateTime.parse(UPDATED_AT).atZone(ZoneId.systemDefault()).toInstant())
    assertThat(row.oasysSetPk).isEqualTo(1000001L)
    assertThat(row.productVersion).isEqualTo("v1.0")

    assertThat(row.raw).isEqualTo(sanAssessment())
    assertThat(row.raw.path("someFieldUnknownToViewApi").path("nested")).hasSize(3)

    assertThat(row.assessment).isEqualTo(
      objectMapper.readTree(
        """
        {
          "state": "LATEST",
          "createdAt": "2026-11-02T09:12:03.123456",
          "updatedAt": "$UPDATED_AT",
          "offender": { "crn": "X123456", "nomisId": "A1234BC" },
          "questions": [
            { "code": "current_accommodation", "section": "accommodation",
              "text": "What type of accommodation does %1 currently have?", "values": ["TEMPORARY"] },
            { "code": "living_with", "section": "accommodation",
              "text": "Who is %1 living with?", "values": ["FAMILY", "PARTNER"] }
          ]
        }
        """,
      ),
    )
  }

  @Test
  fun `replaces the LATEST row when the assessment is edited`() {
    stubModifiedSince(sanAssessment())
    syncService.sync()

    val edited: ObjectNode = sanAssessment()
    edited.put("updatedAt", "2026-11-25T08:00:00")
    stubModifiedSince(edited)
    syncService.sync()

    val row: AssessmentExportEntity = repository.findAll().single()
    assertThat(row.versionTimestamp).isEqualTo(LocalDateTime.parse("2026-11-25T08:00:00").atZone(ZoneId.systemDefault()).toInstant())
  }

  @Test
  fun `skips assessments the coordinator has no OASys link for`() {
    coordinatorApi.stubEntityAssociations("{}")
    stubModifiedSince(sanAssessment())

    syncService.sync()

    assertThat(repository.findAll()).isEmpty()
  }

  @Test
  fun `keeps the watermark where it was when an export fails, so it is retried`() {
    val assessment: ObjectNode = sanAssessment()
    assessment.put("formVersion", "v9.0")
    aapUi.stubQuestionSet("strengths-and-needs", "v9.0", "{}", status = 500)
    stubModifiedSince(assessment)

    syncService.sync()

    assertThat(repository.findAll()).isEmpty()
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM sync_state WHERE id = 'san_export'", Int::class.java)).isZero()
  }

  private fun sanAssessment(): ObjectNode = objectMapper.readTree(fixture("aap-san-version-1.json")) as ObjectNode

  private fun stubModifiedSince(vararg assessments: JsonNode) {
    val result: ObjectNode = objectMapper.createObjectNode()
    result.putArray("assessments").addAll(assessments.toList())
    result.putNull("nextCursor")
    aapApi.stubModifiedSinceQuery("""{"queries":[{"result":$result}]}""")
  }

  private fun fixture(name: String): String = javaClass.getResource("/fixtures/export/$name")!!.readText()

  private companion object {
    val ASSESSMENT_UUID: UUID = UUID.fromString("5f2c1d4e-8a7b-4c3d-9e1f-0a1b2c3d4e5f")
    const val UPDATED_AT = "2026-11-20T14:01:55.000001"
  }
}
