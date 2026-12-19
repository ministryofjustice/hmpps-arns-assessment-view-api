package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionTemplate
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.AapApiClient
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.SentencePlanEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.fixtures.agreementItem
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.fixtures.agreementsCollection
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.fixtures.assessment
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.fixtures.goalItem
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.fixtures.goalsCollection
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.AssociationPayload
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.CoordinatorEvent
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.DeleteFlagUpdatePayload
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.EventType
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.OasysEvent
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.VersionPayload
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.repository.SentencePlanRepository
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.Optional
import java.util.UUID

class SnapshotIngestServiceTest {

  private val aapApiClient: AapApiClient = mock()
  private val sentencePlanRepository: SentencePlanRepository = mock()
  private val mapper: SentencePlanMapper = mock()
  private val timelineAuthorshipFetcher: TimelineAuthorshipFetcher = mock()
  private val transactionTemplate: TransactionTemplate = mock()

  private val service = SnapshotIngestService(
    aapApiClient,
    sentencePlanRepository,
    mapper,
    timelineAuthorshipFetcher,
    transactionTemplate,
  )
  private val repair = SnapshotRepairService(aapApiClient, sentencePlanRepository, SentencePlanMapper(), timelineAuthorshipFetcher, transactionTemplate)
  private val fingerprint = SnapshotRepairFingerprint(Base64.getEncoder().encodeToString(ByteArray(32)))

  @ParameterizedTest
  @ValueSource(ints = [0, 1])
  fun `equal timestamps only attempt association correction`(affectedRows: Int) {
    val event = versionEvent()
    val payload = event.message as VersionPayload
    val incomingAsOf = payload.incrementedAt.toInstant()
    whenever(sentencePlanRepository.findByIdAndVersion(event.entityUuid, payload.version))
      .thenReturn(Optional.of(snapshot(event)))
    whenever(
      sentencePlanRepository.updateSnapshotAssociation(
        event.entityUuid,
        payload.version,
        incomingAsOf,
        payload.association.oasysAssessmentPk,
        payload.association.regionPrisonCode,
      ),
    ).thenReturn(affectedRows)

    service.ingestVersion(event, payload)

    verify(sentencePlanRepository).findByIdAndVersion(event.entityUuid, payload.version)
    verify(sentencePlanRepository).updateSnapshotAssociation(
      event.entityUuid,
      payload.version,
      incomingAsOf,
      payload.association.oasysAssessmentPk,
      payload.association.regionPrisonCode,
    )
    verifyNoMoreInteractions(sentencePlanRepository)
    verifyNoInteractions(aapApiClient, timelineAuthorshipFetcher, mapper, transactionTemplate)
  }

  @Test
  fun `older events remain skipped without association or content changes`() {
    val event = versionEvent()
    val payload = event.message as VersionPayload
    val existing = snapshot(event).apply { updatedAt = updatedAt.plusSeconds(1) }
    whenever(sentencePlanRepository.findByIdAndVersion(event.entityUuid, payload.version)).thenReturn(Optional.of(existing))

    service.ingestVersion(event, payload)

    verify(sentencePlanRepository).findByIdAndVersion(event.entityUuid, payload.version)
    verifyNoMoreInteractions(sentencePlanRepository)
    verifyNoInteractions(aapApiClient, timelineAuthorshipFetcher, mapper, transactionTemplate)
  }

  @Test
  fun `non-countersign repair queries the original event time even in a daylight saving gap`() {
    val event = versionEvent()
    val payload = event.message as VersionPayload
    val original = LocalDateTime.parse("2026-03-29T01:30:00")
    val stored = original.atZone(ZoneId.of("Europe/London")).toInstant()
    val target = snapshot(event).apply { updatedAt = stored }
    val source = assessment(event.entityUuid)
    val authorshipCutoff = original.plusNanos(999_000)
    val authorship = emptyMap<UUID, ItemAuthorship>()
    whenever(sentencePlanRepository.findByIdAndVersion(event.entityUuid, payload.version)).thenReturn(Optional.of(target))
    whenever(sentencePlanRepository.lockByIdAndVersion(event.entityUuid, payload.version)).thenReturn(target)
    whenever(aapApiClient.queryAt(event.entityUuid, original)).thenReturn(source)
    whenever(timelineAuthorshipFetcher.fetchIfNeeded(source, authorshipCutoff)).thenReturn(authorship)
    executeRepairTransaction()

    val entry = repair.preview(SnapshotRepairTarget(event.entityUuid, payload.version, stored, original), fingerprint)

    verify(aapApiClient).queryAt(event.entityUuid, original)
    verify(timelineAuthorshipFetcher).fetchIfNeeded(source, authorshipCutoff)
    assertThat(entry.proposal.requestedCutoff).isEqualTo(original)
    assertThat(entry.proposal.effectiveCutoff).isEqualTo(authorshipCutoff)
    assertThat(entry.proposal.cutoffSource).isEqualTo(RepairCutoffSource.COORDINATOR_EVENT)
  }

