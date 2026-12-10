package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration

import io.swagger.v3.core.util.Json31
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.security.SecurityScheme
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.expectBody
import java.time.LocalDate
import java.time.format.DateTimeFormatter

class OpenApiDocsTest : IntegrationTestBase() {
  @Test
  fun `open api docs are available`() {
    webTestClient.get()
      .uri("/swagger-ui/index.html?configUrl=/v3/api-docs")
      .accept(MediaType.APPLICATION_JSON)
      .exchange()
      .expectStatus().isOk
  }

  @Test
  fun `open api docs redirect to correct page`() {
    webTestClient.get()
      .uri("/swagger-ui.html")
      .accept(MediaType.APPLICATION_JSON)
      .exchange()
      .expectStatus().is3xxRedirection
      .expectHeader().value("Location") { assertThat(it).contains("/swagger-ui/index.html") }
  }

  @Test
  @Disabled("TODO Enable this test once you have an endpoint. It checks that endpoints appear on the OpenAPI spec.")
  fun `the open api json contains documentation`() {
    val openApi = fetchOpenApi()
    assertThat(openApi.paths).isNotEmpty
  }

  @Test
  fun `the open api json contains the version number`() {
    val openApi = fetchOpenApi()
    assertThat(openApi.info.version).startsWith(DateTimeFormatter.ISO_DATE.format(LocalDate.now()))
  }

  @Test
  fun `the open api json is valid`() {
    val openApi = fetchOpenApi()
    assertThat(openApi.openapi).isNotBlank()
    assertThat(openApi.info).isNotNull()
  }

  @Test
  @Disabled("TODO Enable this test once you have added security schema to OpenApiConfiguration.OpenAPi().components()")
  fun `the open api json path security requirements are valid`() {
    val openApi = fetchOpenApi()

    // The security requirements of each path don't appear to be validated like they are at https://editor.swagger.io/
    // We therefore need to grab all the valid security requirements and check that each path only contains those items
    val securityRequirements = openApi.security.flatMap { it.keys }
    openApi.paths.forEach { pathItem ->
      assertThat(pathItem.value.get.security.flatMap { it.keys }).isSubsetOf(securityRequirements)
    }
  }

  @ParameterizedTest
  @Disabled("TODO Enable this test once you have added security schema to OpenApiConfiguration.OpenAPi().components(). Add the security scheme / roles to @CsvSource")
  @CsvSource(value = ["security-scheme-name, ROLE_"])
  fun `the security scheme is setup for bearer tokens`(key: String, role: String) {
    val openApi = fetchOpenApi()
    val securityScheme = openApi.components.securitySchemes[key]!!

    assertThat(securityScheme.type).isEqualTo(SecurityScheme.Type.HTTP)
    assertThat(securityScheme.scheme).isEqualTo("bearer")
    assertThat(securityScheme.description).contains(role)
    assertThat(securityScheme.bearerFormat).isEqualTo("JWT")
    assertThat(openApi.security[0][key]).containsExactly("read")
  }

  @Test
  @Disabled("TODO Enable this test once you have an endpoint.")
  fun `all endpoints have a security scheme defined`() {
    val openApi = fetchOpenApi()
    val operationsWithoutSecurity = openApi.paths.values
      .flatMap { it.readOperations() }
      .filter { it.security == null }

    assertThat(operationsWithoutSecurity).isEmpty()
  }

  // swagger-parser doesn't yet support Jackson 3, so the spec is parsed directly with swagger-core's
  // own Jackson-3-based mapper (Json31), which is already pulled in transitively by springdoc.
  private fun fetchOpenApi(): OpenAPI {
    val json = webTestClient.get()
      .uri("/v3/api-docs")
      .accept(MediaType.APPLICATION_JSON)
      .exchange()
      .expectStatus().isOk
      .expectBody<String>()
      .returnResult()
      .responseBody!!

    return Json31.mapper().readValue(json, OpenAPI::class.java)
  }
}
