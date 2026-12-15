package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service

import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component
import java.time.Instant
import java.time.LocalDateTime
import java.util.UUID

@Component
@Profile("snapshot-repair")
class SnapshotRepairRunner(
  private val snapshots: SnapshotIngestService,
  @param:Value("\${snapshot-repair.plan-id}") private val planId: UUID,
  @param:Value("\${snapshot-repair.version}") private val version: Long,
  @param:Value("\${snapshot-repair.expected-updated-at}") private val expectedUpdatedAt: String,
  @param:Value("\${snapshot-repair.original-incremented-at:}") private val originalIncrementedAt: String,
) : ApplicationRunner {
  override fun run(args: ApplicationArguments) {
    snapshots.repairSnapshot(
      planId,
      version,
      Instant.parse(expectedUpdatedAt),
      originalIncrementedAt.takeUnless(String::isEmpty)?.let(LocalDateTime::parse),
    )
  }
}
