package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto

import com.fasterxml.jackson.annotation.JsonIgnoreProperties

@JsonIgnoreProperties(ignoreUnknown = true)
class QuestionTextResponse(
  val code: String? = null,
  val text: String? = null,
)