  @Test
  fun `non-countersign repair refuses to guess the original event timestamp`() {
    val event = versionEvent()
    val payload = event.message as VersionPayload
    val target = snapshot(event)
    whenever(sentencePlanRepository.findByIdAndVersion(event.entityUuid, payload.version)).thenReturn(Optional.of(target))

    val error = assertThrows<SnapshotRepairRejected> {
      repair.preview(SnapshotRepairTarget(event.entityUuid, payload.version, target.updatedAt), fingerprint)
    }

    assertThat(error).hasMessageContaining("originalIncrementedAt")
    verifyNoInteractions(aapApiClient, timelineAuthorshipFetcher, mapper, transactionTemplate)
  }

  @Test
  fun `repair refuses to write after a newer event wins during source lookup`() {
    val event = versionEvent()
    val payload = event.message as VersionPayload
    val target = snapshot(event)
    val stored = target.updatedAt
    val source = assessment(event.entityUuid)
    whenever(sentencePlanRepository.findByIdAndVersion(event.entityUuid, payload.version)).thenReturn(Optional.of(target))
    whenever(aapApiClient.queryAt(event.entityUuid, payload.incrementedAt)).thenReturn(source)
    whenever(sentencePlanRepository.lockByIdAndVersion(event.entityUuid, payload.version)).thenAnswer {
      target.apply { updatedAt = stored.plusSeconds(1) }
    }
    executeRepairTransaction()

    val error = assertThrows<SnapshotRepairRejected> {
      repair.preview(SnapshotRepairTarget(event.entityUuid, payload.version, stored, payload.incrementedAt), fingerprint)
    }

    assertThat(error).hasMessageContaining("Snapshot changed")
    verify(sentencePlanRepository).findByIdAndVersion(event.entityUuid, payload.version)
    verify(sentencePlanRepository).lockByIdAndVersion(event.entityUuid, payload.version)
    verifyNoMoreInteractions(sentencePlanRepository)
    verifyNoInteractions(mapper)
  }

