package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.AssessmentVersionQueryResult
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.Collection
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.CollectionItem
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.EntityAssociationDetails
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.SingleValue
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.Value
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.FreeTextEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.FreeTextType
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.GoalEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.GoalNoteType
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.GoalRelatedAreaOfNeedEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.PlanAgreementEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.SentencePlanEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.SentencePlanIdentifierEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.StepEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.messaging.VersionPayload
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.UUID

@Component
class SentencePlanMapper {

  fun toEntity(
    source: AssessmentVersionQueryResult,
    association: EntityAssociationDetails,
    existing: SentencePlanEntity?,
    authorship: Map<UUID, ItemAuthorship>,
  ): SentencePlanEntity {
    val plan = existing ?: SentencePlanEntity(
      id = source.assessmentUuid,
      createdAt = source.createdAt.toInstant(),
      updatedAt = source.updatedAt.toInstant(),
      lastSyncedAt = Instant.now(),
      oasysPk = association.oasysAssessmentPk,
      // The sync owns the mutable current state row, lifecycle event snapshots are written elsewhere.
      version = SentencePlanEntity.CURRENT_VERSION,
      regionCode = association.regionPrisonCode,
    )

    if (existing != null) {
      // The assessment UUID is the only invariant per assessment. Every other field
      // refreshes on every sync so view-api mirrors AAP+coordinator's current state.
      // `deleted` is deliberately NOT touched here, it is owned by the soft-delete pass.
      existing.createdAt = source.createdAt.toInstant()
      existing.updatedAt = source.updatedAt.toInstant()
      existing.lastSyncedAt = Instant.now()
      existing.oasysPk = association.oasysAssessmentPk
      existing.version = SentencePlanEntity.CURRENT_VERSION
      existing.regionCode = association.regionPrisonCode
      existing.identifiers.clear()
      existing.agreements.clear()
      existing.goals.clear()
    }

    plan.identifiers.addAll(mapIdentifiers(source, plan))
    plan.agreements.addAll(mapAgreements(source.collections, plan, authorship))
    plan.goals.addAll(mapGoals(source.collections, plan, authorship))

    return plan
  }

  /**
   * SQS snapshot overload. Adds data from the SQS version payload.
   */
  fun toEntity(
    source: AssessmentVersionQueryResult,
    payload: VersionPayload,
    existing: SentencePlanEntity?,
    authorship: Map<UUID, ItemAuthorship>,
  ): SentencePlanEntity {
    val incrementedAt = payload.incrementedAt.toInstant()

    val plan = existing ?: SentencePlanEntity(
      id = source.assessmentUuid,
      createdAt = source.createdAt.toInstant(),
      updatedAt = incrementedAt,
      lastSyncedAt = Instant.now(),
      oasysPk = payload.association.oasysAssessmentPk,
      version = payload.version,
      oasysEvent = payload.oasysEvent.name,
      regionCode = payload.association.regionPrisonCode,
      deleted = payload.deleted,
    )

    if (existing != null) {
      existing.createdAt = source.createdAt.toInstant()
      existing.updatedAt = incrementedAt
      existing.lastSyncedAt = Instant.now()
      existing.oasysPk = payload.association.oasysAssessmentPk
      existing.version = payload.version
      existing.oasysEvent = payload.oasysEvent.name
      existing.regionCode = payload.association.regionPrisonCode
      existing.deleted = payload.deleted
      existing.identifiers.clear()
      existing.agreements.clear()
      existing.goals.clear()
    }

    plan.identifiers.addAll(mapIdentifiers(source, plan))
    plan.agreements.addAll(mapAgreements(source.collections, plan, authorship))
    plan.goals.addAll(mapGoals(source.collections, plan, authorship))

    return plan
  }

  internal fun mapRepairChildren(
    source: AssessmentVersionQueryResult,
    snapshot: SentencePlanEntity,
    authorship: Map<UUID, ItemAuthorship>,
  ): RepairChildren {
    val mode = MappingMode.REPAIR
    mode.validateCollections(source.collections, COLLECTION_PLAN_AGREEMENTS, COLLECTION_GOALS)
    return RepairChildren(
      mapAgreements(source.collections, snapshot, authorship, mode),
      mapGoals(source.collections, snapshot, authorship, mode),
    )
  }

  private fun mapIdentifiers(source: AssessmentVersionQueryResult, plan: SentencePlanEntity): List<SentencePlanIdentifierEntity> = source.identifiers.mapNotNull { (aapType, value) ->
    val entityType = IDENTIFIER_TYPE_BY_AAP[aapType]
    if (entityType == null) {
      log.debug("Dropping unsupported AAP identifier {} for plan {}", aapType, plan.id)
      return@mapNotNull null
    }
    SentencePlanIdentifierEntity(
      id = UUID.randomUUID(),
      sentencePlan = plan,
      type = entityType,
      value = value,
    )
  }

