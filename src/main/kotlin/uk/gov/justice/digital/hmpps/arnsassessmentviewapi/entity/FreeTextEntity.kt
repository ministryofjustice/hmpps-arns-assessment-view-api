package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.FetchType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.Table
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "free_text")
class FreeTextEntity(
  @Id
  val id: UUID,

  @Column(name = "source_item_id")
  val sourceItemId: UUID? = null,

  @Column(name = "agreement_answer_key")
  val agreementAnswerKey: String? = null,

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  val type: FreeTextType,

  @Column(name = "text_length", nullable = false)
  val textLength: Int,

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "goal_id")
  val goal: GoalEntity? = null,

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "plan_agreement_id")
  val planAgreement: PlanAgreementEntity? = null,

  @Column(name = "created_by_user_id", nullable = false)
  val createdByUserId: UUID,

  @Column(name = "created_at", nullable = false)
  val createdAt: Instant,

  @Enumerated(EnumType.STRING)
  @Column(name = "goal_note_type")
  val goalNoteType: GoalNoteType? = null,

  @Column(name = "text_hash")
  val textHash: String? = null,

  @Column(name = "text")
  val text: String? = null,

  @Column(name = "created_by_user_name")
  val createdByUserName: String? = null,

  @Column(name = "created_by_source_user_id")
  val createdBySourceUserId: String? = null,

  @Column(name = "created_by_auth_source")
  val createdByAuthSource: String? = null,
)
