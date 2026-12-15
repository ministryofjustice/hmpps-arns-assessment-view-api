package uk.gov.justice.digital.hmpps.arnsassessmentviewapi

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.runApplication
import org.springframework.core.env.Profiles
import org.springframework.scheduling.annotation.EnableScheduling

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
class ArnsAssessmentViewApi

fun main(args: Array<String>) {
  val context = runApplication<ArnsAssessmentViewApi>(*args)
  if (context.environment.acceptsProfiles(Profiles.of("snapshot-repair"))) context.close()
}
