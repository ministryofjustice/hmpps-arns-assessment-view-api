package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service.export

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.AssessmentVersionQueryResult
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.IdentifierType
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.MultiValue
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.SingleValue
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.Value

/**
 * Builds the readable assessment JSON from an AAP result.
 *
 * Only answered questions are included.
 */
@Component
class SanExportParser(
  private val objectMapper: ObjectMapper,
) {
  fun parse(result: AssessmentVersionQueryResult, questionSet: QuestionSet, state: String): ObjectNode {
    val json: ObjectNode = objectMapper.createObjectNode()
    json.put("state", state)
    json.put("createdAt", result.createdAt.toString())
    json.put("updatedAt", result.updatedAt.toString())

    val offender: ObjectNode = json.putObject("offender")
    offender.put("crn", result.identifiers[IdentifierType.CRN])
    offender.put("nomisId", result.identifiers[IdentifierType.NOMIS_ID])

    val questions: ArrayNode = json.putArray("questions")
    for ((code, value) in result.answers) {
      val question: Question? = questionSet.questions[code]
      if (question == null) {
        // Still exported with no text, so the answer isn't lost
        log.warn("No question text for {} in {} {}", code, questionSet.assessmentType, questionSet.productVersion)
      }

      val node: ObjectNode = questions.addObject()
      node.put("code", code)
      node.put("section", question?.section)
      node.put("text", question?.text)
      val values: ArrayNode = node.putArray("values")
      for (answer in valuesOf(value)) {
        values.add(answer)
      }
    }
    return json
  }

  private fun valuesOf(value: Value): List<String> = when (value) {
    is SingleValue -> listOf(value.value)
    is MultiValue -> value.values
  }

  companion object {
    private val log: Logger = LoggerFactory.getLogger(SanExportParser::class.java)
  }
}
