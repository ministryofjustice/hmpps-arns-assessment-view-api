package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.kotlinModule
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.boot.DefaultApplicationArguments
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.OasysEvent
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.repository.SnapshotRepairCandidate
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDateTime
import java.util.Base64
import java.util.UUID

@ExtendWith(OutputCaptureExtension::class)
class SnapshotRepairRunnerTest {
  @TempDir
  private lateinit var directory: Path

  private val snapshots: SnapshotRepairService = mock()
  private val json = ObjectMapper().registerModules(kotlinModule(), JavaTimeModule())
  private val options = DefaultApplicationArguments()
  private val key = Base64.getEncoder().encodeToString(ByteArray(32))

  @Test
  fun `dry-run writes a consumable manifest and keeps successful targets when another fails`() {
    val rejected = target()
    val accepted = target()
    val targets = directory.resolve("targets.json")
    val manifestPath = directory.resolve("manifest.json")
    json.writeValue(targets.toFile(), listOf(rejected, accepted))
    val preview = entry(accepted)
    whenever(snapshots.preview(eq(rejected), any())).thenThrow(SnapshotRepairRejected("Missing timeline authorship"))
    whenever(snapshots.preview(eq(accepted), any())).thenReturn(preview)

    val error = assertThrows<IllegalStateException> {
      SnapshotRepairRunner(snapshots, json, "dry-run", targets.toString(), manifestPath.toString(), 2, key).run(options)
    }

    assertThat(error).hasMessageContaining("1 snapshot repair target(s) failed")
    verify(snapshots, never()).apply(any(), any())
    val manifest = json.readValue(manifestPath.toFile(), SnapshotRepairManifest::class.java)
    assertThat(manifest.entries).containsExactly(preview)
    assertThat(manifest.entries.single().approvedRemovals).isEmpty()

    val approved = preview.copy(approvedRemovals = preview.proposal.changes.map { it.item })
    val approvalPath = directory.resolve("approved.json")
    json.writeValue(approvalPath.toFile(), manifest.copy(entries = listOf(approved)))
    whenever(snapshots.apply(eq(approved), any())).thenReturn(true)
    SnapshotRepairRunner(snapshots, json, "apply", approvalPath.toString(), "", 2, key).run(options)
    verify(snapshots).apply(eq(approved), any())
  }

  @Test
  fun `rejects an oversized batch before any target lookup or manifest creation`() {
    val targets = directory.resolve("targets.json")
    val manifest = directory.resolve("manifest.json")
    json.writeValue(targets.toFile(), listOf(target(), target()))

    assertThrows<IllegalArgumentException> {
      SnapshotRepairRunner(snapshots, json, "dry-run", targets.toString(), manifest.toString(), 1, key).run(options)
    }
    verifyNoInteractions(snapshots)
    assertThat(Files.exists(manifest)).isFalse()
  }

  @Test
  fun `discovery emits only changed candidates and reports the last scanned candidate even when it fails`(output: CapturedOutput) {
    val changed = target()
    val unchanged = target()
    val rejected = target()
    val lookahead = target()
    val rejectedCandidate = candidate(rejected)
    val cursor = UUID.randomUUID()
    whenever(snapshots.discover(cursor, 4)).thenReturn(listOf(candidate(changed), candidate(unchanged), rejectedCandidate, candidate(lookahead)))
    val preview = entry(changed)
    whenever(snapshots.preview(eq(changed), any())).thenReturn(preview)
    whenever(snapshots.preview(eq(unchanged), any())).thenReturn(entry(unchanged, emptyList()))
    whenever(snapshots.preview(eq(rejected), any())).thenThrow(SnapshotRepairRejected("Missing timeline authorship"))
    val manifestPath = directory.resolve("discovery.json")

    val error = assertThrows<IllegalStateException> {
      SnapshotRepairRunner(snapshots, json, "dry-run", "", manifestPath.toString(), 3, key, true, cursor.toString()).run(options)
    }

    assertThat(error).hasMessageContaining("1 snapshot repair target(s) failed")
    assertThat(json.readValue(manifestPath.toFile(), SnapshotRepairManifest::class.java).entries).containsExactly(preview)
    assertThat(output.all)
      .contains("${rejected.planId}@${rejected.version} expectedUpdatedAt=${rejected.expectedUpdatedAt}: REJECTED")
      .contains("scanned=3, reviewEntries=1, failed=1, lastScannedSnapshotId=${rejectedCandidate.snapshotId}, hasMore=true")
    verify(snapshots, never()).preview(eq(lookahead), any())
    verify(snapshots, never()).apply(any(), any())
  }

  @Test
  fun `discovery reports progress even when a whole page has no changes`(output: CapturedOutput) {
    val unchanged = target()
    val candidate = candidate(unchanged)
    whenever(snapshots.discover(null, 2)).thenReturn(listOf(candidate, candidate(target())))
    whenever(snapshots.preview(eq(unchanged), any())).thenReturn(entry(unchanged, emptyList()))
    val manifestPath = directory.resolve("no-changes.json")

    SnapshotRepairRunner(snapshots, json, "dry-run", "", manifestPath.toString(), 1, key, true).run(options)

    assertThat(json.readValue(manifestPath.toFile(), SnapshotRepairManifest::class.java).entries).isEmpty()
    assertThat(output.all).contains("scanned=1, reviewEntries=0, failed=0, lastScannedSnapshotId=${candidate.snapshotId}, hasMore=true")
  }

  @Test
  fun `discovery is rejected in apply mode`() {
    val runner = SnapshotRepairRunner(snapshots, json, "apply", "", "", 1, key, true)

    assertThrows<IllegalArgumentException> { runner.run(options) }
    verifyNoInteractions(snapshots)
  }

  private fun candidate(target: SnapshotRepairTarget): SnapshotRepairCandidate = object : SnapshotRepairCandidate {
    override val snapshotId = UUID.randomUUID()
    override val planId = target.planId
    override val version = target.version
    override val updatedAt = target.expectedUpdatedAt
  }

  private fun entry(
    target: SnapshotRepairTarget,
    changes: List<SnapshotRepairChange> = listOf(SnapshotRepairChange("goal/${UUID.randomUUID()}", RepairOperation.REMOVE)),
  ) = SnapshotRepairEntry(
    target,
    SnapshotRepairProposal(
      UUID.randomUUID(),
      OasysEvent.COUNTERSIGNED,
      RepairCutoffSource.VERSION,
      LocalDateTime.parse("2026-01-01T10:00:00"),
      LocalDateTime.parse("2026-01-01T10:00:00.000999"),
      "stored",
      "proposed",
      changes,
    ),
  )

  private fun target() = SnapshotRepairTarget(UUID.randomUUID(), 1, Instant.EPOCH)
}
