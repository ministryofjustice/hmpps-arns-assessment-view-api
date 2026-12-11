package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service.export

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.AssessmentVersionQueryResult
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
  private val parser: SanExportParser,
  private val repository: AssessmentExportRepository,
  private val objectMapper: ObjectMapper,
  private val transactionTemplate: TransactionTemplate,
) {
  // Upserts the assessment's one LATEST row.
  fun exportLatest(raw: JsonNode, oasysSetPk: Long) {
    val result: AssessmentVersionQueryResult = objectMapper.treeToValue(raw, AssessmentVersionQueryResult::class.java)
    // Fetched before the transaction, so no DB connection is held for the aap ui call
    val questionSet: QuestionSet = questionSetService.getQuestionSet(AssessmentType.SAN, result.formVersion)
    val assessment: JsonNode = parser.parse(result, questionSet, LATEST)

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

  companion object {
    const val LATEST: String = "LATEST"
  }
}