  private fun executeRepairTransaction() {
    whenever(transactionTemplate.execute<SnapshotRepairProposal>(any())).thenAnswer {
      it.getArgument<TransactionCallback<SnapshotRepairProposal>>(0).doInTransaction(mock())
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = [true, false])
  fun `newer events and missing snapshots ingest assessment content`(hasExisting: Boolean) {
    val event = versionEvent()
    val payload = event.message as VersionPayload
    val existing = if (hasExisting) snapshot(event).apply { updatedAt = updatedAt.minusSeconds(1) } else null
    val authorshipCutoff = payload.incrementedAt.plusNanos(999_000)
    val source = assessment(event.entityUuid)
    val authorship = emptyMap<UUID, ItemAuthorship>()
    val mapped = snapshot(event)
    whenever(sentencePlanRepository.findByIdAndVersion(event.entityUuid, payload.version)).thenReturn(Optional.ofNullable(existing))
    whenever(sentencePlanRepository.lockByIdAndVersion(event.entityUuid, payload.version)).thenReturn(existing)
    whenever(aapApiClient.queryAt(event.entityUuid, payload.incrementedAt)).thenReturn(source)
    whenever(timelineAuthorshipFetcher.fetchIfNeeded(source, authorshipCutoff)).thenReturn(authorship)
    whenever(mapper.toEntity(source, payload, existing, authorship)).thenReturn(mapped)
    whenever(transactionTemplate.execute<Any?>(any())).thenAnswer { invocation ->
      @Suppress("UNCHECKED_CAST")
      (invocation.arguments[0] as TransactionCallback<Any?>).doInTransaction(mock<TransactionStatus>())
    }

    service.ingestVersion(event, payload)

    verify(aapApiClient).queryAt(event.entityUuid, payload.incrementedAt)
    verify(timelineAuthorshipFetcher).fetchIfNeeded(source, authorshipCutoff)
    verify(mapper).toEntity(source, payload, existing, authorship)
    verify(sentencePlanRepository).findByIdAndVersion(event.entityUuid, payload.version)
    verify(sentencePlanRepository).lockByIdAndVersion(event.entityUuid, payload.version)
    if (existing != null) verify(sentencePlanRepository).saveAndFlush(existing)
    verify(sentencePlanRepository).save(mapped)
    verifyNoMoreInteractions(sentencePlanRepository)
  }

  @ParameterizedTest
  @CsvSource("true, true", "true, false", "false, true", "false, false")
  fun `snapshot written during AAP lookup wins without replacing its content`(initiallyExists: Boolean, sameTimestamp: Boolean) {
    val event = versionEvent()
    val payload = event.message as VersionPayload
    val existing = snapshot(event).apply { updatedAt = updatedAt.minusSeconds(1) }.takeIf { initiallyExists }
    val agreement = agreementItem(notes = "Stored agreement note")
    val goal = goalItem(title = "Stored goal")
    val stored = assessment(event.entityUuid, collections = listOf(agreementsCollection(listOf(agreement)), goalsCollection(listOf(goal))))
    val creator = ItemAuthorship(createdBy = UUID.randomUUID(), updatedBy = null)
    val locked = SentencePlanMapper().toEntity(stored, payload, null, mapOf(agreement.uuid to creator, goal.uuid to creator)).apply {
      if (!sameTimestamp) updatedAt = updatedAt.plusSeconds(1)
      deleted = true
      oasysEvent = OasysEvent.COUNTERSIGNED.name
      oasysPk = "old-pk"
      regionCode = "OLD"
    }
    val identifier = locked.identifiers.single()
    val storedAgreement = locked.agreements.single()
    val storedGoal = locked.goals.single()
    val updatedAt = locked.updatedAt
    val createdAt = locked.createdAt
    val lastSyncedAt = locked.lastSyncedAt
    val source = assessment(event.entityUuid)
    whenever(sentencePlanRepository.findByIdAndVersion(event.entityUuid, payload.version)).thenReturn(Optional.ofNullable(existing))
    whenever(aapApiClient.queryAt(event.entityUuid, payload.incrementedAt)).thenReturn(source)
    whenever(timelineAuthorshipFetcher.fetchIfNeeded(source, payload.incrementedAt.plusNanos(999_000))).thenReturn(emptyMap())
    whenever(sentencePlanRepository.lockByIdAndVersion(event.entityUuid, payload.version)).thenReturn(locked)
    whenever(transactionTemplate.execute<Boolean>(any())).thenAnswer {
      it.getArgument<TransactionCallback<Boolean>>(0).doInTransaction(mock())
    }

    service.ingestVersion(event, payload)

    inOrder(sentencePlanRepository, aapApiClient, timelineAuthorshipFetcher).apply {
      verify(sentencePlanRepository).findByIdAndVersion(event.entityUuid, payload.version)
      verify(aapApiClient).queryAt(event.entityUuid, payload.incrementedAt)
      verify(timelineAuthorshipFetcher).fetchIfNeeded(source, payload.incrementedAt.plusNanos(999_000))
      verify(sentencePlanRepository).lockByIdAndVersion(event.entityUuid, payload.version)
    }
    verifyNoMoreInteractions(sentencePlanRepository)
    verifyNoInteractions(mapper)
    assertThat(locked.identifiers).containsExactly(identifier)
    assertThat(locked.agreements).containsExactly(storedAgreement)
    assertThat(locked.goals).containsExactly(storedGoal)
    assertThat(locked.updatedAt).isEqualTo(updatedAt)
    assertThat(locked.createdAt).isEqualTo(createdAt)
    assertThat(locked.lastSyncedAt).isEqualTo(lastSyncedAt)
    assertThat(locked.version).isEqualTo(payload.version)
    assertThat(locked.deleted).isTrue()
    assertThat(locked.oasysEvent).isEqualTo(OasysEvent.COUNTERSIGNED.name)
    assertThat(locked.oasysPk).isEqualTo(if (sameTimestamp) payload.association.oasysAssessmentPk else "old-pk")
    assertThat(locked.regionCode).isEqualTo(if (sameTimestamp) payload.association.regionPrisonCode else "OLD")
  }

  @ParameterizedTest
  @EnumSource(value = OasysEvent::class, names = ["AWAITING_DOUBLE_COUNTERSIGN", "COUNTERSIGNED", "DOUBLE_COUNTERSIGNED", "REJECTED"])
  fun `countersign outcomes query the original version timestamp`(outcome: OasysEvent) {
    val event = versionEvent()
    val payload = (event.message as VersionPayload).copy(oasysEvent = outcome)
    val versionTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(payload.version), ZoneOffset.UTC)
    val authorshipCutoff = versionTime.plusNanos(999_000)
    val source = assessment(event.entityUuid)
    val authorship = emptyMap<UUID, ItemAuthorship>()
    val mapped = snapshot(event)
    whenever(sentencePlanRepository.findByIdAndVersion(event.entityUuid, payload.version)).thenReturn(Optional.empty())
    whenever(aapApiClient.queryAt(event.entityUuid, versionTime)).thenReturn(source)
    whenever(timelineAuthorshipFetcher.fetchIfNeeded(source, authorshipCutoff)).thenReturn(authorship)
    whenever(mapper.toEntity(source, payload, null, authorship)).thenReturn(mapped)
    whenever(transactionTemplate.execute<Any?>(any())).thenAnswer { invocation ->
      @Suppress("UNCHECKED_CAST")
      (invocation.arguments[0] as TransactionCallback<Any?>).doInTransaction(mock<TransactionStatus>())
    }

    service.ingestVersion(event, payload)

    verify(aapApiClient).queryAt(event.entityUuid, versionTime)
    verify(timelineAuthorshipFetcher).fetchIfNeeded(source, authorshipCutoff)
    verify(mapper).toEntity(source, payload, null, authorship)
    verify(sentencePlanRepository).save(mapped)
  }

