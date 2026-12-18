package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.service

import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.reactive.function.client.WebClientResponseException
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.AapUiClient
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export.AssessmentType
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.IntegrationTestBase
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.wiremock.AapUiExtension
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.wiremock.AapUiExtension.Companion.aapUi
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.wiremock.HmppsAuthApiExtension.Companion.hmppsAuth
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.repository.export.QuestionRepository
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service.export.QuestionSetService

@ExtendWith(AapUiExtension::class)
class QuestionSetServiceIntegrationTest : IntegrationTestBase() {

  @Autowired
  private lateinit var aapUiClient: AapUiClient

  @Autowired
  private lateinit var questionRepository: QuestionRepository

  @Autowired
  private lateinit var transactionTemplate: TransactionTemplate

  private val questionsPath = "/strengths-and-needs/v1.0/questions"

  @BeforeEach
  fun setUp() {
    hmppsAuth.stubGrantToken()
    aapUi.resetAll()
    questionRepository.deleteAllInBatch()
  }

  // A new instance has an empty in-memory cache, like a freshly started pod.
  private fun newService() = QuestionSetService(aapUiClient, questionRepository, transactionTemplate)

  private fun stubFixture() = aapUi.stubQuestionSet("strengths-and-needs", "v1.0", fixture())

  @Test
  fun `fetches the set from the AAP UI on first use and stores every question with its section`() {
    stubFixture()

    val questionSet = newService().getQuestionSet(AssessmentType.SAN, "v1.0")

    assertThat(questionSet.questions.keys).containsExactlyInAnyOrder(
      "short_term_accommodation_end_date",
      "type_of_settled_accommodation",
      "personal_relationships_community_children_details",
      "personal_relationships_community_parental_responsibilities",
    )
    val children = questionSet.questions["personal_relationships_community_children_details"]!!
    assertThat(children.section).isEqualTo("personal-relationships-and-community")
    assertThat(children.text).isEqualTo("Are there any children in %1 life?")

    val stored = questionRepository.findAll()
    assertThat(stored.map { Triple(it.questionCode, it.section, it.questionText) }).containsExactlyInAnyOrder(
      Triple("short_term_accommodation_end_date", "accommodation", "Enter expected end date (optional)"),
      Triple("type_of_settled_accommodation", "accommodation", "Select the type of settled accommodation"),
      Triple("personal_relationships_community_children_details", "personal-relationships-and-community", "Are there any children in %1 life?"),
      Triple("personal_relationships_community_parental_responsibilities", "personal-relationships-and-community", "Does %1 have any parenting responsibilities?"),
    )
    aapUi.verify(1, getRequestedFor(urlEqualTo(questionsPath)))
  }

  @Test
  fun `serves repeat lookups from memory without calling the AAP UI again`() {
    stubFixture()
    val service = newService()

    val first = service.getQuestionSet(AssessmentType.SAN, "v1.0")
    val second = service.getQuestionSet(AssessmentType.SAN, "v1.0")

    assertThat(second).isSameAs(first)
    aapUi.verify(1, getRequestedFor(urlEqualTo(questionsPath)))
  }

  @Test
  fun `after a restart refetches from the AAP UI but leaves stored rows untouched`() {
    stubFixture()
    newService().getQuestionSet(AssessmentType.SAN, "v1.0")
    val before = questionRepository.findAll().single { it.questionCode == "type_of_settled_accommodation" }

    // The same code comes back with different text and section.
    aapUi.resetAll()
    aapUi.stubQuestionSet(
      "strengths-and-needs",
      "v1.0",
      """{"other":[{"code":"type_of_settled_accommodation","text":"Changed"}]}""",
    )
    newService().getQuestionSet(AssessmentType.SAN, "v1.0")

    aapUi.verify(1, getRequestedFor(urlEqualTo(questionsPath)))
    val after = questionRepository.findAll().single { it.questionCode == "type_of_settled_accommodation" }
    assertThat(after.questionText).isEqualTo("Select the type of settled accommodation")
    assertThat(after.section).isEqualTo("accommodation")
    assertThat(after.importTimestamp).isEqualTo(before.importTimestamp)
  }

