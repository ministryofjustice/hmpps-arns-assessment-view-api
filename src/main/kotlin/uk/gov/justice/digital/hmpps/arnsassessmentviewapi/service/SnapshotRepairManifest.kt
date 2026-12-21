package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service

import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.FreeTextEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.FreeTextType
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.GoalEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.PlanAgreementEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.OasysEvent
import java.time.Instant
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class SnapshotRepairTarget(
  val planId: UUID,
  val version: Long,
  val expectedUpdatedAt: Instant,
  val originalIncrementedAt: LocalDateTime? = null,
)

data class SnapshotRepairManifest(val formatVersion: Int, val entries: List<SnapshotRepairEntry>) {
  companion object {
    const val FORMAT_VERSION = 1
  }
}

data class SnapshotRepairEntry(
  val target: SnapshotRepairTarget,
  val proposal: SnapshotRepairProposal,
  val approvedRemovals: List<String> = emptyList(),
)

data class SnapshotRepairProposal(
  val snapshotId: UUID,
  val oasysEvent: OasysEvent,
  val cutoffSource: RepairCutoffSource,
  val requestedCutoff: LocalDateTime,
  val effectiveCutoff: LocalDateTime,
  val storedFingerprint: String,
  val proposedFingerprint: String,
  val changes: List<SnapshotRepairChange>,
)

enum class RepairCutoffSource { VERSION, COORDINATOR_EVENT }

data class SnapshotRepairChange(val item: String, val operation: RepairOperation)

enum class RepairOperation { ADD, UPDATE, REMOVE }

internal class SnapshotRepairRejected(message: String) : IllegalStateException(message)

class SnapshotRepairFingerprint(encodedKey: String) {
  private val key = SecretKeySpec(
    Base64.getDecoder().decode(encodedKey).also { require(it.size >= 32) },
    "HmacSHA256",
  )

  internal fun seal(domain: String, values: Iterable<Any?>): String {
    val mac = Mac.getInstance(key.algorithm).apply { init(key) }
    // Length framing distinguishes null, empty and embedded separators.
    for (value in listOf(domain) + values) {
      // pgjdbc rounds timestamps to microseconds when writing child rows.
      val storedValue = if (value is Instant) value.plusNanos(500).truncatedTo(ChronoUnit.MICROS) else value
      val bytes = storedValue?.toString()?.toByteArray(Charsets.UTF_8)
      mac.update("${bytes?.size ?: -1}:".toByteArray(Charsets.US_ASCII))
      if (bytes != null) mac.update(bytes)
    }
    return HexFormat.of().formatHex(mac.doFinal())
  }
}

internal data class RepairChildren(val agreements: List<PlanAgreementEntity>, val goals: List<GoalEntity>) {
  fun index(fingerprint: SnapshotRepairFingerprint): Map<String, String> = buildMap {
    fun record(key: String, digest: String) {
      if (put(key, digest) != null) throw SnapshotRepairRejected("Duplicate repair child identity")
    }

    fun record(key: String, vararg fields: Any?) = record(key, fingerprint.seal("child", fields.asList()))

    fun textDigest(text: FreeTextEntity) = fingerprint.seal(
      "free-text",
      listOf(
        text.type,
        text.goalNoteType,
        text.text,
        text.textLength,
        text.textHash,
        text.createdAt,
        text.createdByUserId,
        text.createdByUserName,
        text.createdBySourceUserId,
        text.createdByAuthSource,
      ),
    )

    for (agreement in agreements) {
      val parent = "agreement/${agreement.sourceItemId}"
      record(
        parent,
        agreement.status,
        agreement.statusDate,
        agreement.createdAt,
        agreement.createdByUserId,
        agreement.createdByUserName,
        agreement.createdBySourceUserId,
        agreement.createdByAuthSource,
      )
      val legacyDetails = mutableListOf<String>()
      for (text in agreement.freeTexts) {
        val answerKey = text.agreementAnswerKey ?: "notes".takeIf { text.type == FreeTextType.AGREEMENT_NOTES }
        when {
          AGREEMENT_FREE_TEXT_ANSWERS.any { (key, type) -> key == answerKey && type == text.type } ->
            record("$parent/answer/$answerKey", textDigest(text))
          answerKey == null && text.type == FreeTextType.AGREEMENT_DETAILS -> legacyDetails.add(textDigest(text))
          else -> throw SnapshotRepairRejected("Unsupported stored agreement answer")
        }
      }
      // Old rows did not distinguish the two details fields. Do not guess which answer they were.
      legacyDetails.sorted().forEachIndexed { index, digest -> record("$parent/legacy-details/${index + 1}", digest) }
    }

    for (goal in goals) {
      val parent = "goal/${goal.sourceItemId}"
      record(
        parent,
        goal.title,
        goal.titleLength,
        goal.titleHash,
        goal.areaOfNeed,
        goal.targetDate,
        goal.status,
        goal.statusDate,
        goal.createdAt,
        goal.updatedAt,
        goal.goalOrder,
        goal.createdByUserId,
        goal.updatedByUserId,
        goal.createdByUserName,
        goal.createdBySourceUserId,
        goal.createdByAuthSource,
        goal.updatedBySourceUserId,
        goal.updatedByAuthSource,
      )
      for (step in goal.steps) {
        record(
          "$parent/step/${step.sourceItemId}",
          step.description,
          step.descriptionLength,
          step.descriptionHash,
          step.actor,
          step.status,
          step.statusDate,
          step.createdAt,
          step.createdByUserId,
          step.createdByUserName,
          step.createdBySourceUserId,
          step.createdByAuthSource,
        )
      }
      for (note in goal.freeTexts) {
        val sourceId = note.sourceItemId ?: throw SnapshotRepairRejected("Stored goal note has no source ID")
        record("$parent/note/$sourceId", textDigest(note))
      }
      for (related in goal.relatedAreasOfNeed) {
        record("$parent/related-area/${related.criminogenicNeed}")
      }
    }
  }.toSortedMap()
}