  private fun mapAgreements(collections: List<Collection>, plan: SentencePlanEntity, authorship: Map<UUID, ItemAuthorship>, mode: MappingMode = MappingMode.INGEST): List<PlanAgreementEntity> {
    val collection = collections.firstOrNull { it.name == COLLECTION_PLAN_AGREEMENTS } ?: return emptyList()
    return collection.items.mapNotNull { item -> mapAgreement(item, plan, authorship, mode) }
  }

  private fun mapAgreement(item: CollectionItem, plan: SentencePlanEntity, authorship: Map<UUID, ItemAuthorship>, mode: MappingMode): PlanAgreementEntity? {
    mode.validateItem(item, AGREEMENT_FREE_TEXT_ANSWERS.map { it.first }.toSet(), setOf("status", "status_date"))
    val statusKey = mode.string(item.properties, "status") ?: run {
      mode.reject("Agreement is missing status")
      log.warn("Agreement {} missing 'status' property; skipping", item.uuid)
      return null
    }
    val status = PLAN_STATUS_BY_KEY[statusKey] ?: run {
      mode.reject("Agreement has unsupported status")
      log.warn("Agreement {} has unknown status '{}'; skipping", item.uuid, statusKey)
      return null
    }
    val createdAt = item.createdAt.toInstant()
    val agreementAuthorship = mode.authorship(authorship, item, "agreement")
    val agreement = PlanAgreementEntity(
      id = snapshotItemId(plan.snapshotId, item.uuid),
      sourceItemId = item.uuid,
      sentencePlan = plan,
      status = status,
      statusDate = mode.instant(item.properties, "status_date"),
      createdByUserId = agreementAuthorship.createdBy,
      createdAt = createdAt,
      createdByUserName = agreementAuthorship.createdByName,
      createdBySourceUserId = agreementAuthorship.createdBySourceUserId,
      createdByAuthSource = agreementAuthorship.createdByAuthSource,
    )

    AGREEMENT_FREE_TEXT_ANSWERS.forEach { (answerKey, type) ->
      val text = mode.string(item.answers, answerKey) ?: return@forEach
      agreement.freeTexts.add(
        FreeTextEntity(
          id = if (mode == MappingMode.REPAIR) scopedId(agreement.id, "answer:$answerKey") else UUID.randomUUID(),
          agreementAnswerKey = answerKey,
          type = type,
          textLength = text.length,
          textHash = sha256Hex(text),
          text = text,
          planAgreement = agreement,
          createdByUserId = agreementAuthorship.createdBy,
          createdAt = createdAt,
          createdByUserName = agreementAuthorship.createdByName,
          createdBySourceUserId = agreementAuthorship.createdBySourceUserId,
          createdByAuthSource = agreementAuthorship.createdByAuthSource,
        ),
      )
    }

    return agreement
  }

  private fun mapGoals(collections: List<Collection>, plan: SentencePlanEntity, authorship: Map<UUID, ItemAuthorship>, mode: MappingMode = MappingMode.INGEST): List<GoalEntity> {
    val collection = collections.firstOrNull { it.name == COLLECTION_GOALS } ?: return emptyList()
    return collection.items.mapIndexedNotNull { index, item -> mapGoal(item, index, plan, authorship, mode) }
  }

