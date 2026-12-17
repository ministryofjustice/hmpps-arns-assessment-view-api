package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service.export

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.AapApiClient
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.AssessmentVersionQueryResult
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.TimelineUser
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export.AssessmentExportEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export.AssessmentType
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.repository.export.AssessmentExportRepository
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service.toInstant

/**
 * Writes SAN assessments to assessment_export. (the raw aap response and the parsed response)
 */
@Service
class SanExportService(
  private val questionSetService: QuestionSetService,
  private val aapApiClient: AapApiClient,
  private val parser: SanExportParser,
  private val repository: AssessmentExportRepository,
  private val objectMapper: ObjectMapper,
  private val transactionTemplate: TransactionTemplate,
) {
  // Upserts the assessment's one LATEST row.
  fun exportLatest(raw: JsonNode, oasysSetPk: Long) {
    val result: AssessmentVersionQueryResult = objectMapper.treeToValue(raw, AssessmentVersionQueryResult::class.java)
    // Fetched before the transaction, so no DB connection is held for the aap ui/api calls
    val questionSet: QuestionSet = questionSetService.getQuestionSet(AssessmentType.SAN, result.formVersion)
    val createdBy: TimelineUser? = createdBy(result)
    val updatedBy: TimelineUser? = updatedBy(result)
    val assessment: JsonNode = parser.parse(result, questionSet, LATEST, createdBy, updatedBy)

    transactionTemplate.executeWithoutResult {
      val updated: Int = repository.updateLatest(
        result.assessmentUuid,
        result.updatedAt.toInstant(),
        oasysSetPk,
        result.formVersion,
        objectMapper.writeValueAsString(assessment),
        objectMapper.writeValueAsString(raw),
      )
      if (updated == 0) {
        repository.save(
          AssessmentExportEntity(
            assessmentUuid = result.assessmentUuid,
            versionTimestamp = result.updatedAt.toInstant(),
            oasysSetPk = oasysSetPk,
            assessmentType = AssessmentType.SAN,
            productVersion = result.formVersion,
            assessment = assessment,
            raw = raw,
          ),
        )
      }
    }
  }

  // Find the SAN timeline event for the created by event
  private fun createdBy(result: AssessmentVersionQueryResult): TimelineUser? = aapApiClient
    .queryTimeline(result.assessmentUuid, includeEventTypes = setOf(ASSESSMENT_CREATED_EVENT), pageSize = 1)
    .timeline.firstOrNull()?.user

  // The timeline comes back newest first
  private fun updatedBy(result: AssessmentVersionQueryResult): TimelineUser? = aapApiClient
    .queryTimeline(result.assessmentUuid, pageSize = 1)
    .timeline.firstOrNull()?.user

  companion object {
    private const val ASSESSMENT_CREATED_EVENT: String = "AssessmentCreatedEvent"

    const val LATEST: String = "LATEST"
  }
}
