package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client

import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.bodyToMono
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.QuestionTextResponse
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export.AssessmentType

@Component
class AapUiClient(
  private val aapUiWebClient: WebClient,
) {
  /**
   * Returns the questions for a form version.
   */
  fun getQuestionSet(assessmentType: AssessmentType, productVersion: String): Map<String, List<QuestionTextResponse>> {
    log.info("Fetching {} {} question set from AAP UI", assessmentType, productVersion)

    val response: Map<String, List<QuestionTextResponse>>? = aapUiWebClient.get()
      .uri("/{form}/{version}/questions", formPath(assessmentType), productVersion)
      .accept(MediaType.APPLICATION_JSON)
      .retrieve()
      .bodyToMono<Map<String, List<QuestionTextResponse>>>()
      .block()

    if (response == null) {
      return emptyMap()
    }
    return response
  }

  private fun formPath(assessmentType: AssessmentType): String = when (assessmentType) {
    AssessmentType.SAN -> "strengths-and-needs"
  }

  companion object {
    private val log: Logger = LoggerFactory.getLogger(AapUiClient::class.java)
  }
}