  private fun mapGoal(item: CollectionItem, order: Int, plan: SentencePlanEntity, authorship: Map<UUID, ItemAuthorship>, mode: MappingMode): GoalEntity? {
    mode.validateItem(item, setOf("title", "area_of_need", "target_date", "related_areas_of_need"), setOf("status", "status_date"), COLLECTION_STEPS, COLLECTION_NOTES)
    val title = mode.string(item.answers, "title") ?: run {
      mode.reject("Goal is missing title")
      log.warn("Goal {} missing 'title'; skipping", item.uuid)
      return null
    }
    val areaSlug = mode.string(item.answers, "area_of_need") ?: run {
      mode.reject("Goal is missing area_of_need")
      log.warn("Goal {} missing 'area_of_need'; skipping", item.uuid)
      return null
    }
    val areaOfNeed = AREA_OF_NEED_BY_SLUG[areaSlug] ?: run {
      mode.reject("Goal has unsupported area_of_need")
      log.warn("Goal {} has unknown area_of_need '{}'; skipping", item.uuid, areaSlug)
      return null
    }
    val statusKey = mode.string(item.properties, "status") ?: run {
      mode.reject("Goal is missing status")
      log.warn("Goal {} missing 'status' property; skipping", item.uuid)
      return null
    }
    val status = GOAL_STATUS_BY_KEY[statusKey] ?: run {
      mode.reject("Goal has unsupported status")
      log.warn("Goal {} has unknown status '{}'; skipping", item.uuid, statusKey)
      return null
    }

    val goalAuthorship = mode.authorship(authorship, item, "goal")
    val goal = GoalEntity(
      id = snapshotItemId(plan.snapshotId, item.uuid),
      sourceItemId = item.uuid,
      sentencePlan = plan,
      titleLength = title.length,
      titleHash = sha256Hex(title),
      title = title,
      areaOfNeed = areaOfNeed,
      targetDate = mode.targetDate(item.answers),
      status = status,
      statusDate = mode.instant(item.properties, "status_date"),
      createdAt = item.createdAt.toInstant(),
      updatedAt = item.updatedAt.toInstant(),
      goalOrder = order,
      createdByUserId = goalAuthorship.createdBy,
      updatedByUserId = goalAuthorship.updatedBy,
      createdByUserName = goalAuthorship.createdByName,
      createdBySourceUserId = goalAuthorship.createdBySourceUserId,
      createdByAuthSource = goalAuthorship.createdByAuthSource,
      updatedBySourceUserId = goalAuthorship.updatedBySourceUserId,
      updatedByAuthSource = goalAuthorship.updatedByAuthSource,
    )

    mode.strings(item.answers, "related_areas_of_need").forEach { slug ->
      val related = AREA_OF_NEED_BY_SLUG[slug] ?: run {
        mode.reject("Goal has unsupported related area")
        log.warn("Goal {} has unknown related area '{}'; skipping related entry", item.uuid, slug)
        return@forEach
      }
      goal.relatedAreasOfNeed.add(
        GoalRelatedAreaOfNeedEntity(goal = goal, criminogenicNeed = related),
      )
    }

    item.collections.firstOrNull { it.name == COLLECTION_STEPS }
      ?.items
      ?.mapNotNullTo(goal.steps) { step -> mapStep(step, goal, authorship, mode) }

    item.collections.firstOrNull { it.name == COLLECTION_NOTES }
      ?.items
      ?.mapNotNullTo(goal.freeTexts) { note -> mapGoalNote(note, goal, authorship, mode) }

    return goal
  }

  private fun mapStep(item: CollectionItem, goal: GoalEntity, authorship: Map<UUID, ItemAuthorship>, mode: MappingMode): StepEntity? {
    mode.validateItem(item, setOf("description", "actor", "status"), setOf("status_date"))
    val description = mode.string(item.answers, "description") ?: run {
      mode.reject("Step is missing description")
      log.warn("Step {} missing 'description'; skipping", item.uuid)
      return null
    }
    val actorKey = mode.string(item.answers, "actor") ?: run {
      mode.reject("Step is missing actor")
      log.warn("Step {} missing 'actor'; skipping", item.uuid)
      return null
    }
    val actor = ACTOR_BY_KEY[actorKey] ?: run {
      mode.reject("Step has unsupported actor")
      log.warn("Step {} has unknown actor '{}'; skipping", item.uuid, actorKey)
      return null
    }
    val statusKey = mode.string(item.answers, "status") ?: run {
      mode.reject("Step is missing status")
      log.warn("Step {} missing 'status'; skipping", item.uuid)
      return null
    }
    val status = STEP_STATUS_BY_KEY[statusKey] ?: run {
      mode.reject("Step has unsupported status")
      log.warn("Step {} has unknown status '{}'; skipping", item.uuid, statusKey)
      return null
    }
    val stepAuthorship = mode.authorship(authorship, item, "step")
    return StepEntity(
      id = snapshotItemId(goal.id, item.uuid),
      sourceItemId = item.uuid,
      goal = goal,
      descriptionLength = description.length,
      descriptionHash = sha256Hex(description),
      description = description,
      actor = actor,
      status = status,
      statusDate = mode.instant(item.properties, "status_date"),
      createdAt = item.createdAt.toInstant(),
      createdByUserId = stepAuthorship.createdBy,
      createdByUserName = stepAuthorship.createdByName,
      createdBySourceUserId = stepAuthorship.createdBySourceUserId,
      createdByAuthSource = stepAuthorship.createdByAuthSource,
    )
  }

