package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize

@JsonIgnoreProperties(ignoreUnknown = true)
class QuestionTextResponse(
  val code: String? = null,
  @JsonDeserialize(using = QuestionTextDeserializer::class)
  val text: String? = null,
)

// Text is a string, or [{ "when", "text" }] when the wording depends on earlier answers.
// For now only the first wording is kept (TODO: store every variant).
// WebClient decodes with Jackson 3, hence tools.jackson rather than com.fasterxml.
class QuestionTextDeserializer : ValueDeserializer<String?>() {
  override fun deserialize(parser: JsonParser, context: DeserializationContext): String? {
    val node: JsonNode = context.readTree(parser)
    return when {
      node.isString -> node.asString()
      node.isArray -> node.values().map { it.path("text") }.firstOrNull { it.isString && it.asString().isNotBlank() }?.asString()
      else -> null
    }
  }
}
