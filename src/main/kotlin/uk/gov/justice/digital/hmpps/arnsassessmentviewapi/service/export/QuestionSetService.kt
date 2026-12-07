package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service.export

import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.AapUiClient
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.QuestionTextResponse
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export.AssessmentType
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.repository.export.QuestionRepository
import java.util.concurrent.ConcurrentHashMap

class Question(
  val code: String,
  val section: String,
  val text: String,
)

class QuestionSet(
  val assessmentType: AssessmentType,
  val productVersion: String,
  val questions: Map<String, Question>, // Keyed by question code
)

/**
 * Question text per form version, fetched from the AAP UI and kept in memory.
 * On a miss we also add any missing questions to the question table
 */
@Service
class QuestionSetService(
  private val aapUiClient: AapUiClient,
  private val questionRepository: QuestionRepository,
  private val transactionTemplate: TransactionTemplate,
) {
  private val cache: MutableMap<Pair<AssessmentType, String>, QuestionSet> = ConcurrentHashMap()

  fun getQuestionSet(assessmentType: AssessmentType, productVersion: String): QuestionSet {
    val cacheKey: Pair<AssessmentType, String> = Pair(assessmentType, productVersion)

    val cached: QuestionSet? = cache[cacheKey]
    if (cached != null) {
      return cached
    }

    val response: Map<String, List<QuestionTextResponse>> = aapUiClient.getQuestionSet(assessmentType, productVersion)
    val questions: Map<String, Question> = toQuestions(response)
    if (questions.isEmpty()) {
      // Don't cache an empty set, or we'd be stuck with it until a restart
      throw IllegalStateException("No questions returned by the AAP UI for $assessmentType $productVersion")
    }
    writeToTable(questions, assessmentType, productVersion)

    val questionSet = QuestionSet(assessmentType, productVersion, questions)
    cache[cacheKey] = questionSet
    return questionSet
  }

  // Flattens the sections into one map by code. Skips (and warns about) entries with no code or
  // text, and duplicate codes, where the first section wins.
  private fun toQuestions(response: Map<String, List<QuestionTextResponse>>): Map<String, Question> {
    val questions: MutableMap<String, Question> = LinkedHashMap()
    for ((section, sectionQuestions) in response) {
      for (question in sectionQuestions) {
        val code: String? = question.code
        val text: String? = question.text
        if (code.isNullOrBlank() || text.isNullOrBlank()) {
          log.warn("Skipping question in section {} with missing code or text (code: {})", section, code)
          continue
        }
        val existing: Question? = questions[code]
        if (existing != null) {
          log.warn("Question {} appears in sections {} and {}; keeping {}", code, existing.section, section, existing.section)
          continue
        }
        questions[code] = Question(code, section, text)
      }
    }
    return questions
  }

  // Adds whatever isn't stored yet in one go.
  private fun writeToTable(questions: Map<String, Question>, assessmentType: AssessmentType, productVersion: String) {
    var inserted = 0
    transactionTemplate.executeWithoutResult {
      for (question in questions.values) {
        inserted += questionRepository.insertIfAbsent(assessmentType.name, productVersion, question.code, question.section, question.text)
      }
    }
    log.info("Stored {} new questions for {} {} ({} in set)", inserted, assessmentType, productVersion, questions.size)
  }

  companion object {
    private val log: Logger = LoggerFactory.getLogger(QuestionSetService::class.java)
  }
}
