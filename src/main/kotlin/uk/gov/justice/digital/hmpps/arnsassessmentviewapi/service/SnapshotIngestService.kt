package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.AapApiClient
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.historicQueryTimestamp
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.SentencePlanEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.CoordinatorEvent
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.DeleteFlagUpdatePayload
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.OasysEvent
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.VersionPayload
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.repository.SentencePlanRepository
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID

@Service
class SnapshotIngestService(
  private val aapApiClient: AapApiClient,
  private val sentencePlanRepository: SentencePlanRepository,
  private val mapper: SentencePlanMapper,
  private val timelineAuthorshipFetcher: TimelineAuthorshipFetcher,
  private val transactionTemplate: TransactionTemplate,
) {

  fun ingestVersion(envelope: CoordinatorEvent, payload: VersionPayload) {
    val incomingAsOf = payload.incrementedAt.toInstant()
    val existing = sentencePlanRepository.findByIdAndVersion(envelope.entityUuid, payload.version).orElse(null)

    if (existing != null && existing.updatedAt > incomingAsOf) {
      log.info(
        "Snapshot at {}@{} is newer than incoming event (stored={}, incoming={}); skipping",
        envelope.entityUuid,
        payload.version,
        existing.updatedAt,
        incomingAsOf,
      )
      return
    }

    if (existing != null && existing.updatedAt == incomingAsOf) {
      val updated = sentencePlanRepository.updateSnapshotAssociation(
        id = envelope.entityUuid,
        version = payload.version,
        updatedAt = incomingAsOf,
        oasysPk = payload.association.oasysAssessmentPk,
        regionCode = payload.association.regionPrisonCode,
      )
      log.info(
        "Association-only replay affected {} rows for {}@{} (0 means unchanged or no longer eligible)",
        updated,
        envelope.entityUuid,
        payload.version,
      )
      return
    }

    val contentAsOf = contentAsOf(payload.oasysEvent, payload.version, payload.incrementedAt)
    val assessment = aapApiClient.queryAt(envelope.entityUuid, contentAsOf) ?: run {
      log.warn("AAP returned no assessment for {} @ {}; skipping", envelope.entityUuid, contentAsOf)
      return
    }

    val authorship = timelineAuthorshipFetcher.fetchIfNeeded(assessment, historicQueryTimestamp(contentAsOf))

    val written = transactionTemplate.execute {
      // Another event can win while AAP is being queried.
      val managed = sentencePlanRepository.lockByIdAndVersion(envelope.entityUuid, payload.version)
      if (managed != null && managed.updatedAt >= incomingAsOf) {
        if (managed.updatedAt == incomingAsOf) {
          managed.oasysPk = payload.association.oasysAssessmentPk
          managed.regionCode = payload.association.regionPrisonCode
        }
        return@execute false
      }
      if (managed != null) clearChildren(managed)
      val entity = mapper.toEntity(assessment, payload, managed, authorship)
      sentencePlanRepository.save(entity)
      true
    }

    log.info(
      "{} snapshot for {}@{} (oasysEvent={})",
      if (written == true) "Stored" else "Skipped content write for",
      envelope.entityUuid,
      payload.version,
      payload.oasysEvent,
    )
  }

  fun repairSnapshot(id: UUID, version: Long, expectedUpdatedAt: Instant, originalIncrementedAt: LocalDateTime? = null) {
    require(version > 0) { "Repair requires a positive historical snapshot version" }
    val target = sentencePlanRepository.findByIdAndVersion(id, version).orElseThrow {
      IllegalStateException("Snapshot $id@$version does not exist")
    }
    check(target.updatedAt == expectedUpdatedAt) { "Snapshot $id@$version has a different updated_at; inspect it before retrying" }
    val event = OasysEvent.entries.firstOrNull { it.name == target.oasysEvent }
    checkNotNull(event) { "Snapshot $id@$version has no recognized OASys event; cannot determine historical AAP time" }
    val asOf = contentAsOf(event, version, originalIncrementedAt)
    val assessment = checkNotNull(aapApiClient.queryAt(id, asOf)) { "AAP returned no assessment for $id at $asOf; nothing was changed" }
    check(assessment.assessmentUuid == id) { "AAP returned a different assessment for $id at $asOf; nothing was changed" }
    val authorship = timelineAuthorshipFetcher.fetchIfNeeded(assessment, historicQueryTimestamp(asOf))

    transactionTemplate.executeWithoutResult {
      val snapshot = sentencePlanRepository.lockByIdAndVersion(id, version)
      check(snapshot != null && snapshot.snapshotId == target.snapshotId && snapshot.updatedAt == expectedUpdatedAt && snapshot.oasysEvent == target.oasysEvent) {
        "Snapshot $id@$version changed during AAP lookup; inspect it before retrying"
      }
      clearChildren(snapshot)
      mapper.rebuildSnapshotChildren(assessment, snapshot, authorship)
    }
    log.info("Repaired snapshot {} for {}@{} using AAP as of {}", target.snapshotId, id, version, asOf)
  }

  private fun clearChildren(snapshot: SentencePlanEntity) {
    snapshot.identifiers.clear()
    snapshot.agreements.clear()
    snapshot.goals.clear()

    // Delete old children before inserting replacements with the same keys.
    sentencePlanRepository.saveAndFlush(snapshot)
  }

  private fun contentAsOf(event: OasysEvent, version: Long, eventTime: LocalDateTime?): LocalDateTime = when (event) {
    OasysEvent.AWAITING_DOUBLE_COUNTERSIGN,
    OasysEvent.COUNTERSIGNED,
    OasysEvent.DOUBLE_COUNTERSIGNED,
    OasysEvent.REJECTED,
    -> LocalDateTime.ofInstant(Instant.ofEpochMilli(version), ZoneOffset.UTC)
    else -> requireNotNull(eventTime) { "Repair of a $event snapshot requires --snapshot-repair.original-incremented-at from the Coordinator event" }
  }

  fun applyDeleteFlagUpdate(envelope: CoordinatorEvent, payload: DeleteFlagUpdatePayload) {
    val updated = sentencePlanRepository.markDeletedForRange(
      id = envelope.entityUuid,
      deleted = payload.deleted,
      versionFrom = payload.versionFrom,
      versionTo = payload.versionTo,
    )
    log.info(
      "Set deleted={} on {} rows for entity {} (versionFrom={} versionTo={})",
      payload.deleted,
      updated,
      envelope.entityUuid,
      payload.versionFrom,
      payload.versionTo,
    )
  }

  private companion object {
    private val log = LoggerFactory.getLogger(this::class.java)
  }
}
