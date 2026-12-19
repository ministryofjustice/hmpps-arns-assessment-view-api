package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.messaging

import com.fasterxml.jackson.databind.ObjectMapper
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.support.TransactionTemplate
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.SentencePlanEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.IntegrationTestBase
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.wiremock.AapApiExtension
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.wiremock.AapApiExtension.Companion.aapApi
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.wiremock.CoordinatorApiExtension
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.wiremock.CoordinatorApiExtension.Companion.coordinatorApi
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.integration.wiremock.HmppsAuthApiExtension.Companion.hmppsAuth
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.AssociationPayload
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.CoordinatorEvent
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.EventType
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.OasysEvent
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.VersionPayload
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.repository.SentencePlanRepository
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service.RepairCutoffSource
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service.RepairOperation
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service.SentencePlanSyncService
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service.SnapshotIngestService
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service.SnapshotRepairFingerprint
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service.SnapshotRepairService
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service.SnapshotRepairTarget
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID

@ExtendWith(AapApiExtension::class, CoordinatorApiExtension::class)
@TestPropertySource(
  properties = [
    "app.services.aap-api.base-url=http://localhost:8092",
    "app.services.coordinator-api.base-url=http://localhost:8091",
    "app.client.id=test-client",
    "app.client.secret=test-secret",
    // application-test.yml turns this on suite-wide, which silently loads collections on detached
    // entities. Production does not, so leaving it on here hides the exact failure below.
    "spring.jpa.properties.hibernate.enable_lazy_load_no_trans=false",
  ],
)
class SnapshotIngestIntegrationTest : IntegrationTestBase() {

  @Autowired
  private lateinit var snapshotIngestService: SnapshotIngestService

  @Autowired
  private lateinit var snapshotRepairService: SnapshotRepairService

  @Autowired
  private lateinit var sentencePlanSyncService: SentencePlanSyncService

  @Autowired
  private lateinit var repository: SentencePlanRepository

  @Autowired
  private lateinit var transactionTemplate: TransactionTemplate

  @Autowired
  private lateinit var objectMapper: ObjectMapper

  @Autowired
  private lateinit var jdbcTemplate: JdbcTemplate

  @BeforeEach
  fun setUp() {
    repository.deleteAllInBatch()
    hmppsAuth.stubGrantToken()
  }

  @Test
  fun `repair discovery pages eligible stored snapshots by snapshot UUID`() {
    val storedAt = Instant.parse("2026-04-03T02:01:00.123456Z")
    fun snapshot(order: Int, version: Long, event: OasysEvent?) = SentencePlanEntity(
      snapshotId = UUID(0, order.toLong()),
      id = PLAN_ID,
      version = version,
      updatedAt = storedAt,
      createdAt = storedAt,
      oasysEvent = event?.name,
    )
    val awaitingDouble = snapshot(1, 15, OasysEvent.AWAITING_DOUBLE_COUNTERSIGN)
    val countersigned = snapshot(3, 10, OasysEvent.COUNTERSIGNED)
    val doubleCountersigned = snapshot(4, 17, OasysEvent.DOUBLE_COUNTERSIGNED).apply { deleted = true }
    val rejected = snapshot(6, 12, OasysEvent.REJECTED)
    repository.saveAll(
      listOf(
        rejected,
        snapshot(2, 20, OasysEvent.AWAITING_COUNTERSIGN),
        doubleCountersigned,
        snapshot(5, SentencePlanEntity.CURRENT_VERSION, OasysEvent.COUNTERSIGNED),
        awaitingDouble,
        snapshot(7, 21, null),
        countersigned,
      ),
    )

    val first = snapshotRepairService.discover(null, 2)
    assertThat(first.map { it.snapshotId }).containsExactly(awaitingDouble.snapshotId, countersigned.snapshotId)
    assertThat(first.map { it.planId to it.version }).containsExactly(PLAN_ID to 15L, PLAN_ID to 10L)
    assertThat(first.map { it.updatedAt }).containsExactly(storedAt, storedAt)
    val second = snapshotRepairService.discover(first.last().snapshotId, 2)
    assertThat(second.map { it.snapshotId }).containsExactly(doubleCountersigned.snapshotId, rejected.snapshotId)
    assertThat(snapshotRepairService.discover(second.last().snapshotId, 2)).isEmpty()
  }

