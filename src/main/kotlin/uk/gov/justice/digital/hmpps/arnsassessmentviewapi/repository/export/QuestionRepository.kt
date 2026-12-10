package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.repository.export

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export.QuestionEntity
import java.util.UUID

@Repository
interface QuestionRepository : JpaRepository<QuestionEntity, UUID> {
  @Transactional
  @Modifying
  @Query(
    value = """
      INSERT INTO assessment_reporting.question (assessment_type, product_version, question_code, section, question_text)
      VALUES (CAST(:assessmentType AS assessment_reporting.assessment_type), :productVersion, :questionCode, :section, :questionText)
      ON CONFLICT (assessment_type, product_version, question_code) DO NOTHING
    """,
    nativeQuery = true,
  )
  fun insertIfAbsent(
    @Param("assessmentType") assessmentType: String,
    @Param("productVersion") productVersion: String,
    @Param("questionCode") questionCode: String,
    @Param("section") section: String,
    @Param("questionText") questionText: String,
  ): Int
}
