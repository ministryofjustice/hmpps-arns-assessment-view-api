package uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.reactive.function.client.bodyToMono
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.AssessmentVersionQuery
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.AssessmentVersionQueryResult
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.ExternalIdentifier
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.GetAssessmentsModifiedSinceQuery
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.GetAssessmentsModifiedSinceResult
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.GetAssessmentsSoftDeletedSinceQuery
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.GetAssessmentsSoftDeletedSinceResult
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.IdentifierType
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.QueriesRequest
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.QueriesResponse
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.RequestableQuery
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.TimelineQuery
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.TimelineQueryResult
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.UserDetails
import uk.gov.justice.digital.hmpps.arnsassessmentviewapi.client.dto.UuidIdentifier
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

@Component
class AapApiClient(
  private val aapApiWebClient: WebClient,
  private val objectMapper: ObjectMapper,
) {
  fun queryModifiedSince(
    assessmentType: String,
    since: LocalDateTime,
    after: UUID? = null,
    limit: Int = 50,
  ): GetAssessmentsModifiedSinceResult {
    log.info("Querying AAP for {} modified since {} (after={})", assessmentType, since, after)
    return executeQuery(
      GetAssessmentsModifiedSinceQuery(
        user = SYNC_USER,
        assessmentType = assessmentType,
        since = since,
        after = after,
        limit = limit,
      ),
    )
  }

  // Same as queryModifiedSince but with raw json,.
  fun queryModifiedSinceRaw(
    assessmentType: String,
    since: LocalDateTime,
    after: UUID? = null,
    limit: Int = 50,
  ): JsonNode {
    log.info("Querying AAP for {} modified since {} (after={}, raw)", assessmentType, since, after)
    val query = GetAssessmentsModifiedSinceQuery(
      user = SYNC_USER,
      assessmentType = assessmentType,
      since = since,
      after = after,
      limit = limit,
    )
    val result: JsonNode = executeRawQuery(query)
    if (!result.path("assessments").isArray) {
      error("Malformed AAP /query response: no assessments array")
    }
    return result
  }

  // The assessment as raw json.
  fun queryLatestRaw(assessmentUuid: UUID): JsonNode {
    log.info("Querying AAP for latest version of assessment {} (raw)", assessmentUuid)
    val result: JsonNode = executeRawQuery(AssessmentVersionQuery(user = SYNC_USER, assessmentIdentifier = UuidIdentifier(assessmentUuid)))
    // formVersion is always sent, as "" when deleted, so a missing one means the response is broken
    if (!result.path("assessmentUuid").isTextual || !result.path("formVersion").isTextual) {
      error("Malformed AAP /query response: no assessmentUuid or formVersion")
    }
    return result
  }

  fun querySoftDeletedSince(
    assessmentType: String,
    since: LocalDateTime,
  ): List<UUID> {
    log.info("Querying AAP for {} soft-deleted since {}", assessmentType, since)
    val result: GetAssessmentsSoftDeletedSinceResult = executeQuery(
      GetAssessmentsSoftDeletedSinceQuery(user = SYNC_USER, assessmentType = assessmentType, since = since),
    )
    return result.assessments
  }

  // A CRN can be associated with several sentence plans,
  // but aap-api's AssessmentVersionQuery can resolve an ExternalIdentifier by selecting
  // the most recently created assessment matching the CRN and assessment type.
  // So this call returns at most the latest sentence plan for the CRN, earlier ones are not surfaced.
  fun queryAssessmentByCrn(crn: String, assessmentType: String, user: UserDetails): AssessmentVersionQueryResult? {
    log.info("Querying AAP for {} by CRN", assessmentType)
    return try {
      executeQuery<AssessmentVersionQueryResult>(
        AssessmentVersionQuery(
          user = user,
          assessmentIdentifier = ExternalIdentifier(
            identifier = crn,
            identifierType = IdentifierType.CRN,
            assessmentType = assessmentType,
          ),
        ),
      )
    } catch (ex: WebClientResponseException) {
      if (ex.statusCode == HttpStatus.NOT_FOUND) {
        log.info("AAP returned 404 for {} CRN lookup", assessmentType)
        null
      } else {
        throw ex
      }
    }
  }

  fun queryAt(assessmentUuid: UUID, asOf: LocalDateTime): AssessmentVersionQueryResult? {
    val effective = historicQueryTimestamp(asOf)
    log.info("Querying AAP for assessment {} as of {} (effective {})", assessmentUuid, asOf, effective)
    return try {
      executeQuery<AssessmentVersionQueryResult>(
        AssessmentVersionQuery(
          user = INGEST_USER,
          assessmentIdentifier = UuidIdentifier(assessmentUuid),
          timestamp = effective,
        ),
      )
    } catch (ex: WebClientResponseException) {
      if (ex.statusCode == HttpStatus.NOT_FOUND) {
        log.info("AAP returned 404 for assessment {} as of {}", assessmentUuid, asOf)
        null
      } else {
        throw ex
      }
    }
  }

  fun queryTimeline(
    assessmentUuid: UUID,
    includeEventTypes: Set<String>? = null,
    includeCustomTypes: Set<String>? = null,
    pageNumber: Int = 0,
    pageSize: Int = 50,
  ): TimelineQueryResult = executeQuery(
    TimelineQuery(
      user = SYNC_USER,
      assessmentIdentifier = UuidIdentifier(assessmentUuid),
      includeEventTypes = includeEventTypes,
      includeCustomTypes = includeCustomTypes,
      pageNumber = pageNumber,
      pageSize = pageSize,
    ),
  )

  private fun executeRawQuery(query: RequestableQuery): JsonNode {
    val body: String = aapApiWebClient.post()
      .uri("/query")
      .contentType(MediaType.APPLICATION_JSON)
      .bodyValue(QueriesRequest(queries = listOf(query)))
      .retrieve()
      .bodyToMono<String>()
      .block()
      ?: error("Null response from AAP /query")
    return objectMapper.readTree(body).path("queries").path(0).path("result")
  }

  private inline fun <reified T> executeQuery(query: RequestableQuery): T {
    val response = aapApiWebClient.post()
      .uri("/query")
      .contentType(MediaType.APPLICATION_JSON)
      .bodyValue(QueriesRequest(queries = listOf(query)))
      .retrieve()
      .bodyToMono<QueriesResponse<T>>()
      .block()
      ?: error("Null response from AAP /query")
    return response.queries.first().result
  }

  private companion object {
    private val log = LoggerFactory.getLogger(this::class.java)
    private val SYNC_USER = UserDetails(id = "view-api-sync", name = "View API Sync")
    private val INGEST_USER = UserDetails(id = "view-api-ingest", name = "View API Snapshot Ingest")
  }
}

// Match the end of the millisecond used by AAP UI's historic plan view.
internal fun historicQueryTimestamp(asOf: LocalDateTime): LocalDateTime = asOf.truncatedTo(ChronoUnit.MILLIS).plus(999, ChronoUnit.MICROS)
