package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE

@Component
@Profile("snapshot-repair")
class SnapshotRepairRunner(
  private val snapshots: SnapshotRepairService,
  objectMapper: ObjectMapper,
  @param:Value("\${snapshot-repair.mode:dry-run}") private val mode: String,
  @param:Value("\${snapshot-repair.input}") private val input: Path,
  @param:Value("\${snapshot-repair.output:}") private val output: String,
  @param:Value("\${snapshot-repair.limit:25}") private val limit: Int,
  @param:Value("\${snapshot-repair.fingerprint-key:}") private val fingerprintKey: String,
) : ApplicationRunner {
  private val json = objectMapper.copy()
    .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    .enable(
      DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
      DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
      DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
    )
    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)

  override fun run(args: ApplicationArguments) {
    require(mode in setOf("dry-run", "apply")) { "snapshot-repair.mode must be dry-run or apply" }
    require(limit in 1..500) { "snapshot-repair.limit must be between 1 and 500" }
    val fingerprint = try {
      SnapshotRepairFingerprint(fingerprintKey)
    } catch (_: IllegalArgumentException) {
      throw IllegalArgumentException("snapshot-repair.fingerprint-key must be a Base64-encoded secret of at least 32 bytes")
    }

    val failed = if (mode == "dry-run") dryRun(fingerprint) else apply(fingerprint)
    check(failed == 0) { "$failed snapshot repair target(s) failed; see per-target outcomes" }
  }

  private fun dryRun(fingerprint: SnapshotRepairFingerprint): Int {
    require(output.isNotBlank()) { "Dry-run requires snapshot-repair.output" }
    val targets = readInput { json.readerForListOf(SnapshotRepairTarget::class.java).readValue<List<SnapshotRepairTarget>>(it) }
    validateBatch(targets)
    val entries = mutableListOf<SnapshotRepairEntry>()
    val failed = try {
      Files.newOutputStream(Path.of(output), CREATE_NEW, WRITE).use { stream ->
        val failures = process(targets) { target ->
          val entry = snapshots.preview(target, fingerprint)
          entries.add(entry)
          "PREVIEWED (${entry.proposal.changes.size} changes)"
        }
        json.writerWithDefaultPrettyPrinter().writeValue(stream, SnapshotRepairManifest(SnapshotRepairManifest.FORMAT_VERSION, entries))
        failures
      }
    } catch (_: IOException) {
      throw IllegalStateException("Could not create or write a new repair manifest")
    }
    return failed
  }

  private fun apply(fingerprint: SnapshotRepairFingerprint): Int {
    require(output.isBlank()) { "Apply reads the approved manifest from snapshot-repair.input and does not take an output path" }
    val manifest = readInput { json.readValue(it, SnapshotRepairManifest::class.java) }
    require(manifest.formatVersion == SnapshotRepairManifest.FORMAT_VERSION) { "Unsupported repair manifest version; run a fresh dry-run" }
    validateBatch(manifest.entries.map { it.target })
    val byTarget = manifest.entries.associateBy { it.target }
    return process(byTarget.keys) { target ->
      if (snapshots.apply(byTarget.getValue(target), fingerprint)) "APPLIED" else "UNCHANGED"
    }
  }

  private fun <T> readInput(read: (ByteArray) -> T): T = try {
    val bytes = Files.newInputStream(input).use { it.readNBytes(MAX_INPUT_BYTES + 1) }
    require(bytes.size <= MAX_INPUT_BYTES) { "Repair input exceeds 8 MiB; split it into smaller batches" }
    read(bytes)
  } catch (_: IOException) {
    throw IllegalArgumentException("Could not read repair input as the expected JSON for $mode mode")
  }

  private fun validateBatch(targets: List<SnapshotRepairTarget>) {
    require(targets.size in 1..limit) { "Repair input must contain between 1 and $limit snapshots; split larger batches" }
    require(targets.distinctBy { it.planId to it.version }.size == targets.size) { "Duplicate snapshot target in repair input" }
  }

  private fun process(targets: Iterable<SnapshotRepairTarget>, action: (SnapshotRepairTarget) -> String): Int {
    var failed = 0
    for (target in targets) {
      try {
        log.info("Snapshot repair {}@{}: {}", target.planId, target.version, action(target))
      } catch (e: SnapshotRepairRejected) {
        failed++
        log.warn("Snapshot repair {}@{}: REJECTED ({})", target.planId, target.version, e.message)
      } catch (e: Exception) {
        // Upstream, JSON and database exceptions can contain plan text or user details.
        failed++
        log.error("Snapshot repair {}@{}: FAILED ({})", target.planId, target.version, e.javaClass.simpleName)
      }
    }
    return failed
  }

  private companion object {
    const val MAX_INPUT_BYTES = 8 * 1024 * 1024
    val log = LoggerFactory.getLogger(SnapshotRepairRunner::class.java)
  }
}
