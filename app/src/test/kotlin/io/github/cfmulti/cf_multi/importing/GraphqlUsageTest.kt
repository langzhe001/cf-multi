package io.github.cfmulti.cf_multi.importing

import io.github.cfmulti.cf_multi.core.ResourceSectionErrorKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.URI

/** Fake-HTTP tests: fixed templates + variable escaping, tolerant
 *  parse/aggregation, per-section isolation, 429 backoff, host pin. */
class GraphqlUsageTest {
    private val token = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-AB"
    private val accountId = "0123456789abcdef0123456789abcdef"
    // 2027-01-01T12:00:00Z
    private val now = 1_798_804_800_000L

    private class FakePost(
        val handler: (GraphqlRequestSpec) -> ResourcesHttpResponse,
    ) : GraphqlHttpPost {
        val requests = mutableListOf<GraphqlRequestSpec>()
        override fun post(request: GraphqlRequestSpec): ResourcesHttpResponse {
            requests += request
            assertEquals("POST", request.method)
            assertTrue(isPinnedGraphqlUri(request.uri))
            assertEquals(GRAPHQL_URI_STRING, request.uri.toString())
            return handler(request)
        }
    }

    private fun data(dataset: String, rowsJson: String) = ResourcesHttpResponse(
        200,
        """{"data":{"viewer":{"accounts":[{"$dataset":$rowsJson}]}}""" +
            ""","errors":null}""",
    )

    /** Happy-path fake keyed by dataset name inside the fixed query. */
    private fun happyHandler(req: GraphqlRequestSpec): ResourcesHttpResponse {
        val body = req.body
        return when {
            body.contains("workersInvocationsAdaptive") -> data(
                "workersInvocationsAdaptive",
                """[{"sum":{"requests":100,"errors":2,"subrequests":30},""" +
                    """"dimensions":{"scriptName":"api"}},""" +
                    """{"sum":{"requests":50,"errors":1,"subrequests":10},""" +
                    """"dimensions":{"scriptName":"web"}}]""",
            )
            body.contains("kvOperationsAdaptiveGroups") -> data(
                "kvOperationsAdaptiveGroups",
                """[{"sum":{"requests":70},"dimensions":{"actionType":"read"}},""" +
                    """{"sum":{"requests":30},"dimensions":{"actionType":"write"}}]""",
            )
            body.contains("kvStorageAdaptiveGroups") -> data(
                "kvStorageAdaptiveGroups",
                // Two days for ns1: only the latest counts.
                """[{"max":{"keyCount":5,"byteCount":500},""" +
                    """"dimensions":{"date":"2027-01-01","namespaceId":"ns1"}},""" +
                    """{"max":{"keyCount":3,"byteCount":300},""" +
                    """"dimensions":{"date":"2026-12-31","namespaceId":"ns1"}},""" +
                    """{"max":{"keyCount":7,"byteCount":700},""" +
                    """"dimensions":{"date":"2026-12-30","namespaceId":"ns2"}}]""",
            )
            body.contains("d1AnalyticsAdaptiveGroups") -> data(
                "d1AnalyticsAdaptiveGroups",
                """[{"sum":{"rowsRead":1000,"rowsWritten":40,""" +
                    """"readQueries":90,"writeQueries":10}}]""",
            )
            body.contains("r2OperationsAdaptiveGroups") -> data(
                "r2OperationsAdaptiveGroups",
                """[{"sum":{"requests":12},"dimensions":{"actionType":"GetObject"}},""" +
                    """{"sum":{"requests":3},"dimensions":{"actionType":"PutObject"}}]""",
            )
            body.contains("r2StorageAdaptiveGroups") -> data(
                "r2StorageAdaptiveGroups",
                // Two snapshots for b1: only the latest counts.
                """[{"max":{"objectCount":9,"uploadCount":1,""" +
                    """"payloadSize":900,"metadataSize":90},""" +
                    """"dimensions":{"datetime":"2027-01-01T10:00:00Z",""" +
                    """"bucketName":"b1"}},""" +
                    """{"max":{"objectCount":4,"uploadCount":0,""" +
                    """"payloadSize":400,"metadataSize":40},""" +
                    """"dimensions":{"datetime":"2026-12-20T10:00:00Z",""" +
                    """"bucketName":"b1"}},""" +
                    """{"max":{"objectCount":2,"uploadCount":0,""" +
                    """"payloadSize":200,"metadataSize":20},""" +
                    """"dimensions":{"datetime":"2026-12-31T10:00:00Z",""" +
                    """"bucketName":"b2"}}]""",
            )
            else -> fail("unexpected query: $body").let { data("x", "[]") }
        }
    }

