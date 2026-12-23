package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.MultiValue
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.SingleValue
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.SentencePlanEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.fixtures.agreementItem
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.fixtures.agreementsCollection
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.fixtures.assessment
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.fixtures.goalItem
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.fixtures.goalsCollection
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.fixtures.noteItem
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.fixtures.stepItem
import java.time.Instant
import java.util.Base64
import java.util.UUID

class SnapshotRepairMappingTest {
  private val mapper = SentencePlanMapper()
  private val plan = SentencePlanEntity(id = UUID.randomUUID(), createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH, version = 1)
  private val creator = ItemAuthorship(createdBy = UUID.randomUUID(), updatedBy = null)
  private val fingerprint = SnapshotRepairFingerprint(Base64.getEncoder().encodeToString(ByteArray(32)))

  @Test
  fun `rejects malformed or unsupported fields and missing nested authorship`() {
    val step = stepItem()
    val note = noteItem()
    val goal = goalItem(steps = listOf(step), notes = listOf(note))
    val agreement = agreementItem()
    val source = assessment(plan.id, collections = listOf(goalsCollection(listOf(goal)), agreementsCollection(listOf(agreement))))
    val authorship = listOf(goal, step, note, agreement).associate { it.uuid to creator }

    val invalidGoals = listOf(
      goal.copy(answers = goal.answers + ("target_date" to SingleValue("not a date"))),
      goal.copy(properties = goal.properties + ("status_date" to MultiValue(listOf("2026-01-01")))),
      goal.copy(answers = goal.answers + ("related_areas_of_need" to MultiValue(listOf("unknown-area")))),
      goal.copy(collections = goal.collections + goal.collections.first()),
      goal.copy(collections = listOf(goal.collections.first().copy(name = "UNSUPPORTED"))),
      goal.copy(collections = listOf(goal.collections.first().copy(items = listOf(step.copy(answers = step.answers - "actor"))))),
      goal.copy(collections = listOf(goal.collections.last().copy(items = listOf(note.copy(properties = note.properties + ("type" to MultiValue(emptyList()))))))),
    )
    for (invalidGoal in invalidGoals) {
      val invalid = source.copy(collections = listOf(goalsCollection(listOf(invalidGoal)), source.collections.last()))
      assertThrows<SnapshotRepairRejected> { mapper.mapRepairChildren(invalid, plan, authorship) }
    }

    val invalidAgreement = agreement.copy(answers = mapOf("notes" to MultiValue(listOf("not a single answer"))))
    assertThrows<SnapshotRepairRejected> {
      mapper.mapRepairChildren(source.copy(collections = listOf(agreementsCollection(listOf(invalidAgreement)))), plan, authorship)
    }
    assertThrows<SnapshotRepairRejected> { mapper.mapRepairChildren(source, plan, authorship - note.uuid) }
    assertThat(mapper.mapRepairChildren(source, plan, authorship).goals.single().freeTexts).hasSize(1)
  }

  @Test
  fun `compares source IDs with parent and answer key independently of local row IDs`() {
    val step = stepItem()
    val first = goalItem(steps = listOf(step))
    val second = goalItem()
    val agreement = agreementItem(detailsNo = "First detail", detailsCouldNotAnswer = "Second detail")
    val authorship = listOf(first, second, step, agreement).associate { it.uuid to creator }
    fun map(firstHasStep: Boolean, parent: SentencePlanEntity): Map<String, String> {
      val goals = listOf(
        first.copy(collections = first.collections.takeIf { firstHasStep }.orEmpty()),
        second.copy(collections = first.collections.takeUnless { firstHasStep }.orEmpty()),
      )
      val source = assessment(plan.id, collections = listOf(goalsCollection(goals), agreementsCollection(listOf(agreement))))
      return mapper.mapRepairChildren(source, parent, authorship).index(fingerprint)
    }
    val before = map(true, plan)
    val differentRowIds = SentencePlanEntity(id = plan.id, createdAt = plan.createdAt, updatedAt = plan.updatedAt, version = plan.version)
    assertThat(map(true, differentRowIds)).isEqualTo(before)
    val after = map(false, plan)
    assertThat(before.keys - after.keys).containsExactly("goal/${first.uuid}/step/${step.uuid}")
    assertThat(after.keys - before.keys).containsExactly("goal/${second.uuid}/step/${step.uuid}")
    assertThat(after).containsKeys("agreement/${agreement.uuid}/answer/details_no", "agreement/${agreement.uuid}/answer/details_could_not_answer")
  }
}
