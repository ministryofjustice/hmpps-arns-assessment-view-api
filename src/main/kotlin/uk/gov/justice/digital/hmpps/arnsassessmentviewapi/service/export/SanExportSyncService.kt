package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service.export

import com.fasterxml.jackson.databind.JsonNode
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.AapApiClient
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.CoordinatorApiClient
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.EntityAssociationDetails
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.SyncStateEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.repository.SyncStateRepository
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.repository.export.AssessmentExportRepository
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

/**
 * Keeps each SAN assessment's latest row up to date and pages through everything the aap says has changed
 * since the last run, gets the OASys PK from the coordinator
 */
@Service
class SanExportSyncService(
  private val aapApiClient: AapApiClient,
  private val coordinatorApiClient: CoordinatorApiClient,
  private val sanExportService: SanExportService,
  private val syncStateRepository: SyncStateRepository,
  private val assessmentExportRepository: AssessmentExportRepository,
) {
  fun sync() {
    val syncStartTime: Instant = Instant.now()

    val since: LocalDateTime = computeSince()
    log.info("SAN export sync starting (since={})", since)

    var exported = 0
    var skipped = 0
    var failed = 0
    var cursor: UUID? = null
    while (true) {
      val page: JsonNode = aapApiClient.queryModifiedSinceRaw(ASSESSMENT_TYPE, since, cursor, PAGE_SIZE)
      val assessments: List<JsonNode> = page.path("assessments").toList()

      if (assessments.isNotEmpty()) {
        val uuids: MutableList<UUID> = ArrayList()
        for (assessment in assessments) {
          uuids.add(UUID.fromString(assessment.path("assessmentUuid").asText()))
        }
        val associations: Map<UUID, EntityAssociationDetails> = coordinatorApiClient.getLatestAssociationDetails(uuids)

        for (i in assessments.indices) {
          val association: EntityAssociationDetails? = associations[uuids[i]]
          if (association == null) {
            skipped++
            continue
          }
          try {
            sanExportService.exportLatest(assessments[i], association.oasysAssessmentPk.toLong())
            exported++
          } catch (ex: Exception) {
            failed++
            log.warn("SAN export failed for assessment {}", uuids[i], ex)
          }
        }
      }

      val nextCursor: JsonNode = page.path("nextCursor")
      if (nextCursor.isMissingNode || nextCursor.isNull) {
        break
      }
      cursor = UUID.fromString(nextCursor.asText())
    }

    failed += applySoftDeletes(since)

    if (failed == 0) {
      persistSyncStartTime(syncStartTime)
    }
    log.info("SAN export sync complete: exported={} skipped={} failed={} (since={})", exported, skipped, failed, since)
  }

  // AAP leaves soft deletes out of the modified since results, so they're asked for separately.
  // A soft delete rolls the assessment back to a point in time: if that's before it was created it's
  // gone (blank formVersion), otherwise it's still there in an earlier state, so export that instead.
  // Returns how many failed.
  private fun applySoftDeletes(since: LocalDateTime): Int {
    val uuids: List<UUID> = aapApiClient.querySoftDeletedSince(ASSESSMENT_TYPE, since)
    if (uuids.isEmpty()) {
      return 0
    }
    val associations: Map<UUID, EntityAssociationDetails> = coordinatorApiClient.getLatestAssociationDetails(uuids)

    var deleted = 0
    var rolledBack = 0
    var failed = 0
    for (uuid in uuids) {
      try {
        val latest: JsonNode = aapApiClient.queryLatestRaw(uuid)
        if (latest.path("formVersion").asText().isBlank()) {
          deleted += assessmentExportRepository.markLatestSoftDeleted(listOf(uuid))
          continue
        }
        val association: EntityAssociationDetails? = associations[uuid]
        if (association == null) {
          log.warn("SAN assessment {} was rolled back but has no OASys link, so it wasn't re-exported", uuid)
          continue
        }
        sanExportService.exportLatest(latest, association.oasysAssessmentPk.toLong())
        rolledBack++
      } catch (ex: Exception) {
        failed++
        log.warn("SAN soft delete failed for assessment {}", uuid, ex)
      }
    }
    log.info("SAN soft deletes: deleted={} rolledBack={} failed={}", deleted, rolledBack, failed)
    return failed
  }

  private fun computeSince(): LocalDateTime {
    val state: SyncStateEntity? = syncStateRepository.findById(SYNC_STATE_KEY).orElse(null)
    if (state == null || state.lastSyncStartedAt == null) {
      return EPOCH
    }
    return state.lastSyncStartedAt!!.minus(WATERMARK_BUFFER).atZone(ZoneId.systemDefault()).toLocalDateTime()
  }

  private fun persistSyncStartTime(syncStartTime: Instant) {
    val state: SyncStateEntity = syncStateRepository.findById(SYNC_STATE_KEY).orElseGet { SyncStateEntity(id = SYNC_STATE_KEY) }
    state.lastSyncStartedAt = syncStartTime
    syncStateRepository.save(state)
  }

  companion object {
    private const val ASSESSMENT_TYPE: String = "STRENGTHS_AND_NEEDS"
    private const val PAGE_SIZE: Int = 50
    private const val SYNC_STATE_KEY: String = "san_export"

    private val WATERMARK_BUFFER: Duration = Duration.ofMinutes(1)
    private val EPOCH: LocalDateTime = LocalDateTime.of(1970, 1, 1, 0, 0)

    private val log: Logger = LoggerFactory.getLogger(SanExportSyncService::class.java)
  }
}