  @Test
  fun `adds questions missing from a version that is already stored`() {
    aapUi.stubQuestionSet("strengths-and-needs", "v1.0", """{"drug-use":[{"code":"drug_use","text":"Has %1 ever misused drugs?"}]}""")
    newService().getQuestionSet(AssessmentType.SAN, "v1.0")

    aapUi.stubQuestionSet(
      "strengths-and-needs",
      "v1.0",
      """{"drug-use":[{"code":"drug_use","text":"Has %1 ever misused drugs?"},{"code":"drug_use_details","text":"Give details"}]}""",
    )
    newService().getQuestionSet(AssessmentType.SAN, "v1.0")

    assertThat(questionRepository.findAll().map { it.questionCode }).containsExactlyInAnyOrder("drug_use", "drug_use_details")
  }

  @Test
  fun `fails without caching when the AAP UI returns an error`() {
    aapUi.stubQuestionSet("strengths-and-needs", "v9.9", "{}", status = 404)
    val service = newService()

    assertThatThrownBy { service.getQuestionSet(AssessmentType.SAN, "v9.9") }.isInstanceOf(WebClientResponseException.NotFound::class.java)

    // Nothing was cached, so the next lookup asks the AAP UI again
    assertThatThrownBy { service.getQuestionSet(AssessmentType.SAN, "v9.9") }.isInstanceOf(WebClientResponseException.NotFound::class.java)
    aapUi.verify(2, getRequestedFor(urlEqualTo("/strengths-and-needs/v9.9/questions")))
  }

  @Test
  fun `keeps the first section when a code appears in two sections`() {
    aapUi.stubQuestionSet(
      "strengths-and-needs",
      "v1.0",
      """{"drug-use":[{"code":"drug_use","text":"Has %1 ever misused drugs?"}],"alcohol-use":[{"code":"drug_use","text":"Duplicate"}]}""",
    )

    val questionSet = newService().getQuestionSet(AssessmentType.SAN, "v1.0")

    assertThat(questionSet.questions["drug_use"]!!.section).isEqualTo("drug-use")
    assertThat(questionRepository.findAll().single().section).isEqualTo("drug-use")
  }

  @Test
  fun `fails rather than caching an empty set`() {
    aapUi.stubQuestionSet("strengths-and-needs", "v1.0", "{}")
    val service = newService()

    assertThatThrownBy { service.getQuestionSet(AssessmentType.SAN, "v1.0") }.isInstanceOf(IllegalStateException::class.java)

    stubFixture()
    assertThat(service.getQuestionSet(AssessmentType.SAN, "v1.0").questions).hasSize(4)
  }

  @Test
  fun `inserting a question that already exists is a no-op`() {
    fun insert(text: String) = questionRepository.insertIfAbsent("SAN", "v1.0", "drug_use", "drug-use", text)

    assertThat(insert("First")).isEqualTo(1)
    assertThat(insert("Second")).isEqualTo(0)

    assertThat(questionRepository.findAll().single().questionText).isEqualTo("First")
  }

  @Test
  fun `keeps the first wording of a question whose text depends on earlier answers`() {
    aapUi.stubQuestionSet(
      "strengths-and-needs",
      "v1.0",
      """
      {"drug-use":[{"code":"drugs_reasons_for_use","text":[
        {"when":"missingText"},
        {"when":"anyDrugUsedInLastSixMonths","text":"Why does %1 use drugs?"},
        {"when":"not anyDrugUsedInLastSixMonths","text":"Why did %1 use drugs?"}
      ]}]}
      """,
    )

    val questionSet = newService().getQuestionSet(AssessmentType.SAN, "v1.0")

    assertThat(questionSet.questions["drugs_reasons_for_use"]!!.text).isEqualTo("Why does %1 use drugs?")
    assertThat(questionRepository.findAll().single().questionText).isEqualTo("Why does %1 use drugs?")
  }

  @Test
  fun `skips entries missing a code or text`() {
    aapUi.stubQuestionSet(
      "strengths-and-needs",
      "v1.0",
      """{"drug-use":[{"code":"drug_use","text":"Has %1 ever misused drugs?"},{"code":"drug_use_details"},{"text":"No code"},{"code":"blank","text":" "},{"code":"no_variants","text":[]},{"code":"object","text":{}}]}""",
    )

    val questionSet = newService().getQuestionSet(AssessmentType.SAN, "v1.0")

    assertThat(questionSet.questions.keys).containsExactly("drug_use")
    assertThat(questionRepository.findAll().map { it.questionCode }).containsExactly("drug_use")
  }

  private fun fixture(): String = javaClass.getResource("/fixtures/export/aap-ui-san-question-set-v1.json")!!.readText()
}