    private fun api(
        http: GraphqlHttpPost,
        sleeps: MutableList<Long> = mutableListOf(),
    ) = GraphqlUsageApi(http, sleeper = ResourcesSleeper { sleeps += it })

    private fun section(usage: AccountUsage, label: String, period: String) =
        usage.sections.single { it.label == label && it.periodLabel == period }

    @Test
    fun aggregatesAllVerifiedSections() {
        val http = FakePost { happyHandler(it) }
        val usage = api(http).fetchUsage(token, accountId, nowMillis = now)

        val workers = section(usage, "Workers 请求量", "近24小时")
        assertNull(workers.error)
        assertEquals(150L, workers.lines.single { it.label == "请求" }.value)
        assertEquals(3L, workers.lines.single { it.label == "错误" }.value)
        assertEquals(40L, workers.lines.single { it.label == "子请求" }.value)
        assertEquals("workersInvocationsAdaptive", workers.source)

        val kvOps = usage.sections.single {
            it.label == "KV 操作" && it.periodLabel.contains("近30天")
        }
        assertEquals(100L, kvOps.lines.single { it.label == "总操作数" }.value)
        assertEquals(70L, kvOps.lines.single { it.label == "read" }.value)

        val kvStorage = usage.sections.single { it.label == "KV 存储（最新）" }
        // Latest per namespace: ns1 5/500 + ns2 7/700, not all days.
        assertEquals(12L, kvStorage.lines.single { it.label == "键数量" }.value)
        assertEquals(
            1200L,
            kvStorage.lines.single { it.label.contains("byteCount") }.value,
        )

        val d1 = usage.sections.single {
            it.label == "D1 行读/行写" && it.periodLabel.contains("近30天")
        }
        assertEquals(
            1000L, d1.lines.single { it.label.contains("rowsRead") }.value,
        )
        assertEquals(
            40L, d1.lines.single { it.label.contains("rowsWritten") }.value,
        )

        val r2Ops = section(usage, "R2 操作", "近30天")
        assertEquals(15L, r2Ops.lines.single { it.label == "总操作数" }.value)

        val r2Storage = usage.sections.single { it.label == "R2 存储（最新）" }
        assertEquals(11L, r2Storage.lines.single { it.label == "对象数" }.value)
        assertEquals(
            1100L,
            r2Storage.lines.single { it.label.contains("payloadSize") }.value,
        )

        // Unverified surfaces: explicit no-interface, value null.
        val pages = usage.sections.single { it.label == "Pages Functions 请求量" }
        assertNull(pages.error)
        assertNull(pages.lines.single().value)
        assertTrue(pages.lines.single().note!!.contains("无接口"))
        val d1Storage = usage.sections.single { it.label == "D1 存储" }
        assertNull(d1Storage.lines.single().value)
        assertTrue(d1Storage.lines.single().note!!.contains("无接口"))

        // 6 queried datasets, ops x2 periods + storage x1 = 10 POSTs;
        // no request is ever made for Pages / D1 storage.
        assertEquals(10, http.requests.size)
        assertTrue(http.requests.none {
            it.body.contains("pagesFunctionsInvocationsAdaptiveGroups") ||
                it.body.contains("d1StorageAdaptiveGroups")
        })
        assertTrue(http.requests.all {
            it.headers["Authorization"] == "Bearer $token" &&
                it.headers["Content-Type"] == "application/json"
        })
    }

