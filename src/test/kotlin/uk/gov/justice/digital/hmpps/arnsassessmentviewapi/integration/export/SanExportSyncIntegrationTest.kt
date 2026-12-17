package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.export

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.github.tomakehurst.wiremock.client.WireMock.containing
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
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
import java.sql.Timestamp
import java.time.Instant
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
    stubUsers(timeline(timelineItem("AssessmentAnswersUpdatedEvent", "OASYS_UPDATER")), timeline(timelineItem("AssessmentCreatedEvent", "OASYS_CREATOR")))
    stubSoftDeleted()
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
          "pathway": null,
          "createdBy": { "userId": "OASYS_CREATOR", "authSource": "OASYS" },
          "updatedBy": { "userId": "OASYS_UPDATER", "authSource": "OASYS" },
          "offender": { "crn": "X123456", "nomisId": "A1234BC", "pnc": null },
          "sections": [ { "key": "accommodation", "complete": true } ],
          "questions": [
            { "code": "current_accommodation", "section": "accommodation", "collection": null, "itemId": null,
              "text": "What type of accommodation does %1 currently have?", "values": ["TEMPORARY"] },
            { "code": "living_with", "section": "accommodation", "collection": null, "itemId": null,
              "text": "Who is %1 living with?", "values": ["FAMILY", "PARTNER"] },
            { "code": "offence_analysis_victim_age", "section": "offence-analysis",
              "collection": "OFFENCE_ANALYSIS_VICTIM", "itemId": "2c3d4e5f-6a7b-4c8d-9e0f-1a2b3c4d5e6f",
              "text": "Approximate age", "values": ["AGE_18_TO_24"] }
          ]
        }
        """,
      ),
    )
  }

  @Test
  fun `tags each victim's answers with their own collection item`() {
    val assessment: ObjectNode = sanAssessment()
    val victims: ArrayNode = assessment.path("collections").path(0).path("items") as ArrayNode
    val second: ObjectNode = victims.path(0).deepCopy()
    second.put("uuid", SECOND_VICTIM_UUID)
    (second.path("answers").path("offence_analysis_victim_age") as ObjectNode).put("value", "AGE_65_AND_OVER")
    victims.add(second)
    stubModifiedSince(assessment)

    syncService.sync()

    val victimAnswers: List<JsonNode> = repository.findAll().single().assessment.path("questions")
      .filter { it.path("collection").asText() == "OFFENCE_ANALYSIS_VICTIM" }
    assertThat(victimAnswers.map { it.path("itemId").asText() to it.path("values").path(0).asText() })
      .containsExactly(
        "2c3d4e5f-6a7b-4c8d-9e0f-1a2b3c4d5e6f" to "AGE_18_TO_24",
        SECOND_VICTIM_UUID to "AGE_65_AND_OVER",
      )
  }

  @Test
  fun `marks a section incomplete unless it is YES`() {
    val assessment: ObjectNode = sanAssessment()
    val properties: ObjectNode = assessment.path("properties") as ObjectNode
    properties.putObject("employment_education_section_complete").put("type", "Single").put("value", "NO")
    stubModifiedSince(assessment)

    syncService.sync()

    assertThat(repository.findAll().single().assessment.path("sections")).isEqualTo(
      objectMapper.readTree(
        """[ { "key": "accommodation", "complete": true }, { "key": "employment_education", "complete": false } ]""",
      ),
    )
  }

  @Test
  fun `still writes the row with null users when the timeline is empty`() {
    stubUsers(timeline(), timeline())
    stubModifiedSince(sanAssessment())

    syncService.sync()

    val assessment: JsonNode = repository.findAll().single().assessment
    assertThat(assessment.path("createdBy").isNull).isTrue()
    assertThat(assessment.path("updatedBy").isNull).isTrue()
  }

  @Test
  fun `keeps the watermark where it was when the timeline lookup fails`() {
    aapApi.stubTimelineQuery("{}", status = 500)
    stubModifiedSince(sanAssessment())

    syncService.sync()

    assertThat(repository.findAll()).isEmpty()
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM sync_state WHERE id = 'san_export'", Int::class.java)).isZero()
  }

  @Test
  fun `follows the cursor to the next page and keeps the same since`() {
    val second: ObjectNode = sanAssessment()
    second.put("assessmentUuid", SECOND_ASSESSMENT_UUID.toString())
    stubAssociations(ASSESSMENT_UUID, SECOND_ASSESSMENT_UUID)
    stubModifiedSincePages(sanAssessment(), second)

    syncService.sync()

    assertThat(repository.findAll().map { it.assessmentUuid }).containsExactlyInAnyOrder(ASSESSMENT_UUID, SECOND_ASSESSMENT_UUID)
    val queries: List<JsonNode> = modifiedSinceRequests()
    assertThat(queries.map { it.path("after").asText(null) }).containsExactlyInAnyOrder(null, PAGE_2_CURSOR)
    assertThat(queries.map { it.path("since") }.distinct()).hasSize(1)
  }

  @Test
  fun `keeps the existing watermark when a later page fails`() {
    jdbcTemplate.update("INSERT INTO sync_state (id, last_sync_started_at) VALUES ('san_export', ?)", Timestamp.from(WATERMARK))
    stubModifiedSincePages(sanAssessment(), null)

    assertThatThrownBy { syncService.sync() }

    val watermark: Timestamp = jdbcTemplate.queryForObject("SELECT last_sync_started_at FROM sync_state WHERE id = 'san_export'", Timestamp::class.java)!!
    assertThat(watermark.toInstant()).isEqualTo(WATERMARK)
  }

  @Test
  fun `marks the row SOFT_DELETED when a soft delete leaves nothing of the assessment`() {
    stubModifiedSince(sanAssessment())
    syncService.sync()

    stubModifiedSince()
    stubSoftDeleted(ASSESSMENT_UUID)
    stubLatest(blankAssessment())
    syncService.sync()

    val row: AssessmentExportEntity = repository.findAll().single()
    assertThat(row.assessment.path("state").asText()).isEqualTo("SOFT_DELETED")
    assertThat(row.assessment.path("questions")).hasSize(3)
  }

  @Test
  fun `re-exports the earlier state when a soft delete only rolls the assessment back`() {
    stubModifiedSince(sanAssessment())
    syncService.sync()

    val rolledBack: ObjectNode = sanAssessment()
    rolledBack.put("updatedAt", "2026-11-10T10:00:00")
    (rolledBack.path("answers") as ObjectNode).remove("living_with")
    stubModifiedSince()
    stubSoftDeleted(ASSESSMENT_UUID)
    stubLatest(rolledBack)
    coordinatorApi.stubEntityAssociations("""{"$ASSESSMENT_UUID": {"oasysAssessmentPk": "999", "regionPrisonCode": "LDN", "baseVersion": 1}}""")
    syncService.sync()

    val row: AssessmentExportEntity = repository.findAll().single()
    assertThat(row.assessment.path("state").asText()).isEqualTo("LATEST")
    assertThat(row.assessment.path("questions").map { it.path("code").asText() }).containsExactly("current_accommodation", "offence_analysis_victim_age")
    assertThat(row.versionTimestamp).isEqualTo(LocalDateTime.parse("2026-11-10T10:00:00").atZone(ZoneId.systemDefault()).toInstant())
    assertThat(row.oasysSetPk).isEqualTo(999L)
  }

  @Test
  fun `puts a soft-deleted assessment back to LATEST in the same row when it comes back`() {
    stubModifiedSince(sanAssessment())
    syncService.sync()
    stubModifiedSince()
    stubSoftDeleted(ASSESSMENT_UUID)
    stubLatest(blankAssessment())
    syncService.sync()

    val undeleted: ObjectNode = sanAssessment()
    undeleted.put("updatedAt", "2026-11-25T08:00:00")
    stubModifiedSince(undeleted)
    stubSoftDeleted()
    syncService.sync()

    val row: AssessmentExportEntity = repository.findAll().single()
    assertThat(row.assessment.path("state").asText()).isEqualTo("LATEST")
    assertThat(row.versionTimestamp).isEqualTo(LocalDateTime.parse("2026-11-25T08:00:00").atZone(ZoneId.systemDefault()).toInstant())
  }

  @Test
  fun `leaves the row alone and keeps the watermark when the latest version has no formVersion`() {
    stubModifiedSince(sanAssessment())
    syncService.sync()
    jdbcTemplate.update("DELETE FROM sync_state WHERE id = 'san_export'")

    val malformed: ObjectNode = sanAssessment()
    malformed.remove("formVersion")
    stubModifiedSince()
    stubSoftDeleted(ASSESSMENT_UUID)
    stubLatest(malformed)
    syncService.sync()

    assertThat(repository.findAll().single().assessment.path("state").asText()).isEqualTo("LATEST")
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM sync_state WHERE id = 'san_export'", Int::class.java)).isZero()
  }

  @Test
  fun `keeps the watermark where it was when the latest version lookup fails`() {
    stubModifiedSince()
    stubSoftDeleted(ASSESSMENT_UUID)
    aapApi.stubAssessmentVersionQuery("{}", status = 500)

    syncService.sync()

    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM sync_state WHERE id = 'san_export'", Int::class.java)).isZero()
  }

  @Test
  fun `keeps the watermark where it was when the soft-delete lookup fails`() {
    stubModifiedSince(sanAssessment())
    aapApi.stubSoftDeletedSinceQuery("{}", status = 500)

    assertThatThrownBy { syncService.sync() }

    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM sync_state WHERE id = 'san_export'", Int::class.java)).isZero()
  }

  @Test
  fun `takes the pathway from the SAN_ASSESSMENT_TYPE property`() {
    val assessment: ObjectNode = sanAssessment()
    (assessment.path("properties") as ObjectNode).putObject("SAN_ASSESSMENT_TYPE").put("type", "Single").put("value", "CUSTODY")
    stubModifiedSince(assessment)

    syncService.sync()

    assertThat(repository.findAll().single().assessment.path("pathway").asText()).isEqualTo("CUSTODY")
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

  @Test
  fun `keeps the watermark where it was when AAP sends a malformed response`() {
    aapApi.stubModifiedSinceQuery("""{"queries":[{"result":{}}]}""")

    assertThatThrownBy { syncService.sync() }.hasMessageContaining("no assessments array")

    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM sync_state WHERE id = 'san_export'", Int::class.java)).isZero()
  }

  private fun sanAssessment(): ObjectNode = objectMapper.readTree(fixture("aap-san-version-1.json")) as ObjectNode

  private fun stubModifiedSince(vararg assessments: JsonNode) {
    val result: ObjectNode = objectMapper.createObjectNode()
    result.putArray("assessments").addAll(assessments.toList())
    result.putNull("nextCursor")
    aapApi.stubModifiedSinceQuery("""{"queries":[{"result":$result}]}""")
  }

  // Page 1 points at page 2. A null second page makes page 2 fail with a 500.
  private fun stubModifiedSincePages(first: JsonNode, second: JsonNode?) {
    val page1: ObjectNode = objectMapper.createObjectNode()
    page1.putArray("assessments").add(first)
    page1.put("nextCursor", PAGE_2_CURSOR)
    aapApi.stubModifiedSinceQuery("""{"queries":[{"result":$page1}]}""")

    if (second == null) {
      aapApi.stubModifiedSinceQueryAfter(PAGE_2_CURSOR, "{}", status = 500)
      return
    }
    val page2: ObjectNode = objectMapper.createObjectNode()
    page2.putArray("assessments").add(second)
    page2.putNull("nextCursor")
    aapApi.stubModifiedSinceQueryAfter(PAGE_2_CURSOR, """{"queries":[{"result":$page2}]}""")
  }

  private fun stubAssociations(vararg uuids: UUID) {
    val associations: String = uuids.joinToString(",") { """"$it": {"oasysAssessmentPk": "1000001", "regionPrisonCode": "LDN", "baseVersion": 1}""" }
    coordinatorApi.stubEntityAssociations("{$associations}")
  }

  // The GetAssessmentsModifiedSinceQuery sent in each AAP request
  private fun modifiedSinceRequests(): List<JsonNode> = aapApi
    .findAll(postRequestedFor(urlEqualTo("/query")).withRequestBody(containing("GetAssessmentsModifiedSinceQuery")))
    .map { objectMapper.readTree(it.bodyAsString).path("queries").path(0) }

  private fun stubLatest(assessment: JsonNode) {
    aapApi.stubAssessmentVersionQuery("""{"queries":[{"result":$assessment}]}""")
  }

  // What AAP returns once every event is soft deleted: the assessment, but with nothing in it
  private fun blankAssessment(): ObjectNode {
    val blank: ObjectNode = sanAssessment()
    blank.put("formVersion", "")
    blank.put("updatedAt", blank.path("createdAt").asText())
    blank.putObject("answers")
    blank.putObject("properties")
    blank.putArray("collections")
    return blank
  }

  private fun stubSoftDeleted(vararg uuids: UUID) {
    val deleted: String = uuids.joinToString(",") { "\"$it\"" }
    aapApi.stubSoftDeletedSinceQuery("""{"queries":[{"result":{"assessments":[$deleted]}}]}""")
  }

  private fun stubUsers(newest: String, created: String) {
    aapApi.stubTimelineQuery(newest)
    aapApi.stubTimelineQueryForEvent("AssessmentCreatedEvent", created)
  }

  private fun timeline(vararg items: String): String = """{"queries":[{"result":{"timeline":[${items.joinToString(",")}],"pageInfo":{"pageNumber":0,"totalPages":1}}}]}"""

  private fun timelineItem(event: String, userId: String): String =
    """
    {"uuid": "${UUID.randomUUID()}", "timestamp": "2026-11-20T14:01:55", "assessment": "$ASSESSMENT_UUID", "event": "$event",
     "user": {"id": "${UUID.randomUUID()}", "name": "Some User", "userId": "$userId", "authSource": "OASYS"}}
    """

  private fun fixture(name: String): String = javaClass.getResource("/fixtures/export/$name")!!.readText()

  private companion object {
    val ASSESSMENT_UUID: UUID = UUID.fromString("5f2c1d4e-8a7b-4c3d-9e1f-0a1b2c3d4e5f")
    const val UPDATED_AT = "2026-11-20T14:01:55.000001"
    val SECOND_ASSESSMENT_UUID: UUID = UUID.fromString("6a3d2e5f-9b8c-4d4e-8f2a-1b2c3d4e5f60")
    const val PAGE_2_CURSOR = "7b4e3f6a-0c9d-4e5f-9a3b-2c3d4e5f6a71"
    val WATERMARK: Instant = Instant.parse("2026-12-01T09:00:00Z")
    const val SECOND_VICTIM_UUID = "3d4e5f6a-7b8c-4d9e-8f0a-1b2c3d4e5f6a"
  }
}
