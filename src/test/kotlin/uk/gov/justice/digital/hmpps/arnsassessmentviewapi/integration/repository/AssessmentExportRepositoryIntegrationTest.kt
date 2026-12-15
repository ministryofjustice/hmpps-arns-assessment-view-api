package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.repository

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export.AssessmentExportEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export.AssessmentExportId
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export.AssessmentType
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.IntegrationTestBase
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.repository.export.AssessmentExportRepository
import java.sql.Timestamp
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

class AssessmentExportRepositoryIntegrationTest : IntegrationTestBase() {

  @Autowired
  private lateinit var repository: AssessmentExportRepository

  @Autowired
  private lateinit var jdbcTemplate: JdbcTemplate

  private val objectMapper = ObjectMapper()

  private val assessmentUuid = UUID.randomUUID()
  private val versionTimestamp = Instant.parse("2026-11-20T14:01:55.123Z")
  private val oasysSetPk = 2521500975L

  @BeforeEach
  fun clean() {
    repository.deleteAllInBatch()
  }

  @Test
  fun `saves and reloads an export, round-tripping the enum and both JSONB columns`() {
    val raw = fixture()
    val assessment = objectMapper.readTree("""{"state":"COUNTERSIGNED","sections":[{"name":"accommodation"}]}""")

    repository.saveAndFlush(export(assessment = assessment, raw = raw))

    val reloaded = repository.findById(AssessmentExportId(assessmentUuid, versionTimestamp)).orElseThrow()
    assertThat(reloaded.oasysSetPk).isEqualTo(oasysSetPk)
    assertThat(reloaded.assessmentType).isEqualTo(AssessmentType.SAN)
    assertThat(reloaded.productVersion).isEqualTo("v1.0")
    assertThat(reloaded.assessment).isEqualTo(assessment)
    assertThat(reloaded.raw).isEqualTo(raw)
    assertThat(reloaded.raw.at("/someFieldUnknownToViewApi/nested/2").asInt()).isEqualTo(3)

    val storedType = jdbcTemplate.queryForObject(
      "SELECT jsonb_typeof(raw) FROM assessment_reporting.assessment_export WHERE assessment_uuid = ?",
      String::class.java,
      assessmentUuid,
    )
    assertThat(storedType).isEqualTo("object")
  }

  @Test
  fun `rejects a second row for the same assessment version`() {
    repository.saveAndFlush(export())

    assertThatThrownBy {
      jdbcTemplate.update(
        """
        INSERT INTO assessment_reporting.assessment_export
          (assessment_uuid, version_timestamp, oasys_set_pk, assessment_type, product_version, assessment, raw)
        VALUES (?, ?, ?, 'SAN', 'v1.0', '{}'::jsonb, '{}'::jsonb)
        """.trimIndent(),
        assessmentUuid,
        Timestamp.from(versionTimestamp),
        oasysSetPk,
      )
    }.isInstanceOf(DataIntegrityViolationException::class.java)
  }

  @Test
  fun `allows many versions under the same OASys set`() {
    repository.saveAndFlush(export())
    repository.saveAndFlush(export(versionTimestamp = versionTimestamp.plus(1, ChronoUnit.DAYS)))

    assertThat(repository.findAll()).hasSize(2).allMatch { it.oasysSetPk == oasysSetPk }
  }

  private fun export(
    versionTimestamp: Instant = this.versionTimestamp,
    assessment: JsonNode = objectMapper.createObjectNode(),
    raw: JsonNode = fixture(),
  ) = AssessmentExportEntity(
    assessmentUuid = assessmentUuid,
    versionTimestamp = versionTimestamp,
    oasysSetPk = oasysSetPk,
    assessmentType = AssessmentType.SAN,
    productVersion = "v1.0",
    assessment = assessment,
    raw = raw,
  )

  private fun fixture(): JsonNode = javaClass.classLoader.getResourceAsStream("fixtures/export/aap-san-version-1.json")
    .use { objectMapper.readTree(it) }
}
