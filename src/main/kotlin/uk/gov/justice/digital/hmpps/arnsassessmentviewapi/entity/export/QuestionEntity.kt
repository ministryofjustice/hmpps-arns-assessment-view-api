package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "question", schema = "assessment_reporting")
class QuestionEntity(
  @Id
  @Column(name = "id", nullable = false)
  val id: UUID,

  @Enumerated(EnumType.STRING)
  @Column(name = "assessment_type", nullable = false)
  val assessmentType: AssessmentType,

  @Column(name = "product_version", nullable = false)
  val productVersion: String,

  @Column(name = "question_code", nullable = false)
  val questionCode: String,

  @Column(name = "section", nullable = false)
  val section: String,

  @Column(name = "question_text", nullable = false)
  val questionText: String,

  @Column(name = "import_timestamp", nullable = false)
  val importTimestamp: Instant,
)