  // ingestVersion reads the existing row outside the transaction that mutates it, so the entity
  // arrives detached. Clearing its lazy collections threw LazyInitializationException and sent
  // every update-shaped event to the DLQ, while CREATED events (existing == null) passed.
  @Test
  fun `re-ingesting an existing version replaces nested children instead of failing on detached collections`() {
    // GIVEN the snapshot has been ingested once
    stubAap("aap-query-1.json", "aap-timeline-1.json")
    snapshotIngestService.ingestVersion(event(FIRST_SEEN), payload(FIRST_SEEN))

    transactionTemplate.execute {
      val plan = repository.findByIdAndVersion(PLAN_ID, VERSION).orElseThrow()
      assertThat(plan.identifiers.single().value).isEqualTo("X000001")
      assertThat(plan.goals).hasSize(1)
      assertThat(plan.goals.single().createdByUserId).isEqualTo(GOAL_CREATOR)
      assertThat(plan.goals.single().createdByUserName).isEqualTo("Goal Creator")
      assertThat(plan.goals.single().createdBySourceUserId).isEqualTo("goal.creator")
      assertThat(plan.goals.single().createdByAuthSource).isEqualTo("HMPPS_AUTH")
      assertThat(plan.goals.single().updatedBySourceUserId).isEqualTo("goal.updater")
      assertThat(plan.goals.single().updatedByAuthSource).isEqualTo("NOT_SPECIFIED")
      assertThat(plan.goals.single().steps.single().createdByUserId).isEqualTo(STEP_CREATOR)
      assertThat(plan.goals.single().steps.single().createdByUserName).isEqualTo("Step Creator")
      assertThat(plan.goals.single().steps.single().createdBySourceUserId).isEqualTo("12345")
      assertThat(plan.goals.single().steps.single().createdByAuthSource).isEqualTo("OASYS")
      assertThat(plan.goals.single().freeTexts.single().createdByUserId).isEqualTo(NOTE_CREATOR)
      assertThat(plan.goals.single().freeTexts.single().createdByUserName).isEqualTo("Note Creator")
      assertThat(plan.goals.single().freeTexts.single().createdBySourceUserId).isEqualTo("note.creator")
      assertThat(plan.goals.single().freeTexts.single().createdByAuthSource).isEqualTo("HMPPS_AUTH")
      assertThat(plan.agreements.single().createdByUserId).isEqualTo(AGREEMENT_CREATOR)
      assertThat(plan.agreements.single().createdByUserName).isEqualTo("Agreement Creator")
      assertThat(plan.agreements.single().createdBySourceUserId).isEqualTo("agreement.creator")
      assertThat(plan.agreements.single().createdByAuthSource).isEqualTo("FUTURE_IDENTITY_PROVIDER")
      assertThat(plan.agreements.single().freeTexts.single().createdByUserId).isEqualTo(AGREEMENT_CREATOR)
      assertThat(plan.agreements.single().freeTexts.single().createdBySourceUserId).isEqualTo("agreement.creator")
      assertThat(plan.agreements.single().freeTexts.single().createdByAuthSource).isEqualTo("FUTURE_IDENTITY_PROVIDER")
      assertViewSource("goal_vw", plan.goals.single().id, "goal.creator", "HMPPS_AUTH")
      assertViewSource("goal_vw", plan.goals.single().id, "goal.updater", "NOT_SPECIFIED", prefix = "updated")
      assertViewSource("step_vw", plan.goals.single().steps.single().id, "12345", "OASYS")
      assertViewSource("free_text_vw", plan.goals.single().freeTexts.single().id, "note.creator", "HMPPS_AUTH")
      assertViewSource("plan_agreement_vw", plan.agreements.single().id, "agreement.creator", "FUTURE_IDENTITY_PROVIDER")
    }

    stubAap("aap-query-1-rewrite.json", "aap-timeline-1-rewrite.json")
    aapApi.resetRequests()
    snapshotIngestService.ingestVersion(event(FIRST_SEEN), payload(FIRST_SEEN))
    aapApi.verify(0, postRequestedFor(urlEqualTo("/query")))
    transactionTemplate.execute {
      val plan = repository.findByIdAndVersion(PLAN_ID, VERSION).orElseThrow()
      assertThat(plan.goals.single().createdBySourceUserId).isEqualTo("goal.creator")
      assertThat(plan.agreements.single().createdBySourceUserId).isEqualTo("agreement.creator")
    }

    // WHEN a later event rewrites the same (id, version) with different children
    snapshotIngestService.ingestVersion(event(REWRITTEN), payload(REWRITTEN))

    // THEN the children are swapped rather than duplicated, and the identical identifier value
    // re-inserting proves clear() + flush() still runs against a managed entity.
    transactionTemplate.execute {
      val plan = repository.findByIdAndVersion(PLAN_ID, VERSION).orElseThrow()
      assertThat(plan.identifiers.single().value).isEqualTo("X000001")
      assertThat(plan.goals.single().sourceItemId).isEqualTo(REWRITE_GOAL_ID)
      assertThat(plan.goals.single().createdByUserId).isEqualTo(GOAL_CREATOR)
      assertThat(plan.goals.single().createdByUserName).isEqualTo("Test Creator")
      assertThat(plan.goals.single().createdBySourceUserId).isEqualTo("refreshed.goal.creator")
      assertThat(plan.goals.single().createdByAuthSource).isEqualTo("OASYS")
      assertThat(plan.goals.single().updatedBySourceUserId).isNull()
      assertThat(plan.goals.single().updatedByAuthSource).isNull()
      assertThat(plan.agreements.single().sourceItemId).isEqualTo(REWRITE_AGREEMENT_ID)
      assertThat(plan.agreements.single().createdByUserId).isEqualTo(AGREEMENT_CREATOR)
      assertThat(plan.agreements.single().createdByUserName).isEqualTo("Rewrite Agreement Creator")
      assertThat(plan.agreements.single().createdBySourceUserId).isEqualTo("refreshed.agreement.creator")
      assertThat(plan.agreements.single().createdByAuthSource).isEqualTo("HMPPS_AUTH")
      assertThat(plan.agreements.single().freeTexts.single().createdByUserId).isEqualTo(AGREEMENT_CREATOR)
      assertThat(plan.agreements.single().freeTexts.single().createdByUserName).isEqualTo("Rewrite Agreement Creator")
      assertThat(plan.agreements.single().freeTexts.single().createdBySourceUserId).isEqualTo("refreshed.agreement.creator")
      assertThat(plan.agreements.single().freeTexts.single().createdByAuthSource).isEqualTo("HMPPS_AUTH")
      assertViewSource("goal_vw", plan.goals.single().id, "refreshed.goal.creator", "OASYS")
      assertViewSource("goal_vw", plan.goals.single().id, null, null, prefix = "updated")
      assertViewSource("plan_agreement_vw", plan.agreements.single().id, "refreshed.agreement.creator", "HMPPS_AUTH")
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = [false, true])
  fun `equal-timestamp replay only corrects associations and preserves all snapshot and nested data`(deleted: Boolean) {
    stubAap("aap-query-1.json", "aap-timeline-1.json")
    snapshotIngestService.ingestVersion(event(FIRST_SEEN), payload(FIRST_SEEN))
    repository.markDeletedForRange(PLAN_ID, deleted, VERSION, VERSION + 1)
    jdbcTemplate.update(
      """
        INSERT INTO "assessment-view".goal_related_area_of_need (goal_id, criminogenic_need)
        SELECT id, 'FINANCES' FROM "assessment-view".goal
      """.trimIndent(),
    )
    val before = snapshotRow()
    val childrenBefore = childRows()
    childrenBefore.forEach { (table, rows) -> assertThat(rows).describedAs(table).isNotEmpty() }
    val corrected = payload(FIRST_SEEN).copy(
      oasysEvent = OasysEvent.LOCKED,
      deleted = !deleted,
      association = AssociationPayload(oasysAssessmentPk = "historical-pk", regionPrisonCode = "HIST", baseVersion = VERSION),
    )
    val replay = event(FIRST_SEEN).copy(message = corrected)
    aapApi.resetRequests()

    snapshotIngestService.ingestVersion(replay, corrected)

    val after = snapshotRow()
    assertThat(after["oasys_pk"]).isEqualTo("historical-pk")
    assertThat(after["region_code"]).isEqualTo("HIST")
    assertThat(after["deleted"]).isEqualTo(deleted)
    assertThat(after.filterKeys { it != "oasys_pk" && it != "region_code" })
      .isEqualTo(before.filterKeys { it != "oasys_pk" && it != "region_code" })
    val childrenAfter = childRows()
    childrenBefore.forEach { (table, rows) ->
      assertThat(childrenAfter.getValue(table)).describedAs(table).containsExactlyInAnyOrderElementsOf(rows)
    }

    snapshotIngestService.ingestVersion(replay, corrected)

    assertThat(snapshotRow()).isEqualTo(after)
    val childrenAfterRepeat = childRows()
    childrenBefore.forEach { (table, rows) ->
      assertThat(childrenAfterRepeat.getValue(table)).describedAs(table).containsExactlyInAnyOrderElementsOf(rows)
    }
    assertThat(aapApi.allServeEvents).isEmpty()
  }

  @Test
  fun `current-state sync does not change creator names or source identities on an immutable snapshot`() {
    stubAap("aap-query-1.json", "aap-timeline-1.json")
    snapshotIngestService.ingestVersion(event(FIRST_SEEN), payload(FIRST_SEEN))

    aapApi.stubModifiedSinceQuery(loadFixture("aap-query-1-rewrite.json"))
    aapApi.stubTimelineQuery(loadFixture("aap-timeline-1-rewrite.json").replace("Test Creator", "Current Creator"))
    coordinatorApi.stubEntityAssociations(loadFixture("coordinator-1-rewrite.json"))
    aapApi.stubSoftDeletedSinceQuery("""{"queries":[{"result":{"assessments":[]}}]}""")
    sentencePlanSyncService.sync()

    transactionTemplate.execute {
      val snapshot = repository.findByIdAndVersion(PLAN_ID, VERSION).orElseThrow()
      val current = repository.findByIdAndVersion(PLAN_ID, -1L).orElseThrow()
      assertThat(snapshot.goals.single().createdByUserName).isEqualTo("Goal Creator")
      assertThat(snapshot.goals.single().steps.single().createdByUserName).isEqualTo("Step Creator")
      assertThat(snapshot.goals.single().freeTexts.single().createdByUserName).isEqualTo("Note Creator")
      assertThat(snapshot.agreements.single().createdByUserName).isEqualTo("Agreement Creator")
      assertThat(snapshot.goals.single().createdBySourceUserId).isEqualTo("goal.creator")
      assertThat(snapshot.goals.single().createdByAuthSource).isEqualTo("HMPPS_AUTH")
      assertThat(snapshot.goals.single().updatedBySourceUserId).isEqualTo("goal.updater")
      assertThat(snapshot.goals.single().updatedByAuthSource).isEqualTo("NOT_SPECIFIED")
      assertThat(snapshot.goals.single().steps.single().createdBySourceUserId).isEqualTo("12345")
      assertThat(snapshot.goals.single().steps.single().createdByAuthSource).isEqualTo("OASYS")
      assertThat(snapshot.goals.single().freeTexts.single().createdBySourceUserId).isEqualTo("note.creator")
      assertThat(snapshot.goals.single().freeTexts.single().createdByAuthSource).isEqualTo("HMPPS_AUTH")
      assertThat(snapshot.agreements.single().createdBySourceUserId).isEqualTo("agreement.creator")
      assertThat(snapshot.agreements.single().createdByAuthSource).isEqualTo("FUTURE_IDENTITY_PROVIDER")
      assertThat(snapshot.agreements.single().freeTexts.single().createdBySourceUserId).isEqualTo("agreement.creator")
      assertThat(snapshot.agreements.single().freeTexts.single().createdByAuthSource).isEqualTo("FUTURE_IDENTITY_PROVIDER")
      assertThat(current.goals.single().createdByUserName).isEqualTo("Current Creator")
      assertThat(current.goals.single().createdBySourceUserId).isEqualTo("refreshed.goal.creator")
      assertThat(current.goals.single().createdByAuthSource).isEqualTo("OASYS")
      assertThat(current.goals.single().updatedBySourceUserId).isNull()
      assertThat(current.goals.single().updatedByAuthSource).isNull()
      assertThat(current.agreements.single().createdByUserName).isEqualTo("Rewrite Agreement Creator")
      assertThat(current.agreements.single().freeTexts.single().createdByUserName).isEqualTo("Rewrite Agreement Creator")
      assertThat(current.agreements.single().createdBySourceUserId).isEqualTo("refreshed.agreement.creator")
      assertThat(current.agreements.single().createdByAuthSource).isEqualTo("HMPPS_AUTH")
      assertThat(current.agreements.single().freeTexts.single().createdBySourceUserId).isEqualTo("refreshed.agreement.creator")
      assertThat(current.agreements.single().freeTexts.single().createdByAuthSource).isEqualTo("HMPPS_AUTH")
      assertViewSource("goal_vw", snapshot.goals.single().id, "goal.creator", "HMPPS_AUTH")
      assertViewSource("goal_vw", current.goals.single().id, "refreshed.goal.creator", "OASYS")
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = [false, true])
  fun `countersigning preserves the plan at signing after independent edits`(signEventDelivered: Boolean) {
    val signedAt = LocalDateTime.ofInstant(Instant.ofEpochMilli(VERSION), ZoneOffset.UTC)
    val countersignedAt = signedAt.plusHours(2)
    val signingPayload = payload(signedAt).copy(oasysEvent = OasysEvent.AWAITING_COUNTERSIGN)

    stubAap("aap-query-1.json", "aap-timeline-1.json")
    if (signEventDelivered) {
      snapshotIngestService.ingestVersion(event(signedAt).copy(message = signingPayload), signingPayload)
      transactionTemplate.execute {
        val snapshot = repository.findByIdAndVersion(PLAN_ID, VERSION).orElseThrow()
        assertThat(snapshot.oasysEvent).isEqualTo("AWAITING_COUNTERSIGN")
        assertThat(snapshot.goals.single().title).isEqualTo("Find stable accommodation")
      }
    }

    aapApi.stubModifiedSinceQuery(loadFixture("aap-query-1-rewrite.json"))
    aapApi.stubTimelineQuery(loadFixture("aap-timeline-1-rewrite.json"))
    coordinatorApi.stubEntityAssociations(loadFixture("coordinator-1-rewrite.json"))
    aapApi.stubSoftDeletedSinceQuery("""{"queries":[{"result":{"assessments":[]}}]}""")
    sentencePlanSyncService.sync()

    transactionTemplate.execute {
      val current = repository.findByIdAndVersion(PLAN_ID, SentencePlanEntity.CURRENT_VERSION).orElseThrow()
      assertThat(current.goals.single().title).isEqualTo("Secure steady employment")
    }

    // AAP returns different content at the signing and countersigning boundaries.
    stubAap("aap-query-1-rewrite.json", "aap-timeline-1-rewrite.json")
    aapApi.stubFor(
      post(urlEqualTo("/query"))
        .atPriority(1)
        .withRequestBody(matchingJsonPath("$.queries[0].timestamp", equalTo(signedAt.plusNanos(999_000).toString())))
        .willReturn(
          aResponse()
            .withHeader("Content-Type", "application/json")
            .withBody(versionQueryResponse("aap-query-1.json")),
        ),
    )
    val signingUpdater = objectMapper.readTree(loadFixture("aap-timeline-1.json"))
      .at("/queries/0/result/timeline").single { it.path("customType").asText() == "GOAL_UPDATED" }
    val laterUpdater = signingUpdater.toString()
      .replace("00000000-0000-0000-0000-000000000005", "00000000-0000-0000-0000-000000000006")
      .replace("2026-01-02T11:00:00", signedAt.plusHours(1).toString())
      .replace("99999999-9999-9999-9999-000000000099", "99999999-9999-9999-9999-000000000098")
      .replace("goal.updater", "later.goal.updater")
    val timelineEvents = listOf("aap-timeline-1.json", "aap-timeline-1-rewrite.json")
      .flatMap { objectMapper.readTree(loadFixture(it)).at("/queries/0/result/timeline").map { event -> event.toString() } }
    val timeline = (timelineEvents + laterUpdater).joinToString()
    aapApi.stubTimelineQuery(
      """{"queries":[{"result":{"timeline":[$timeline],"pageInfo":{"pageNumber":0,"totalPages":1}}}]}""",
    )

    val countersigningPayload = signingPayload.copy(
      oasysEvent = OasysEvent.COUNTERSIGNED,
      incrementedAt = countersignedAt,
    )
    snapshotIngestService.ingestVersion(
      event(countersignedAt).copy(message = countersigningPayload),
      countersigningPayload,
    )

    transactionTemplate.execute {
      val snapshot = repository.findByIdAndVersion(PLAN_ID, VERSION).orElseThrow()
      val current = repository.findByIdAndVersion(PLAN_ID, SentencePlanEntity.CURRENT_VERSION).orElseThrow()
      assertThat(snapshot.goals.single().title)
        .describedAs("The returned signing version must not contain edits made before countersigning")
        .isEqualTo("Find stable accommodation")
      assertThat(snapshot.goals.single().steps.single().description).isEqualTo("Contact housing provider")
      assertThat(snapshot.goals.single().updatedByUserId).isEqualTo(UUID.fromString("99999999-9999-9999-9999-000000000099"))
      assertThat(snapshot.goals.single().updatedBySourceUserId).isEqualTo("goal.updater")
      assertThat(snapshot.oasysEvent).isEqualTo("COUNTERSIGNED")
      assertThat(current.goals.single().title).isEqualTo("Secure steady employment")
    }
  }

  @Test
  fun `repair replaces a populated damaged countersigned snapshot without changing metadata or current state`() {
    val signedAt = LocalDateTime.ofInstant(Instant.ofEpochMilli(VERSION), ZoneOffset.UTC)
    val countersignedAt = signedAt.plusHours(2)
    val storedTimestamp = countersignedAt.atZone(ZoneId.systemDefault()).toInstant()
    val countersigned = payload(countersignedAt).copy(oasysEvent = OasysEvent.COUNTERSIGNED, deleted = true)
    fun signedQuery() = post(urlEqualTo("/query"))
      .withRequestBody(matchingJsonPath("$.queries[0].timestamp", equalTo(signedAt.plusNanos(999_000).toString())))
      .atPriority(1)
    fun stubSignedVersion(fixture: String, edit: (String) -> String = { it }) {
      aapApi.stubFor(
        signedQuery().willReturn(
          aResponse().withHeader("Content-Type", "application/json").withBody(edit(versionQueryResponse(fixture))),
        ),
      )
    }

    stubAap("aap-query-1-rewrite.json", "aap-timeline-1-rewrite.json")
    stubSignedVersion("aap-query-1-rewrite.json")
    snapshotIngestService.ingestVersion(event(countersignedAt), countersigned)

    aapApi.stubModifiedSinceQuery(loadFixture("aap-query-1-rewrite.json"))
    coordinatorApi.stubEntityAssociations(loadFixture("coordinator-1-rewrite.json"))
    aapApi.stubSoftDeletedSinceQuery("""{"queries":[{"result":{"assessments":[]}}]}""")
    sentencePlanSyncService.sync()

    val metadata = snapshotRow()
    val current = planWithGoal(SentencePlanEntity.CURRENT_VERSION)
    val damaged = planWithGoal(VERSION)
    assertThat(damaged["title"]).isEqualTo("Secure steady employment")
    val beforeRepair = childRows()
    val target = SnapshotRepairTarget(PLAN_ID, VERSION, storedTimestamp)
    val fingerprint = SnapshotRepairFingerprint(Base64.getEncoder().encodeToString(ByteArray(32)))
    aapApi.stubFor(signedQuery().willReturn(aResponse().withStatus(404)))

    assertThrows<IllegalStateException> {
      snapshotRepairService.preview(target, fingerprint)
    }
    assertThat(snapshotRow()).isEqualTo(metadata)
    assertThat(childRows()).isEqualTo(beforeRepair)

    fun stubHistorical(title: String = "Find stable accommodation") {
      stubSignedVersion("aap-query-1.json") {
        it.replace("X000001", "X999999")
          .replace("Find stable accommodation", title)
          .replace("\"2026-01-01T10:00:00\"", "\"2026-01-01T10:00:00.0000007\"")
      }
    }
    stubHistorical()
    aapApi.stubTimelineQuery(loadFixture("aap-timeline-1.json").replace("2026-01-02T11:00:00", countersignedAt.toString()))

    val preview = snapshotRepairService.preview(target, fingerprint)
    assertThat(preview.proposal.cutoffSource).isEqualTo(RepairCutoffSource.VERSION)
    assertThat(objectMapper.writeValueAsString(preview))
      .doesNotContain("Find stable accommodation", "Agreement note", "goal.creator", "Goal Creator", "X999999")
    val removals = preview.proposal.changes.filter { it.operation == RepairOperation.REMOVE }.map { it.item }
    assertThat(removals).contains(
      "agreement/00000001-dddd-dddd-dddd-000000000099",
      "goal/00000001-aaaa-aaaa-aaaa-000000000099",
    )
    assertThat(childRows()).isEqualTo(beforeRepair)
    assertThat(assertThrows<IllegalStateException> { snapshotRepairService.apply(preview, fingerprint) })
      .hasMessageContaining("explicitly approved")
    assertThat(childRows()).isEqualTo(beforeRepair)

    val approved = preview.copy(approvedRemovals = removals)
    stubSignedVersion("aap-query-1.json") { it.replace("2026-06-01", "2026-06-01Tinvalid") }
    assertThat(assertThrows<IllegalStateException> { snapshotRepairService.apply(approved, fingerprint) })
      .hasMessageContaining("Invalid target_date")
    assertThat(childRows()).isEqualTo(beforeRepair)

    stubHistorical("Same item, different content")
    assertThat(assertThrows<IllegalStateException> { snapshotRepairService.apply(approved, fingerprint) })
      .hasMessageContaining("Proposal changed")
    assertThat(childRows()).isEqualTo(beforeRepair)
    stubHistorical()
    assertThat(snapshotRepairService.apply(approved, fingerprint)).isTrue()

    assertThat(snapshotRow()).isEqualTo(metadata)
    assertThat(childRows()["sentence_plan_identifier"]).isEqualTo(beforeRepair["sentence_plan_identifier"])
    assertThat(planWithGoal(SentencePlanEntity.CURRENT_VERSION)).isEqualTo(current)
    transactionTemplate.execute {
      val repaired = repository.findByIdAndVersion(PLAN_ID, VERSION).orElseThrow()
      val goal = repaired.goals.single()
      assertThat(goal.title).isEqualTo("Find stable accommodation")
      assertThat(goal.updatedBySourceUserId).isNull()
      assertThat(goal.steps.single().description).isEqualTo("Contact housing provider")
      assertThat(goal.freeTexts).hasSize(1)
      assertThat(repaired.agreements.single().freeTexts).hasSize(1)
      assertThat(repaired.identifiers.single().value).isEqualTo("X000001")
    }

    val repairedRows = childRows()
    assertThat(assertThrows<IllegalStateException> { snapshotRepairService.apply(approved, fingerprint) })
      .hasMessageContaining("Proposal changed")
    assertThat(childRows()).isEqualTo(repairedRows)
    val secondPreview = snapshotRepairService.preview(target, fingerprint)
    assertThat(secondPreview.proposal.changes).isEmpty()
    assertThat(snapshotRepairService.apply(secondPreview, fingerprint)).isFalse()
    assertThat(snapshotRow()).isEqualTo(metadata)
    val rerunRows = childRows()
    repairedRows.forEach { (table, rows) ->
      assertThat(rerunRows.getValue(table)).containsExactlyInAnyOrderElementsOf(rows)
    }

    stubHistorical("Updated title for the same AAP goal")
    val update = snapshotRepairService.preview(target, fingerprint)
    assertThat(update.proposal.changes.map { it.operation }).containsExactly(RepairOperation.UPDATE)
    assertThat(snapshotRepairService.apply(update, fingerprint)).isTrue()
    assertThat(planWithGoal(VERSION)["title"]).isEqualTo("Updated title for the same AAP goal")
    assertThat(snapshotRow()).isEqualTo(metadata)
  }

  @Test
  fun `repair requires exact approval for distinct legacy agreement details regardless of row order`() {
    val countersigned = payload(FIRST_SEEN).copy(oasysEvent = OasysEvent.COUNTERSIGNED)
    aapApi.stubAssessmentVersionQuery(
      versionQueryResponse("aap-query-1.json").replace(
        "\"notes\":",
        """|"details_no":{"type":"Single","value":"First detail"},
           |"details_could_not_answer":{"type":"Single","value":"Second detail"},"notes":
        """.trimMargin(),
      ),
    )
    aapApi.stubTimelineQuery(loadFixture("aap-timeline-1.json"))
    snapshotIngestService.ingestVersion(event(FIRST_SEEN), countersigned)

    val agreementId = jdbcTemplate.queryForObject("SELECT id FROM plan_agreement", UUID::class.java)!!
    val agreementSourceId = jdbcTemplate.queryForObject("SELECT source_item_id FROM plan_agreement", UUID::class.java)!!
    fun seedLegacyDetails(details: List<String>) {
      jdbcTemplate.update("DELETE FROM free_text WHERE plan_agreement_id = ? AND type = 'AGREEMENT_DETAILS'", agreementId)
      details.forEachIndexed { index, text ->
        jdbcTemplate.update(
          """
          INSERT INTO free_text (id, type, text_length, text, plan_agreement_id, created_by_user_id, created_at, agreement_answer_key)
          SELECT ?, 'AGREEMENT_DETAILS', ?, ?, id, created_by_user_id, created_at, NULL
          FROM plan_agreement WHERE id = ?
          """.trimIndent(),
          UUID(0, index.toLong()),
          text.length,
          text,
          agreementId,
        )
      }
    }

    val target = SnapshotRepairTarget(PLAN_ID, VERSION, FIRST_SEEN.atZone(ZoneId.systemDefault()).toInstant())
    val fingerprint = SnapshotRepairFingerprint(Base64.getEncoder().encodeToString(ByteArray(32)))
    val details = listOf("First detail", "Second detail")
    seedLegacyDetails(details)
    val first = snapshotRepairService.preview(target, fingerprint)
    val removals = first.proposal.changes.filter { it.operation == RepairOperation.REMOVE }.map { it.item }
    val parent = "agreement/$agreementSourceId"
    assertThat(removals).containsExactly("$parent/legacy-details/1", "$parent/legacy-details/2")
    assertThat(first.proposal.changes.filter { it.operation == RepairOperation.ADD }.map { it.item })
      .containsExactly("$parent/answer/details_could_not_answer", "$parent/answer/details_no")

    // Reinsert in the opposite order, also swapping which local row ID holds each detail.
    seedLegacyDetails(details.reversed())
    val second = snapshotRepairService.preview(target, fingerprint)
    assertThat(second).isEqualTo(first)
    val beforeRepair = childRows()
    for (approval in listOf(emptyList(), removals.take(1), removals + "$parent/legacy-details/3")) {
      assertThat(assertThrows<IllegalStateException> { snapshotRepairService.apply(second.copy(approvedRemovals = approval), fingerprint) })
        .hasMessageContaining("explicitly approved")
      assertThat(childRows()).isEqualTo(beforeRepair)
    }

    assertThat(snapshotRepairService.apply(second.copy(approvedRemovals = removals), fingerprint)).isTrue()
    assertThat(snapshotRepairService.preview(target, fingerprint).proposal.changes).isEmpty()
  }

  @Test
  fun `current and signed snapshots keep separate copies of the same AAP items`() {
    val source = loadFixture("aap-query-1.json")
    aapApi.stubModifiedSinceQuery(source)
    aapApi.stubTimelineQuery(loadFixture("aap-timeline-1.json"))
    coordinatorApi.stubEntityAssociations(loadFixture("coordinator-1.json"))
    aapApi.stubSoftDeletedSinceQuery("""{"queries":[{"result":{"assessments":[]}}]}""")
    sentencePlanSyncService.sync()

    stubAap("aap-query-1.json", "aap-timeline-1.json")
    val signing = payload(FIRST_SEEN).copy(oasysEvent = OasysEvent.AWAITING_COUNTERSIGN)
    snapshotIngestService.ingestVersion(event(FIRST_SEEN).copy(message = signing), signing)

    val originalCurrentGoalId = transactionTemplate.execute {
      repository.findByIdAndVersion(PLAN_ID, SentencePlanEntity.CURRENT_VERSION).orElseThrow().goals.single().id
    }

    aapApi.stubModifiedSinceQuery(source.replace("Find stable accommodation", "Review housing options"))
    sentencePlanSyncService.sync()

    transactionTemplate.execute {
      val signed = repository.findByIdAndVersion(PLAN_ID, VERSION).orElseThrow()
      val current = repository.findByIdAndVersion(PLAN_ID, SentencePlanEntity.CURRENT_VERSION).orElseThrow()
      val signedGoal = signed.goals.single()
      val currentGoal = current.goals.single()
      assertThat(signedGoal.title).isEqualTo("Find stable accommodation")
      assertThat(currentGoal.title).isEqualTo("Review housing options")
      assertThat(currentGoal.id).isEqualTo(originalCurrentGoalId)
      assertThat(currentGoal.id).isNotEqualTo(signedGoal.id)
      assertThat(currentGoal.sourceItemId).isEqualTo(signedGoal.sourceItemId)
      assertThat(currentGoal.steps.single().id).isNotEqualTo(signedGoal.steps.single().id)
      assertThat(currentGoal.steps.single().sourceItemId).isEqualTo(signedGoal.steps.single().sourceItemId)
      assertThat(currentGoal.freeTexts.single().id).isNotEqualTo(signedGoal.freeTexts.single().id)
      assertThat(currentGoal.freeTexts.single().sourceItemId).isEqualTo(signedGoal.freeTexts.single().sourceItemId)
      assertThat(current.agreements.single().id).isNotEqualTo(signed.agreements.single().id)
      assertThat(current.agreements.single().sourceItemId).isEqualTo(signed.agreements.single().sourceItemId)
      for (plan in listOf(signed, current)) {
        val goal = plan.goals.single()
        val agreement = plan.agreements.single()
        assertThat(
          jdbcTemplate.queryForMap(
            """
            SELECT g.source_item_id AS goal, s.source_item_id AS step, n.source_item_id AS note,
                   a.source_item_id AS agreement, t.source_item_id AS agreement_text
            FROM goal_vw g
            JOIN step_vw s ON s.goal_id = g.id
            JOIN free_text_vw n ON n.goal_id = g.id
            JOIN plan_agreement_vw a ON a.sentence_plan_id = g.sentence_plan_id
            JOIN free_text_vw t ON t.plan_agreement_id = a.id
            WHERE g.sentence_plan_id = ?
            """.trimIndent(),
            plan.snapshotId,
          ),
        ).containsEntry("goal", goal.sourceItemId)
          .containsEntry("step", goal.steps.single().sourceItemId)
          .containsEntry("note", goal.freeTexts.single().sourceItemId)
          .containsEntry("agreement", agreement.sourceItemId)
          .containsEntry("agreement_text", null)
      }
    }
  }

  private fun planWithGoal(version: Long) = jdbcTemplate.queryForMap(
    "SELECT sp.*, g.id AS goal_id, g.title FROM sentence_plan sp JOIN goal g ON g.sentence_plan_id = sp.snapshot_id WHERE sp.id = ? AND sp.version = ?",
    PLAN_ID,
    version,
  )

  private fun snapshotRow() = jdbcTemplate.queryForMap(
    """SELECT * FROM "assessment-view".sentence_plan WHERE id = ? AND version = ?""",
    PLAN_ID,
    VERSION,
  )

  private fun childRows() = listOf(
    "sentence_plan_identifier",
    "plan_agreement",
    "goal",
    "goal_related_area_of_need",
    "step",
    "free_text",
  ).associateWith { table -> jdbcTemplate.queryForList("""SELECT * FROM "assessment-view".$table""") }

  private fun stubAap(query: String, timeline: String) {
    aapApi.stubAssessmentVersionQuery(versionQueryResponse(query))
    aapApi.stubTimelineQuery(loadFixture(timeline))
  }

  // Elements of the modified-since fixture's `assessments` array are AssessmentVersionQueryResult,
  // the same shape AssessmentVersionQuery returns singly — re-wrap rather than duplicate fixtures.
  private fun versionQueryResponse(name: String): String {
    val assessment = objectMapper.readTree(loadFixture(name)).at("/queries/0/result/assessments/0")
    return """{"queries":[{"result":$assessment}]}"""
  }

  private fun loadFixture(name: String): String = javaClass.classLoader.getResourceAsStream("fixtures/sync/$name")!!
    .bufferedReader().use { it.readText() }

  private fun assertViewSource(view: String, id: UUID, sourceUserId: String?, authSource: String?, prefix: String = "created") {
    val row = jdbcTemplate.queryForMap(
      """SELECT ${prefix}_by_source_user_id, ${prefix}_by_auth_source FROM "assessment-view".$view WHERE id = ?""",
      id,
    )
    assertThat(row["${prefix}_by_source_user_id"]).isEqualTo(sourceUserId)
    assertThat(row["${prefix}_by_auth_source"]).isEqualTo(authSource)
  }

  private fun event(incrementedAt: LocalDateTime) = CoordinatorEvent(
    eventType = EventType.OASYS_VERSION_EVENT,
    entityType = "AAP_PLAN",
    entityUuid = PLAN_ID,
    occurredAt = incrementedAt,
    message = payload(incrementedAt),
  )

  private fun payload(incrementedAt: LocalDateTime) = VersionPayload(
    version = VERSION,
    oasysEvent = OasysEvent.CREATED,
    incrementedAt = incrementedAt,
    deleted = false,
    association = AssociationPayload(oasysAssessmentPk = "2185046", regionPrisonCode = "DRH", baseVersion = VERSION),
  )

  private companion object {
    private const val VERSION = 1781000513192L
    private val PLAN_ID = UUID.fromString("00000001-1111-1111-1111-000000000001")
    private val REWRITE_GOAL_ID = UUID.fromString("00000001-aaaa-aaaa-aaaa-000000000099")
    private val REWRITE_AGREEMENT_ID = UUID.fromString("00000001-dddd-dddd-dddd-000000000099")
    private val GOAL_CREATOR = UUID.fromString("99999999-9999-9999-9999-000000000001")
    private val STEP_CREATOR = UUID.fromString("99999999-9999-9999-9999-000000000002")
    private val NOTE_CREATOR = UUID.fromString("99999999-9999-9999-9999-000000000003")
    private val AGREEMENT_CREATOR = UUID.fromString("99999999-9999-9999-9999-000000000004")
    private val FIRST_SEEN = LocalDateTime.parse("2026-06-10T14:23:20.123")
    private val REWRITTEN = LocalDateTime.parse("2026-06-11T09:00:00.000")
  }
}