    @Test
    fun variablesAreEscapedAndTemplatesFixed() {
        // Encoder escaping: a hostile variable value round-trips as a
        // JSON string and cannot break out into the query text.
        val hostile = """x"} { viewer { accounts { evil } } } #"""
        val body = buildGraphqlBody(
            GraphqlTemplates.WORKERS,
            mapOf("accountTag" to hostile, "start" to "s", "end" to "e"),
        )
        val parsed = JsonMini.parse(body) as Map<*, *>
        assertEquals(GraphqlTemplates.WORKERS, parsed["query"])
        val vars = parsed["variables"] as Map<*, *>
        assertEquals(hostile, vars["accountTag"])

        // And a hostile account id is rejected before any HTTP call.
        val http = FakePost { happyHandler(it) }
        val usage = api(http).fetchUsage(token, hostile, nowMillis = now)
        assertEquals(0, http.requests.size)
        assertTrue(usage.sections.any {
            it.error?.kind == ResourceSectionErrorKind.PARSE
        })
        // No-interface entries still render without a request.
        assertTrue(usage.sections.any { it.label == "Pages Functions 请求量" })
    }

    @Test
    fun periodVariablesUseUtcRanges() {
        val http = FakePost { happyHandler(it) }
        api(http).fetchUsage(token, accountId, nowMillis = now)
        val bodies = http.requests.map { it.body }
        // Workers/R2 datetime: exact last-24h and last-30d instants.
        assertTrue(bodies.any {
            it.contains("workersInvocationsAdaptive") &&
                it.contains("2026-12-31T12:00:00Z") &&
                it.contains("2027-01-01T12:00:00Z")
        })
        assertTrue(bodies.any {
            it.contains("workersInvocationsAdaptive") &&
                it.contains("2026-12-02T12:00:00Z")
        })
        // KV/D1 date granularity: yesterday..today and 30 UTC dates.
        assertTrue(bodies.any {
            it.contains("kvOperationsAdaptiveGroups") &&
                it.contains("\"start\":\"2026-12-31\"") &&
                it.contains("\"end\":\"2027-01-01\"")
        })
        assertTrue(bodies.any {
            it.contains("d1AnalyticsAdaptiveGroups") &&
                it.contains("\"start\":\"2026-12-03\"")
        })
        assertTrue(bodies.all { it.contains("\"accountTag\":\"$accountId\"") })
    }

    @Test
    fun sectionFailureIsIsolated() {
        val http = FakePost { req ->
            if (req.body.contains("kvOperationsAdaptiveGroups")) {
                ResourcesHttpResponse(
                    200,
                    """{"data":null,"errors":[{"message":""" +
                        """"not authorized for that account"}]}""",
                )
            } else if (req.body.contains("r2OperationsAdaptiveGroups")) {
                ResourcesHttpResponse(403, """{"errors":[{"message":"no"}]}""")
            } else {
                happyHandler(req)
            }
        }
        val usage = api(http).fetchUsage(token, accountId, nowMillis = now)
        val kv = usage.sections.filter { it.label == "KV 操作" }
        assertEquals(2, kv.size)
        assertTrue(kv.all {
            it.error?.kind == ResourceSectionErrorKind.PERMISSION
        })
        assertTrue(kv.all { it.error!!.message.contains("Account Analytics") })
        val r2 = usage.sections.filter { it.label == "R2 操作" }
        assertTrue(r2.all { it.error?.kind == ResourceSectionErrorKind.PERMISSION })
        // Other sections unaffected.
        assertNull(section(usage, "Workers 请求量", "近24小时").error)
        assertNull(usage.sections.single { it.label == "R2 存储（最新）" }.error)
        assertTrue(usage.sections.none {
            it.error?.message?.contains(token) == true
        })
    }

    @Test
    fun rateLimitHonorsRetryAfterThenSucceeds() {
        val sleeps = mutableListOf<Long>()
        var workersCalls = 0
        val http = FakePost { req ->
            if (req.body.contains("workersInvocationsAdaptive")) {
                workersCalls++
                if (workersCalls == 1) {
                    return@FakePost ResourcesHttpResponse(
                        429, """{"errors":[]}""",
                        mapOf("Retry-After" to "3"),
                    )
                }
            }
            happyHandler(req)
        }
        val usage = api(http, sleeps).fetchUsage(token, accountId, nowMillis = now)
        assertEquals(listOf(3000L), sleeps)
        assertNull(section(usage, "Workers 请求量", "近24小时").error)
    }