  private fun mapGoalNote(item: CollectionItem, goal: GoalEntity, authorship: Map<UUID, ItemAuthorship>, mode: MappingMode): FreeTextEntity? {
    mode.validateItem(item, setOf("note"), setOf("type", "created_at"))
    val text = mode.string(item.answers, "note") ?: run {
      mode.reject("Goal note is missing note")
      log.warn("Goal note {} missing 'note'; skipping", item.uuid)
      return null
    }
    val createdAt = mode.instant(item.properties, "created_at") ?: run {
      mode.reject("Goal note is missing created_at")
      log.warn("Goal note {} missing 'created_at' property; skipping", item.uuid)
      return null
    }
    // aap-ui omits 'type' for progress notes; legacy migrator emits explicit "PROGRESS". Both map to PROGRESS.
    val noteTypeKey = mode.string(item.properties, "type")
    val noteType = if (noteTypeKey == null) {
      GoalNoteType.PROGRESS
    } else {
      GOAL_NOTE_TYPE_BY_KEY[noteTypeKey] ?: run {
        mode.reject("Goal note has unsupported type")
        log.warn("Goal note {} has unknown type '{}'; skipping", item.uuid, noteTypeKey)
        return null
      }
    }
    val noteAuthorship = mode.authorship(authorship, item, "goal note")
    return FreeTextEntity(
      id = snapshotItemId(goal.id, item.uuid),
      sourceItemId = item.uuid,
      type = FreeTextType.GOAL_NOTE,
      textLength = text.length,
      textHash = sha256Hex(text),
      text = text,
      goal = goal,
      createdByUserId = noteAuthorship.createdBy,
      createdAt = createdAt,
      goalNoteType = noteType,
      createdByUserName = noteAuthorship.createdByName,
      createdBySourceUserId = noteAuthorship.createdBySourceUserId,
      createdByAuthSource = noteAuthorship.createdByAuthSource,
    )
  }

  private enum class MappingMode {
    INGEST,
    REPAIR,
    ;

    fun reject(message: String) {
      if (this == REPAIR) throw SnapshotRepairRejected(message)
    }

    fun validateCollections(collections: List<Collection>, vararg allowed: String) {
      if (this != REPAIR) return
      if (collections.any { it.name !in allowed && it.items.isNotEmpty() }) reject("Unsupported non-empty collection")
      if (collections.filter { it.name in allowed }.groupingBy { it.name }.eachCount().any { it.value > 1 }) {
        reject("Duplicate repairable collection")
      }
    }

    fun validateItem(item: CollectionItem, answers: Set<String>, properties: Set<String>, vararg collections: String) {
      if (this != REPAIR) return
      if (!answers.containsAll(item.answers.keys) || !properties.containsAll(item.properties.keys)) reject("Unsupported repair item field")
      validateCollections(item.collections, *collections)
    }

    fun string(values: Map<String, Value>, key: String): String? {
      if (key in values && values[key] !is SingleValue) reject("Expected a single value for $key")
      return values.asString(key)
    }

    fun strings(values: Map<String, Value>, key: String): List<String> {
      if (key in values && values[key] == null) reject("Expected a value for $key")
      return values.asStringList(key)
    }

    fun instant(values: Map<String, Value>, key: String): Instant? {
      val value = string(values, key) ?: return null
      return value.toInstantOrNull().also { if (it == null) reject("Invalid timestamp for $key") }
    }

    fun targetDate(values: Map<String, Value>): LocalDate? {
      val value = string(values, "target_date") ?: return null
      if (this == INGEST) return value.toLocalDateOrNull()
      return try {
        when {
          'T' !in value -> LocalDate.parse(value)
          else -> try {
            LocalDateTime.parse(value).toLocalDate()
          } catch (_: DateTimeParseException) {
            OffsetDateTime.parse(value).toLocalDate()
          }
        }
      } catch (_: DateTimeParseException) {
        throw SnapshotRepairRejected("Invalid target_date")
      }
    }

    fun authorship(authorship: Map<UUID, ItemAuthorship>, item: CollectionItem, kind: String): ItemAuthorship = authorship[item.uuid] ?: run {
      reject("Missing timeline authorship for $kind")
      error("No timeline authorship found for $kind ${item.uuid}")
    }
  }

  private companion object {
    private val log = LoggerFactory.getLogger(SentencePlanMapper::class.java)

    // Keep an item's row ID stable within a snapshot without sharing it across snapshots.
    private fun snapshotItemId(parentId: UUID, itemId: UUID): UUID = scopedId(parentId, itemId.toString())

    private fun scopedId(parentId: UUID, key: String): UUID = UUID.nameUUIDFromBytes("$parentId:$key".toByteArray())
  }
}