  @Test
  fun `association correction database failures propagate for retry`() {
    val event = versionEvent()
    val payload = event.message as VersionPayload
    val failure = DataAccessResourceFailureException("database unavailable")
    whenever(sentencePlanRepository.findByIdAndVersion(event.entityUuid, payload.version)).thenReturn(Optional.of(snapshot(event)))
    whenever(
      sentencePlanRepository.updateSnapshotAssociation(
        event.entityUuid,
        payload.version,
        payload.incrementedAt.toInstant(),
        payload.association.oasysAssessmentPk,
        payload.association.regionPrisonCode,
      ),
    ).thenThrow(failure)

    assertThat(assertThrows<DataAccessResourceFailureException> { service.ingestVersion(event, payload) }).isSameAs(failure)
    verifyNoInteractions(aapApiClient, timelineAuthorshipFetcher, mapper, transactionTemplate)
  }

  @Test
  fun `applyDeleteFlagUpdate forwards bounded range to the repository`() {
    val entityUuid = UUID.randomUUID()
    val event = deleteEvent(entityUuid, deleted = true, versionFrom = 100L, versionTo = 400L)

    service.applyDeleteFlagUpdate(event, event.message as DeleteFlagUpdatePayload)

    verify(sentencePlanRepository).markDeletedForRange(
      id = eq(entityUuid),
      deleted = eq(true),
      versionFrom = eq(100L),
      versionTo = eq(400L),
    )
  }

  @Test
  fun `applyDeleteFlagUpdate forwards open-ended range (versionTo=null) to the repository`() {
    val entityUuid = UUID.randomUUID()
    val event = deleteEvent(entityUuid, deleted = true, versionFrom = 400L, versionTo = null)

    service.applyDeleteFlagUpdate(event, event.message as DeleteFlagUpdatePayload)

    verify(sentencePlanRepository).markDeletedForRange(
      id = eq(entityUuid),
      deleted = eq(true),
      versionFrom = eq(400L),
      versionTo = eq(null),
    )
  }

  @Test
  fun `applyDeleteFlagUpdate forwards undelete (deleted=false)`() {
    val entityUuid = UUID.randomUUID()
    val event = deleteEvent(entityUuid, deleted = false, versionFrom = 100L, versionTo = 400L)

    service.applyDeleteFlagUpdate(event, event.message as DeleteFlagUpdatePayload)

    verify(sentencePlanRepository).markDeletedForRange(
      id = eq(entityUuid),
      deleted = eq(false),
      versionFrom = eq(100L),
      versionTo = eq(400L),
    )
  }

  private fun versionEvent(): CoordinatorEvent {
    val incrementedAt = LocalDateTime.parse("2026-06-12T14:00:00.123")
    return CoordinatorEvent(
      eventType = EventType.OASYS_VERSION_EVENT,
      entityType = "AAP_PLAN",
      entityUuid = UUID.randomUUID(),
      occurredAt = incrementedAt,
      message = VersionPayload(
        version = 100L,
        oasysEvent = OasysEvent.CREATED,
        incrementedAt = incrementedAt,
        deleted = false,
        association = AssociationPayload(oasysAssessmentPk = "corrected-pk", regionPrisonCode = null, baseVersion = 100L),
      ),
    )
  }

  private fun snapshot(event: CoordinatorEvent): SentencePlanEntity {
    val payload = event.message as VersionPayload
    return SentencePlanEntity(
      id = event.entityUuid,
      createdAt = payload.incrementedAt.toInstant(),
      updatedAt = payload.incrementedAt.toInstant(),
      version = payload.version,
      oasysEvent = payload.oasysEvent.name,
      oasysPk = "old-pk",
      regionCode = "OLD",
    )
  }

  private fun deleteEvent(
    entityUuid: UUID,
    deleted: Boolean,
    versionFrom: Long,
    versionTo: Long?,
  ): CoordinatorEvent = CoordinatorEvent(
    eventType = EventType.OASYS_DELETE_FLAG_UPDATE_EVENT,
    entityType = "AAP_PLAN",
    entityUuid = entityUuid,
    occurredAt = LocalDateTime.parse("2026-06-12T14:00:00"),
    message = DeleteFlagUpdatePayload(deleted = deleted, versionFrom = versionFrom, versionTo = versionTo),
  )
}
