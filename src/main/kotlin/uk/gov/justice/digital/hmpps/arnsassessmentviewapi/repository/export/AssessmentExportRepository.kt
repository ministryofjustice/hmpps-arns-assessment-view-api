package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.repository.export

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.stereotype.Repository
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export.AssessmentExportEntity
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.entity.export.AssessmentExportId

@Repository
interface AssessmentExportRepository : JpaRepository<AssessmentExportEntity, AssessmentExportId>