    @Test
    fun rateLimitExhaustionIsSectionErrorOnly() {
        val sleeps = mutableListOf<Long>()
        val http = FakePost { req ->
            if (req.body.contains("d1AnalyticsAdaptiveGroups")) {
                ResourcesHttpResponse(429, """{"errors":[]}""")
            } else {
                happyHandler(req)
            }
        }
        val usage = api(http, sleeps).fetchUsage(token, accountId, nowMillis = now)
        val d1 = usage.sections.filter { it.label == "D1 行读/行写" }
        assertTrue(d1.all {
            it.error?.kind == ResourceSectionErrorKind.RATE_LIMITED
        })
        // Bounded retries per section, exponential backoff.
        assertEquals(
            listOf(1000L, 2000L, 4000L, 1000L, 2000L, 4000L), sleeps,
        )
        assertNull(section(usage, "Workers 请求量", "近30天").error)
    }

    @Test
    fun redirectBadJsonAndMissingDatasetAreSectionErrors() {
        val redirect = api(FakePost {
            ResourcesHttpResponse(
                302, "", mapOf("Location" to "https://evil.example"),
            )
        }).fetchUsage(token, accountId, nowMillis = now)
        assertTrue(redirect.sections.filter { it.error != null }.all {
            it.error?.kind == ResourceSectionErrorKind.REDIRECT
        })

        val badJson = api(FakePost {
            ResourcesHttpResponse(200, "not json")
        }).fetchUsage(token, accountId, nowMillis = now)
        assertTrue(badJson.sections.filter { it.error != null }.all {
            it.error?.kind == ResourceSectionErrorKind.PARSE
        })

        // Well-formed GraphQL but the dataset key is absent.
        val missing = api(FakePost { data("somethingElse", "[]") })
            .fetchUsage(token, accountId, nowMillis = now)
        assertTrue(missing.sections.filter { it.error != null }.all {
            it.error?.kind == ResourceSectionErrorKind.PARSE
        })
        // Empty accounts list = no rows, tolerant zeros, not a crash.
        val empty = api(FakePost {
            ResourcesHttpResponse(
                200, """{"data":{"viewer":{"accounts":[]}},"errors":null}""",
            )
        }).fetchUsage(token, accountId, nowMillis = now)
        assertNull(section(empty, "Workers 请求量", "近24小时").error)
        assertEquals(
            0L,
            section(empty, "Workers 请求量", "近24小时")
                .lines.single { it.label == "请求" }.value,
        )
    }

    @Test
    fun hostPinRejectsEverythingButExactGraphqlUri() {
        assertTrue(isPinnedGraphqlUri(URI.create(GRAPHQL_URI_STRING)))
        val rejected = listOf(
            "http://api.cloudflare.com/client/v4/graphql",
            "https://evil.example/client/v4/graphql",
            "https://api.cloudflare.com.evil.example/client/v4/graphql",
            "https://api.cloudflare.com:8443/client/v4/graphql",
            "https://user@api.cloudflare.com/client/v4/graphql",
            "https://api.cloudflare.com/client/v4/graphql?x=1",
            "https://api.cloudflare.com/client/v4/graphql#frag",
            "https://api.cloudflare.com/client/v4/accounts",
            "https://api.cloudflare.com/client/v4/graphql/extra",
            "https://dash.cloudflare.com/client/v4/graphql",
        )
        rejected.forEach { assertFalse(it, isPinnedGraphqlUri(URI.create(it))) }

        // The real client refuses before opening any connection.
        try {
            GraphqlHttpClient.post(
                GraphqlRequestSpec(
                    URI.create("https://evil.example/client/v4/graphql"),
                    mapOf("Authorization" to "Bearer $token"),
                    "{}",
                ),
            )
            fail("non-pinned URI must throw")
        } catch (e: IllegalArgumentException) {
            assertFalse(e.message!!.contains(token))
        }
    }
}
