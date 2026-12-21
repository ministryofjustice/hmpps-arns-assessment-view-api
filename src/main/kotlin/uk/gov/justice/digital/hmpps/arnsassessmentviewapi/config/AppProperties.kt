package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.config

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties(prefix = "app")
data class AppProperties(
  val services: Services,
  val sentencePlanSync: SentencePlanSync,
  val sanExportSync: SanExportSync,
) {
  data class Services(
    val hmppsAuth: Endpoint,
    val coordinatorApi: Endpoint,
    val aapApi: Endpoint,
    val aapUi: Endpoint,
  ) {
    data class Endpoint(val baseUrl: String)
  }

  data class SentencePlanSync(
    val enabled: Boolean,
    val intervalMinutes: Long,
  )

  data class SanExportSync(
    val enabled: Boolean,
    val intervalMinutes: Long,
  )
}
