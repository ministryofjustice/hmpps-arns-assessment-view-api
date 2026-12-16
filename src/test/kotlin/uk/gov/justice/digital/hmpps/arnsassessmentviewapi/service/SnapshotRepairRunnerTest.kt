package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.kotlinModule
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.boot.DefaultApplicationArguments
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.OasysEvent
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDateTime
import java.util.Base64
import java.util.UUID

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
    val preview = SnapshotRepairEntry(
      accepted,
      SnapshotRepairProposal(
        UUID.randomUUID(),
        OasysEvent.COUNTERSIGNED,
        RepairCutoffSource.VERSION,
        LocalDateTime.parse("2026-01-01T10:00:00"),
        LocalDateTime.parse("2026-01-01T10:00:00.000999"),
        "stored",
        "proposed",
        listOf(SnapshotRepairChange("goal/${UUID.randomUUID()}", RepairOperation.REMOVE)),
      ),
    )
    whenever(snapshots.preview(eq(rejected), any())).thenThrow(SnapshotRepairRejected("Missing timeline authorship"))
    whenever(snapshots.preview(eq(accepted), any())).thenReturn(preview)

    val error = assertThrows<IllegalStateException> {
      SnapshotRepairRunner(snapshots, json, "dry-run", targets, manifestPath.toString(), 2, key).run(options)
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
    SnapshotRepairRunner(snapshots, json, "apply", approvalPath, "", 2, key).run(options)
    verify(snapshots).apply(eq(approved), any())
  }

  @Test
  fun `rejects an oversized batch before any target lookup or manifest creation`() {
    val targets = directory.resolve("targets.json")
    val manifest = directory.resolve("manifest.json")
    json.writeValue(targets.toFile(), listOf(target(), target()))

    assertThrows<IllegalArgumentException> {
      SnapshotRepairRunner(snapshots, json, "dry-run", targets, manifest.toString(), 1, key).run(options)
    }
    verifyNoInteractions(snapshots)
    assertThat(Files.exists(manifest)).isFalse()
  }

  private fun target() = SnapshotRepairTarget(UUID.randomUUID(), 1, Instant.EPOCH)
}
