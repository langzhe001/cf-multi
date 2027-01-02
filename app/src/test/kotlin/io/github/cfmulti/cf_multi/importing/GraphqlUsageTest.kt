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
        val requests = java.util.Collections.synchronizedList(
            mutableListOf<GraphqlRequestSpec>(),
        )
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
            // Hourly trend first: it shares the workers dataset name.
            // now = 2027-01-01T12:00Z, buckets 2026-12-31T13:00 ..
            // 2027-01-01T12:00 UTC. 11:15+11:45 sum into 11:00;
            // unparseable and out-of-bucket rows must be ignored.
            body.contains("CfUsageWorkersHourly") -> data(
                "workersInvocationsAdaptive",
                """[{"sum":{"requests":10},"dimensions":{"datetime":""" +
                    """"2027-01-01T11:15:00Z","scriptName":"api"}},""" +
                    """{"sum":{"requests":5},"dimensions":{"datetime":""" +
                    """"2027-01-01T11:45:00Z","scriptName":"web"}},""" +
                    """{"sum":{"requests":3},"dimensions":{"datetime":""" +
                    """"2027-01-01T12:00:00Z","scriptName":"api"}},""" +
                    """{"sum":{"requests":999},"dimensions":{"datetime":""" +
                    """"not-a-time","scriptName":"api"}},""" +
                    """{"sum":{"requests":777},"dimensions":{"datetime":""" +
                    """"2026-12-31T12:30:00Z","scriptName":"api"}}]""",
            )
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

    private fun section(
        usage: AccountUsage,
        key: String,
        window: UsageWindow?,
    ) = usage.sections.single { it.key == key && it.window == window }

    @Test
    fun aggregatesAllVerifiedSections() {
        val http = FakePost { happyHandler(it) }
        val usage = api(http).fetchUsage(token, accountId, nowMillis = now)

        val workers = section(usage, "workers", UsageWindow.TODAY)
        assertNull(workers.error)
        assertEquals(150L, workers.lines.single { it.label == "请求" }.value)
        assertEquals(3L, workers.lines.single { it.label == "错误" }.value)
        assertEquals(40L, workers.lines.single { it.label == "子请求" }.value)
        assertEquals("workersInvocationsAdaptive", workers.source)

        val kvOps = section(usage, "kv_ops", UsageWindow.D30)
        assertEquals(100L, kvOps.lines.single { it.label == "总操作数" }.value)
        assertEquals(70L, kvOps.lines.single { it.label == "read" }.value)

        val kvStorage = section(usage, "kv_storage", null)
        // Latest per namespace: ns1 5/500 + ns2 7/700, not all days.
        assertEquals(12L, kvStorage.lines.single { it.label == "键数量" }.value)
        assertEquals(
            1200L,
            kvStorage.lines.single { it.label.contains("byteCount") }.value,
        )

        val d1 = section(usage, "d1_rows", UsageWindow.D30)
        assertEquals(
            1000L, d1.lines.single { it.label.contains("rowsRead") }.value,
        )
        assertEquals(
            40L, d1.lines.single { it.label.contains("rowsWritten") }.value,
        )

        val r2Ops = section(usage, "r2_ops", UsageWindow.D30)
        assertEquals(15L, r2Ops.lines.single { it.label == "总操作数" }.value)

        val r2Storage = section(usage, "r2_storage", null)
        assertEquals(11L, r2Storage.lines.single { it.label == "对象数" }.value)
        assertEquals(
            1100L,
            r2Storage.lines.single { it.label.contains("payloadSize") }.value,
        )

        // Unverified surfaces: explicit no-interface, value null.
        val pages = section(usage, "pages", null)
        assertNull(pages.error)
        assertNull(pages.lines.single().value)
        assertTrue(pages.lines.single().note!!.contains("无接口"))
        val d1Storage = section(usage, "d1_storage", null)
        assertNull(d1Storage.lines.single().value)
        assertTrue(d1Storage.lines.single().note!!.contains("无接口"))

        // Hourly trend: 24 UTC buckets ending current hour start
        // (12:00), 11:00 bucket sums both scripts, junk ignored.
        assertNull(usage.hourlyError)
        assertFalse(usage.hourlyTruncated)
        assertEquals(24, usage.hourlyWorkers.size)
        assertEquals(now - 23 * 3_600_000L, usage.hourlyWorkers.first().hourStartMillis)
        assertEquals(now, usage.hourlyWorkers.last().hourStartMillis)
        assertEquals(15L, usage.hourlyWorkers[22].requests)
        assertEquals(3L, usage.hourlyWorkers[23].requests)
        assertEquals(18L, usage.hourlyWorkers.sumOf { it.requests })

        // 4 ops datasets x3 windows + 2 storage + 1 hourly = 15
        // POSTs, 16 sections; no request for Pages / D1 storage.
        assertEquals(15, http.requests.size)
        assertEquals(16, usage.sections.size)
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
        // No-interface entries still render without a request, and
        // the hourly trend is blocked the same isolated way.
        assertTrue(usage.sections.any { it.label == "Pages Functions 请求量" })
        assertTrue(usage.hourlyWorkers.isEmpty())
        assertEquals(
            ResourceSectionErrorKind.PARSE, usage.hourlyError?.kind,
        )
    }

    @Test
    fun periodVariablesUseUtcRanges() {
        val http = FakePost { happyHandler(it) }
        val usage = api(http).fetchUsage(token, accountId, nowMillis = now)
        val bodies = http.requests.map { it.body }
        // Workers/R2 datetime windows: TODAY = UTC day start..now,
        // D7 = now-7d..now, D30 = now-30d..now.
        for (dataset in listOf(
            "workersInvocationsAdaptive", "r2OperationsAdaptiveGroups",
        )) {
            val mine = bodies.filter {
                it.contains(dataset) && !it.contains("CfUsageWorkersHourly")
            }
            assertEquals(dataset, 3, mine.size)
            assertTrue(mine.any {
                it.contains("2027-01-01T00:00:00Z") &&
                    it.contains("2027-01-01T12:00:00Z")
            })
            assertTrue(mine.any { it.contains("2026-12-25T12:00:00Z") })
            assertTrue(mine.any { it.contains("2026-12-02T12:00:00Z") })
        }
        // KV/D1 date windows: today..today, today-6..today,
        // today-29..today (UTC calendar dates).
        for (dataset in listOf(
            "kvOperationsAdaptiveGroups", "d1AnalyticsAdaptiveGroups",
        )) {
            val mine = bodies.filter { it.contains(dataset) }
            assertEquals(dataset, 3, mine.size)
            assertTrue(mine.any {
                it.contains("\"start\":\"2027-01-01\"") &&
                    it.contains("\"end\":\"2027-01-01\"")
            })
            assertTrue(mine.any {
                it.contains("\"start\":\"2026-12-26\"")
            })
            assertTrue(mine.any {
                it.contains("\"start\":\"2026-12-03\"")
            })
        }
        // Hourly: separate last-24h query on the verified datetime
        // dimension, never the unverified datetimeHour dimension.
        val hourly = bodies.single { it.contains("CfUsageWorkersHourly") }
        assertTrue(hourly.contains("2026-12-31T12:00:00Z"))
        assertTrue(hourly.contains("2027-01-01T12:00:00Z"))
        assertTrue(hourly.contains("dimensions { datetime scriptName }"))
        assertTrue(bodies.none { it.contains("datetimeHour") })
        assertTrue(bodies.all { it.contains("\"accountTag\":\"$accountId\"") })

        // Keys/windows/labels: ops keys carry all three windows with
        // honest labels; storage/no-interface window stays null.
        for (key in listOf("workers", "kv_ops", "d1_rows", "r2_ops")) {
            val mine = usage.sections.filter { it.key == key }
            assertEquals(key, 3, mine.size)
            assertEquals(
                UsageWindow.entries.toSet(), mine.map { it.window }.toSet(),
            )
            assertTrue(section(usage, key, UsageWindow.TODAY)
                .periodLabel.startsWith("今日"))
            assertTrue(section(usage, key, UsageWindow.D7)
                .periodLabel.startsWith("近7天"))
            assertTrue(section(usage, key, UsageWindow.D30)
                .periodLabel.startsWith("近30天"))
            assertTrue(mine.all { it.periodLabel.contains("UTC") })
        }
        for (key in listOf("kv_storage", "d1_storage", "r2_storage", "pages")) {
            assertNull(key, section(usage, key, null).window)
        }
        assertEquals("今日", UsageWindow.TODAY.label)
        assertEquals("近7天", UsageWindow.D7.label)
        assertEquals("近30天", UsageWindow.D30.label)
        // Limits are verified reference now, never "未核实".
        assertTrue(AccountUsage.PERMISSION_NOTE.contains("已核实参考值"))
        assertFalse(AccountUsage.PERMISSION_NOTE.contains("未核实"))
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
        val kv = usage.sections.filter { it.key == "kv_ops" }
        assertEquals(3, kv.size)
        assertTrue(kv.all {
            it.error?.kind == ResourceSectionErrorKind.PERMISSION
        })
        assertTrue(kv.all { it.error!!.message.contains("Account Analytics") })
        val r2 = usage.sections.filter { it.key == "r2_ops" }
        assertTrue(r2.all { it.error?.kind == ResourceSectionErrorKind.PERMISSION })
        // Other sections unaffected.
        assertNull(section(usage, "workers", UsageWindow.TODAY).error)
        assertNull(section(usage, "r2_storage", null).error)
        assertNull(usage.hourlyError)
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
        assertNull(section(usage, "workers", UsageWindow.TODAY).error)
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
        val d1 = usage.sections.filter { it.key == "d1_rows" }
        assertEquals(3, d1.size)
        assertTrue(d1.all {
            it.error?.kind == ResourceSectionErrorKind.RATE_LIMITED
        })
        // Parallel sections: bounded retries, exponential backoff;
        // once a section exhausts 429 the gate trips and unlaunched
        // sections are skipped, so total sleeps <= 9, order varies.
        assertTrue(sleeps.size in 3..9)
        assertTrue(sleeps.all { it in listOf(1000L, 2000L, 4000L) })
        val w = section(usage, "workers", UsageWindow.D30)
        assertTrue(w.error == null ||
            w.error.kind == ResourceSectionErrorKind.RATE_LIMITED)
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
        assertEquals(
            ResourceSectionErrorKind.REDIRECT, redirect.hourlyError?.kind,
        )
        assertTrue(redirect.hourlyWorkers.isEmpty())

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
        assertNull(section(empty, "workers", UsageWindow.TODAY).error)
        assertEquals(
            0L,
            section(empty, "workers", UsageWindow.TODAY)
                .lines.single { it.label == "请求" }.value,
        )
        // No hourly rows = explicitly absent, not zero buckets.
        assertNull(empty.hourlyError)
        assertTrue(empty.hourlyWorkers.isEmpty())
    }

    @Test
    fun hourlyAbsentAndErrorAreIsolatedFromSections() {
        // Hourly returns no rows: empty list, no error, sections fine.
        val absent = api(FakePost { req ->
            if (req.body.contains("CfUsageWorkersHourly")) {
                data("workersInvocationsAdaptive", "[]")
            } else {
                happyHandler(req)
            }
        }).fetchUsage(token, accountId, nowMillis = now)
        assertTrue(absent.hourlyWorkers.isEmpty())
        assertNull(absent.hourlyError)
        assertNull(section(absent, "workers", UsageWindow.TODAY).error)

        // Hourly fails with permission: hourlyError only.
        val failed = api(FakePost { req ->
            if (req.body.contains("CfUsageWorkersHourly")) {
                ResourcesHttpResponse(
                    403, """{"errors":[{"message":"not authorized"}]}""",
                )
            } else {
                happyHandler(req)
            }
        }).fetchUsage(token, accountId, nowMillis = now)
        assertTrue(failed.hourlyWorkers.isEmpty())
        assertEquals(
            ResourceSectionErrorKind.PERMISSION, failed.hourlyError?.kind,
        )
        assertTrue(failed.sections.all {
            it.error == null || it.key == "d1_storage" || it.key == "pages"
        })
        assertFalse(failed.hourlyError!!.message.contains(token))
    }

    @Test
    fun hourlyBucketingZeroDayAndTruncation() {
        // Present-but-zero rows still yield 24 zero buckets.
        val zeroRows = listOf(
            mapOf(
                "sum" to mapOf("requests" to 0L),
                "dimensions" to mapOf(
                    "datetime" to "2027-01-01T11:05:00Z",
                    "scriptName" to "api",
                ),
            ),
        )
        val zero = bucketHourlyWorkers(zeroRows, now)
        assertEquals(24, zero.size)
        assertTrue(zero.all { it.requests == 0L })
        // Only unparseable rows = absent.
        assertTrue(bucketHourlyWorkers(
            listOf(mapOf(
                "sum" to mapOf("requests" to 5L),
                "dimensions" to mapOf("datetime" to "garbage"),
            )),
            now,
        ).isEmpty())
        assertTrue(bucketHourlyWorkers(emptyList(), now).isEmpty())

        // Row limit hit on the hourly query flags truncated.
        val manyRows = buildString {
            append("[")
            repeat(10_000) { i ->
                if (i > 0) append(",")
                append(
                    """{"sum":{"requests":1},"dimensions":{"datetime":""" +
                        """"2027-01-01T11:00:00Z","scriptName":"s$i"}}""",
                )
            }
            append("]")
        }
        val truncated = api(FakePost { req ->
            if (req.body.contains("CfUsageWorkersHourly")) {
                data("workersInvocationsAdaptive", manyRows)
            } else {
                happyHandler(req)
            }
        }).fetchUsage(token, accountId, nowMillis = now)
        assertTrue(truncated.hourlyTruncated)
        assertEquals(10_000L, truncated.hourlyWorkers[22].requests)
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
