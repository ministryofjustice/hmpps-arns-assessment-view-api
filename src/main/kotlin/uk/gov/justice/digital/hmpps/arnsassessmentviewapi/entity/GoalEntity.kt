package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity

import jakarta.persistence.CascadeType
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.FetchType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.OneToMany
import jakarta.persistence.Table
import org.hibernate.annotations.BatchSize
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

@Entity
@Table(name = "goal")
class GoalEntity(
  @Id
  val id: UUID,

  @Column(name = "source_item_id", nullable = false)
  val sourceItemId: UUID,

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "sentence_plan_id", nullable = false)
  val sentencePlan: SentencePlanEntity,

  @Column(name = "title_length", nullable = false)
  val titleLength: Int,

  @Column(name = "title_hash", nullable = false)
  val titleHash: String,

  @Column(name = "title", nullable = false)
  val title: String,

  @Enumerated(EnumType.STRING)
  @Column(name = "area_of_need", nullable = false)
  val areaOfNeed: CriminogenicNeed,

  @Column(name = "target_date")
  val targetDate: LocalDate? = null,

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  val status: GoalStatus,

  @Column(name = "status_date")
  val statusDate: Instant? = null,

  @Column(name = "created_at", nullable = false)
  val createdAt: Instant,

  @Column(name = "updated_at", nullable = false)
  val updatedAt: Instant,

  @Column(name = "goal_order", nullable = false)
  val goalOrder: Int,

  @Column(name = "created_by_user_id", nullable = false)
  val createdByUserId: UUID,

  @Column(name = "updated_by_user_id")
  val updatedByUserId: UUID? = null,

  @OneToMany(mappedBy = "goal", cascade = [CascadeType.ALL], orphanRemoval = true, fetch = FetchType.LAZY)
  @BatchSize(size = 25)
  val relatedAreasOfNeed: MutableList<GoalRelatedAreaOfNeedEntity> = mutableListOf(),

  @OneToMany(mappedBy = "goal", cascade = [CascadeType.ALL], orphanRemoval = true, fetch = FetchType.LAZY)
  @BatchSize(size = 25)
  val freeTexts: MutableList<FreeTextEntity> = mutableListOf(),

  @OneToMany(mappedBy = "goal", cascade = [CascadeType.ALL], orphanRemoval = true, fetch = FetchType.LAZY)
  @BatchSize(size = 25)
  val steps: MutableList<StepEntity> = mutableListOf(),

  @Column(name = "created_by_user_name")
  val createdByUserName: String? = null,

  @Column(name = "created_by_source_user_id")
  val createdBySourceUserId: String? = null,

  @Column(name = "created_by_auth_source")
  val createdByAuthSource: String? = null,

  @Column(name = "updated_by_source_user_id")
  val updatedBySourceUserId: String? = null,

  @Column(name = "updated_by_auth_source")
  val updatedByAuthSource: String? = null,
)
