package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service

import org.springframework.data.domain.Limit
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.AapApiClient
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.historicQueryTimestamp
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.OasysEvent
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.repository.SentencePlanRepository
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.repository.SnapshotRepairCandidate
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID

@Service
class SnapshotRepairService(
  private val aapApiClient: AapApiClient,
  private val sentencePlanRepository: SentencePlanRepository,
  private val mapper: SentencePlanMapper,
  private val timelineAuthorshipFetcher: TimelineAuthorshipFetcher,
  private val transactionTemplate: TransactionTemplate,
) {
  fun discover(afterSnapshotId: UUID?, limit: Int): List<SnapshotRepairCandidate> = sentencePlanRepository.findRepairCandidates(VERSION_CUTOFF_EVENT_NAMES, afterSnapshotId, Limit.of(limit))

  fun preview(target: SnapshotRepairTarget, fingerprint: SnapshotRepairFingerprint): SnapshotRepairEntry = SnapshotRepairEntry(target, inspect(target, fingerprint, approved = null))

  fun apply(approved: SnapshotRepairEntry, fingerprint: SnapshotRepairFingerprint): Boolean = inspect(approved.target, fingerprint, approved).changes.isNotEmpty()

  private fun inspect(
    target: SnapshotRepairTarget,
    fingerprint: SnapshotRepairFingerprint,
    approved: SnapshotRepairEntry?,
  ): SnapshotRepairProposal {
    val (id, version, expectedUpdatedAt, originalIncrementedAt) = target
    requireRepair(version > 0, "Repair requires a positive historical version")
    val observed = sentencePlanRepository.findByIdAndVersion(id, version).orElseThrow {
      SnapshotRepairRejected("Snapshot not found; run a fresh dry-run after checking the target")
    }
    val snapshotId = observed.snapshotId
    requireRepair(
      observed.updatedAt == expectedUpdatedAt && (approved == null || approved.proposal.snapshotId == snapshotId),
      STALE_TARGET,
    )
    val event = OasysEvent.entries.firstOrNull { it.name == observed.oasysEvent }
      ?: throw SnapshotRepairRejected("Snapshot has no recognized OASys event")
    val usesVersion = event.usesVersionCutoff()
    val asOf = if (usesVersion) {
      versionCutoff(version)
    } else {
      originalIncrementedAt ?: throw SnapshotRepairRejected("Missing originalIncrementedAt from the Coordinator event")
    }
    val effectiveCutoff = historicQueryTimestamp(asOf)
    val assessment = aapApiClient.queryAt(id, asOf) ?: throw SnapshotRepairRejected("AAP returned no historical assessment")
    requireRepair(assessment.assessmentUuid == id && assessment.assessmentType == SENTENCE_PLAN_ASSESSMENT_TYPE, "AAP returned an unexpected assessment")
    val authorship = timelineAuthorshipFetcher.fetchIfNeeded(assessment, effectiveCutoff)

    return checkNotNull(
      transactionTemplate.execute {
        val snapshot = sentencePlanRepository.lockByIdAndVersion(id, version) ?: throw SnapshotRepairRejected(STALE_TARGET)
        requireRepair(snapshot.snapshotId == snapshotId && snapshot.updatedAt == expectedUpdatedAt && snapshot.oasysEvent == event.name, STALE_TARGET)

        val replacements = mapper.mapRepairChildren(assessment, snapshot, authorship)
        val stored = RepairChildren(snapshot.agreements, snapshot.goals).index(fingerprint)
        val proposed = replacements.index(fingerprint)
        val changes = (stored.keys + proposed.keys).sorted().mapNotNull { item ->
          val operation = when {
            item !in stored -> RepairOperation.ADD
            item !in proposed -> RepairOperation.REMOVE
            stored[item] != proposed[item] -> RepairOperation.UPDATE
            else -> return@mapNotNull null
          }
          SnapshotRepairChange(item, operation)
        }
        val proposal = SnapshotRepairProposal(
          snapshotId = snapshotId,
          oasysEvent = event,
          cutoffSource = if (usesVersion) RepairCutoffSource.VERSION else RepairCutoffSource.COORDINATOR_EVENT,
          requestedCutoff = asOf,
          effectiveCutoff = effectiveCutoff,
          storedFingerprint = fingerprint.state(stored),
          proposedFingerprint = fingerprint.state(proposed),
          changes = changes,
        )
        if (approved != null) {
          requireRepair(approved.proposal == proposal, "Proposal changed; run a fresh dry-run")
          val removals = changes.filter { it.operation == RepairOperation.REMOVE }.map { it.item }.toSet()
          requireRepair(
            removals == approved.approvedRemovals.toSet() && removals.size == approved.approvedRemovals.size,
            "Each proposed removal must be explicitly approved",
          )
          if (changes.isNotEmpty()) {
            snapshot.agreements.clear()
            snapshot.goals.clear()
            sentencePlanRepository.flush()
            snapshot.agreements.addAll(replacements.agreements)
            snapshot.goals.addAll(replacements.goals)
          }
        }
        proposal
      },
    )
  }

  private fun SnapshotRepairFingerprint.state(items: Map<String, String>): String = seal("snapshot", items.flatMap { (item, digest) -> listOf(item, digest) })

  private fun requireRepair(condition: Boolean, reason: String) {
    if (!condition) throw SnapshotRepairRejected(reason)
  }

  private companion object {
    const val STALE_TARGET = "Snapshot changed; run a fresh dry-run after checking the target"
    val VERSION_CUTOFF_EVENT_NAMES = OasysEvent.entries.filter { it.usesVersionCutoff() }.map { it.name }.toSet()
  }
}

internal fun OasysEvent.usesVersionCutoff(): Boolean = when (this) {
  OasysEvent.AWAITING_DOUBLE_COUNTERSIGN, OasysEvent.COUNTERSIGNED, OasysEvent.DOUBLE_COUNTERSIGNED, OasysEvent.REJECTED -> true
  else -> false
}

internal fun versionCutoff(version: Long): LocalDateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(version), ZoneOffset.UTC)
