package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service.export

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.AssessmentVersionQueryResult
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.Collection
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.IdentifierType
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.MultiValue
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.SingleValue
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.TimelineUser
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.Value

/**
 * Builds the readable assessment JSON from an AAP result.
 *
 * Only answered questions are included.
 * Repeating groups (e.g. one per victim) go under collections,
 */
@Component
class SanExportParser(
  private val objectMapper: ObjectMapper,
) {
  fun parse(
    result: AssessmentVersionQueryResult,
    questionSet: QuestionSet,
    state: String,
    createdBy: TimelineUser?,
    updatedBy: TimelineUser?,
  ): ObjectNode {
    val json: ObjectNode = objectMapper.createObjectNode()
    json.put("state", state)
    json.put("createdAt", result.createdAt.toString())
    json.put("updatedAt", result.updatedAt.toString())

    addUser(json, "createdBy", createdBy, result)
    addUser(json, "updatedBy", updatedBy, result)

    val offender: ObjectNode = json.putObject("offender")
    offender.put("crn", result.identifiers[IdentifierType.CRN])
    offender.put("nomisId", result.identifiers[IdentifierType.NOMIS_ID])

    addSections(json, result.properties)
    addQuestions(json, result.answers, questionSet)
    addCollections(json, result.collections, questionSet)
    return json
  }

  // From the <key>_section_complete properties. The key isn't always the section code
  private fun addSections(parent: ObjectNode, properties: Map<String, Value>) {
    val sections: ArrayNode = parent.putArray("sections")
    for ((name, value) in properties) {
      if (!name.endsWith(SECTION_COMPLETE_SUFFIX)) {
        continue
      }
      if (value !is SingleValue) {
        log.warn("Skipping section status {}: expected a single value", name)
        continue
      }
      val section: ObjectNode = sections.addObject()
      section.put("key", name.removeSuffix(SECTION_COMPLETE_SUFFIX))
      section.put("complete", value.value == "YES")
    }
  }

  private fun addQuestions(parent: ObjectNode, answers: Map<String, Value>, questionSet: QuestionSet) {
    val questions: ArrayNode = parent.putArray("questions")
    for ((code, value) in answers) {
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
  }

  // Items can hold their own collections, so this recurses
  private fun addCollections(parent: ObjectNode, collections: List<Collection>, questionSet: QuestionSet) {
    val collectionsNode: ArrayNode = parent.putArray("collections")
    for (collection in collections) {
      val collectionNode: ObjectNode = collectionsNode.addObject()
      collectionNode.put("name", collection.name)
      val items: ArrayNode = collectionNode.putArray("items")
      for (item in collection.items) {
        val itemNode: ObjectNode = items.addObject()
        itemNode.put("id", item.uuid.toString())
        addQuestions(itemNode, item.answers, questionSet)
        addCollections(itemNode, item.collections, questionSet)
      }
    }
  }

  // The source system's user id (OASys, not AAP's internal one)
  private fun addUser(parent: ObjectNode, field: String, user: TimelineUser?, result: AssessmentVersionQueryResult) {
    if (user == null) {
      log.warn("No {} user found on the timeline for assessment {}", field, result.assessmentUuid)
      parent.putNull(field)
      return
    }
    val node: ObjectNode = parent.putObject(field)
    node.put("userId", user.userId)
    node.put("authSource", user.authSource)
  }

  private fun valuesOf(value: Value): List<String> = when (value) {
    is SingleValue -> listOf(value.value)
    is MultiValue -> value.values
  }

  companion object {
    private const val SECTION_COMPLETE_SUFFIX: String = "_section_complete"

    private val log: Logger = LoggerFactory.getLogger(SanExportParser::class.java)
  }
}
