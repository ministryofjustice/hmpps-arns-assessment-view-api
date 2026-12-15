package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.wiremock

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import org.junit.jupiter.api.extension.AfterAllCallback
import org.junit.jupiter.api.extension.BeforeAllCallback
import org.junit.jupiter.api.extension.BeforeEachCallback
import org.junit.jupiter.api.extension.ExtensionContext

class AapUiExtension :
  BeforeAllCallback,
  AfterAllCallback,
  BeforeEachCallback {
  companion object {
    @JvmField
    val aapUi = AapUiMockServer()
  }

  override fun beforeAll(context: ExtensionContext) {
    aapUi.start()
  }

  override fun beforeEach(context: ExtensionContext) {
    aapUi.resetRequests()
  }

  override fun afterAll(context: ExtensionContext) {
    aapUi.stop()
  }
}

class AapUiMockServer : WireMockServer(WIREMOCK_PORT) {
  companion object {
    private const val WIREMOCK_PORT = 8093
  }

  fun stubQuestionSet(form: String, version: String, responseBody: String, status: Int = 200) {
    stubFor(
      get(urlEqualTo("/$form/$version/questions"))
        .willReturn(
          aResponse()
            .withHeader("Content-Type", "application/json")
            .withBody(responseBody)
            .withStatus(status),
        ),
    )
  }
}
