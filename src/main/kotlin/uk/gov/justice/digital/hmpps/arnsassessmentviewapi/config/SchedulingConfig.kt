package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.config

import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.scheduling.annotation.SchedulingConfigurer
import org.springframework.scheduling.config.ScheduledTaskRegistrar
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service.SentencePlanSyncService
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.service.export.SanExportSyncService
import java.time.Duration

@Configuration
@Profile("!snapshot-repair")
class SchedulingConfig(
  private val appProperties: AppProperties,
  private val sentencePlanSyncService: SentencePlanSyncService,
  private val sanExportSyncService: SanExportSyncService,
) : SchedulingConfigurer {
  override fun configureTasks(taskRegistrar: ScheduledTaskRegistrar) {
    if (appProperties.sanExportSync.enabled) {
      val sanInterval = Duration.ofMinutes(appProperties.sanExportSync.intervalMinutes)
      log.info("SAN export sync scheduler is ENABLED (interval={})", sanInterval)
      taskRegistrar.addFixedDelayTask(sanExportSyncService::sync, sanInterval)
    } else {
      log.info("SAN export sync scheduler is DISABLED (app.san-export-sync.enabled=false)")
    }

    if (!appProperties.sentencePlanSync.enabled) {
      log.info("Sentence plan sync scheduler is DISABLED (app.sentence-plan-sync.enabled=false)")
      return
    }
    val interval = Duration.ofMinutes(appProperties.sentencePlanSync.intervalMinutes)
    log.info("Sentence plan sync scheduler is ENABLED (interval={})", interval)
    taskRegistrar.addFixedDelayTask(sentencePlanSyncService::sync, interval)
  }

  private companion object {
    private val log = LoggerFactory.getLogger(this::class.java)
  }
}
