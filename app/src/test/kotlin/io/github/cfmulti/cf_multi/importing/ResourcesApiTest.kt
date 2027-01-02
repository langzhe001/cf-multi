package io.github.cfmulti.cf_multi.importing

import io.github.cfmulti.cf_multi.core.InMemoryKvStore
import io.github.cfmulti.cf_multi.core.ResourceAccountRef
import io.github.cfmulti.cf_multi.core.ResourceSectionErrorKind
import io.github.cfmulti.cf_multi.core.ResourceUser
import io.github.cfmulti.cf_multi.core.ResourcesSnapshot
import io.github.cfmulti.cf_multi.core.ResourcesStore
import io.github.cfmulti.cf_multi.core.StoredCredentialKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Fake-HTTP tests: pagination, 429 backoff, permission isolation,
 *  parsing, quota no-interface lines, prefill choices, token store. */
class ResourcesApiTest {
    private val token = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-AB"
    private val accountId = "0123456789abcdef0123456789abcdef"

    private class FakeHttp(
        val handler: (ApiRequestSpec) -> ResourcesHttpResponse,
    ) : ResourcesHttpGet {
        val requests = java.util.Collections.synchronizedList(
            mutableListOf<ApiRequestSpec>(),
        )
        override fun get(request: ApiRequestSpec): ResourcesHttpResponse {
            requests += request
            assertEquals("GET", request.method)
            assertTrue(isAllowedCloudflareApiUri(request.uri))
            return handler(request)
        }
    }

    private fun ok(resultJson: String, resultInfo: String? = null) =
        ResourcesHttpResponse(
            200,
            """{"success":true,"errors":[],"result":$resultJson""" +
                (resultInfo?.let { ""","result_info":$it""" } ?: "") + "}",
        )

    private fun api(
        http: ResourcesHttpGet,
        sleeps: MutableList<Long> = mutableListOf(),
        perPage: Int = 2,
    ) = ResourcesApi(
        http,
        sleeper = ResourcesSleeper { sleeps += it },
        perPage = perPage,
    )

    @Test
    fun paginationFollowsResultInfo() {
        val http = FakeHttp { req ->
            val uri = req.uri.toString()
            when {
                uri.contains("/zones?") && uri.contains("page=1") -> ok(
                    """[{"id":"z1","name":"a.com","status":"active",""" +
                        """"account":{"id":"$accountId"},"plan":{"name":"Free"}},""" +
                        """{"id":"z2","name":"b.com","status":"pending"}]""",
                    """{"page":1,"per_page":2,"total_pages":2,"total_count":3}""",
                )
                uri.contains("/zones?") && uri.contains("page=2") -> ok(
                    """[{"id":"z3","name":"c.com","status":"active"}]""",
                    """{"page":2,"per_page":2,"total_pages":2,"total_count":3}""",
                )
                else -> fail("unexpected $uri").let { ok("[]") }
            }
        }
        val zones = api(http).fetchZones(token, accountId)
        assertNull(zones.error)
        assertEquals(listOf("a.com", "b.com", "c.com"), zones.items.map { it.name })
        assertEquals("Free", zones.items[0].planName)
        assertEquals(accountId, zones.items[0].accountId)
        assertTrue(http.requests.all {
            it.headers["Authorization"] == "Bearer $token"
        })
        assertTrue(http.requests[0].uri.toString().contains("account.id=$accountId"))
    }

    @Test
    fun rateLimitHonorsRetryAfterThenSucceeds() {
        val sleeps = mutableListOf<Long>()
        var calls = 0
        val http = FakeHttp {
            calls++
            if (calls == 1) {
                ResourcesHttpResponse(
                    429, """{"success":false,"errors":[]}""",
                    mapOf("Retry-After" to "3"),
                )
            } else {
                ok("""[{"id":"ns1","title":"cache"}]""")
            }
        }
        val kv = api(http, sleeps).fetchKvNamespaces(token, accountId)
        assertNull(kv.error)
        assertEquals("cache", kv.items.single().title)
        assertEquals(listOf(3000L), sleeps)
        assertTrue(
            http.requests[0].uri.toString()
                .contains("/accounts/$accountId/storage/kv/namespaces"),
        )
    }

    @Test
    fun rateLimitExhaustionIsSectionError() {
        val sleeps = mutableListOf<Long>()
        val http = FakeHttp {
            ResourcesHttpResponse(429, """{"success":false,"errors":[]}""")
        }
        val workers = api(http, sleeps).fetchWorkers(token, accountId)
        assertEquals(
            ResourceSectionErrorKind.RATE_LIMITED, workers.error?.kind,
        )
        assertEquals(3, sleeps.size) // bounded retries, exponential
        assertEquals(listOf(1000L, 2000L, 4000L), sleeps)
    }

    @Test
    fun permissionErrorIsolatedPerSection() {
        val http = FakeHttp { req ->
            val uri = req.uri.toString()
            when {
                uri.endsWith("/user") ->
                    ok("""{"id":"u1","email":"me@example.com"}""")
                uri.contains("/accounts?") ->
                    ok("""[{"id":"$accountId","name":"Main"}]""")
                uri.contains("/zones?") ->
                    ok("""[{"id":"z1","name":"a.com","status":"active"}]""")
                uri.contains("/dns_records") -> ok(
                    """[{"id":"r1","type":"A","name":"a.com",""" +
                        """"content":"192.0.2.1","ttl":300,"proxied":true}]""",
                )
                uri.contains("/workers/scripts") -> ResourcesHttpResponse(
                    403,
                    """{"success":false,"errors":[{"code":10000,""" +
                        """"message":"Authentication error"}]}""",
                )
                uri.contains("/storage/kv/namespaces") ->
                    ok("""[{"id":"ns1","title":"cache"}]""")
                uri.contains("/d1/database") -> ok(
                    """[{"uuid":"db-1","name":"app","file_size":4096}]""",
                )
                uri.contains("/r2/buckets") -> ok(
                    """{"buckets":[{"name":"assets","location":"WNAM"}]}""",
                )
                else -> fail("unexpected $uri").let { ok("[]") }
            }
        }
        val snap = api(http).fetchAll(token, "local1", accountId, nowMillis = 42)
        assertEquals("me@example.com", snap.user?.email)
        assertEquals(1, snap.zones.items.size)
        assertEquals("192.0.2.1", snap.dnsByZone["z1"]?.items?.single()?.content)
        assertTrue(snap.workers.isPermissionError)
        assertTrue(snap.workers.items.isEmpty())
        // Other sections unaffected by the Workers 403.
        assertEquals(1, snap.kvNamespaces.items.size)
        assertEquals(4096L, snap.d1Databases.items.single().fileSize)
        assertEquals("assets", snap.r2Buckets.items.single().name)
        assertFalse(snap.workers.error!!.message.contains(token))
    }

    @Test
    fun parsersTolerateMissingFields() {
        val http = FakeHttp { req ->
            val uri = req.uri.toString()
            when {
                uri.contains("/workers/scripts") -> ok(
                    """[{"id":"api","tag":"t1","modified_on":"2027-01-01"},""" +
                        """{"tag":"no-name-dropped"}]""",
                )
                uri.contains("/r2/buckets") -> ok(
                    """{"buckets":[{"name":"b1"},""" +
                        """{"creation_date":"2027-01-01"}]}""",
                )
                else -> ok("[]")
            }
        }
        val a = api(http)
        val workers = a.fetchWorkers(token, accountId)
        assertEquals(listOf("api"), workers.items.map { it.name })
        assertEquals("t1", workers.items.single().tag)
        val r2 = a.fetchR2Buckets(token, accountId)
        assertEquals(listOf("b1"), r2.items.map { it.name })
    }

    @Test
    fun r2CursorPagination() {
        val http = FakeHttp { req ->
            val uri = req.uri.toString()
            if (uri.contains("cursor=next1")) {
                ok("""{"buckets":[{"name":"b2"}]}""")
            } else {
                ResourcesHttpResponse(
                    200,
                    """{"success":true,"result":{"buckets":[{"name":"b1"},""" +
                        """{"name":"b1b"}]},"result_info":{"cursor":"next1"}}""",
                )
            }
        }
        val r2 = api(http).fetchR2Buckets(token, accountId)
        assertEquals(listOf("b1", "b1b", "b2"), r2.items.map { it.name })
        assertFalse(r2.truncated)
    }

    @Test
    fun redirectAndBadJsonAreSectionErrors() {
        val redirect = api(FakeHttp {
            ResourcesHttpResponse(302, "", mapOf("Location" to "https://evil.example"))
        }).fetchAccounts(token)
        assertEquals(ResourceSectionErrorKind.REDIRECT, redirect.error?.kind)

        val badJson = api(FakeHttp {
            ResourcesHttpResponse(200, "not json")
        }).fetchAccounts(token)
        assertEquals(ResourceSectionErrorKind.PARSE, badJson.error?.kind)
    }

    @Test
    fun quotaHasAggregatesAndExplicitNoInterface() {
        val http = FakeHttp { req ->
            val uri = req.uri.toString()
            when {
                uri.endsWith("/user") -> ok("""{"id":"u1","email":"e@x.com"}""")
                uri.contains("/accounts?") ->
                    ok("""[{"id":"$accountId","name":"Main"}]""")
                uri.contains("/zones?") ->
                    ok("""[{"id":"z1","name":"a.com"}]""")
                uri.contains("/dns_records") -> ok("[]")
                uri.contains("/workers/scripts") -> ok("""[{"id":"w1"}]""")
                uri.contains("/storage/kv/") -> ok("[]")
                uri.contains("/d1/database") -> ok(
                    """[{"uuid":"d1","name":"a","file_size":100},""" +
                        """{"uuid":"d2","name":"b","file_size":23}]""",
                )
                uri.contains("/r2/buckets") ->
                    ok("""{"buckets":[{"name":"assets"}]}""")
                else -> ok("[]")
            }
        }
        val snap = api(http).fetchAll(token, "local1", accountId)
        val byLabel = snap.quota.associateBy { it.label }
        assertEquals("1", byLabel["域名（Zone）数量"]?.value)
        assertEquals("123", byLabel["D1 file_size 合计（接口原值）"]?.value)
        // Official usage: explicit no-interface, never a number.
        val workersUsage = byLabel["Workers 请求量"]
        assertNull(workersUsage?.value)
        assertTrue(workersUsage!!.note.contains("未提供只-GET 接口"))
        assertNull(byLabel["KV 读写/存储用量"]?.value)
        assertNull(byLabel["D1 行读/行写用量"]?.value)
        assertNull(byLabel["R2 操作/存储用量"]?.value)
        assertTrue(snap.quota.all { it.source.isNotEmpty() })
    }

    @Test
    fun prefillMultiNeverAutoPicksFirst() {
        val accounts = listOf(
            ResourceAccountRef("acc1", "First"),
            ResourceAccountRef("acc2", "Second"),
        )
        val suggestion = suggestPrefillMulti(
            accounts, ResourceUser("u1", "me@example.com"),
        )
        assertEquals(2, suggestion.choices.size)
        assertNull(suggestion.selected)
        assertTrue(suggestion.requiresChoice)
        assertEquals("me@example.com", suggestion.emailSuggestion)
        assertEquals(
            listOf("acc1", "acc2"),
            suggestion.choices.map { it.account.id },
        )
        // Even a single account is a choice, not an auto-pick.
        val single = suggestPrefillMulti(accounts.take(1), null)
        assertNull(single.selected)
        assertEquals(1, single.choices.size)
    }

    @Test
    fun tokenStoreOptInAndGlobalKeyGuard() {
        val kv = InMemoryKvStore()
        val store = ResourcesStore(kv)
        // Default: no opt-in -> refuse, write nothing.
        try {
            store.saveToken(
                "local1", StoredCredentialKind.API_TOKEN, token,
                optIn = false,
            )
            fail("save without opt-in must throw")
        } catch (_: IllegalArgumentException) {
        }
        assertNull(kv.read(ResourcesStore.TOKENS_KEY))
        // Global Key: never saved, even with opt-in.
        try {
            store.saveToken(
                "local1", StoredCredentialKind.GLOBAL_KEY, token,
                optIn = true,
            )
            fail("global key save must throw")
        } catch (_: IllegalArgumentException) {
        }
        try {
            store.saveToken(
                "local1", StoredCredentialKind.API_TOKEN,
                "cfk_" + token, optIn = true,
            )
            fail("cfk_ global key save must throw")
        } catch (_: IllegalArgumentException) {
        }
        assertNull(kv.read(ResourcesStore.TOKENS_KEY))
        // Opt-in API token: round-trip + delete restores one-shot.
        store.saveToken(
            "local1", StoredCredentialKind.API_TOKEN, token, optIn = true,
        )
        assertEquals(token, store.loadToken("local1"))
        assertTrue(store.hasSavedToken("local1"))
        store.deleteToken("local1")
        assertNull(store.loadToken("local1"))
        assertNull(kv.read(ResourcesStore.TOKENS_KEY))
    }

    @Test
    fun snapshotStoreRoundTripAndStale() {
        val kv = InMemoryKvStore()
        val store = ResourcesStore(kv)
        val snap = ResourcesSnapshot(
            localAccountId = "local1",
            cloudflareAccountId = accountId,
            fetchedAtMillis = 1_000_000L,
            user = ResourceUser("u1", "me@example.com"),
        )
        store.saveSnapshot(snap)
        val loaded = store.loadSnapshot("local1")
        assertEquals(accountId, loaded?.cloudflareAccountId)
        assertEquals("me@example.com", loaded?.user?.email)
        assertEquals(1_000_000L, loaded?.fetchedAtMillis)
        assertFalse(snap.isStale(1_000_000L + 60_000L))
        assertTrue(
            snap.isStale(
                1_000_000L + ResourcesSnapshot.STALE_AFTER_MILLIS + 1,
            ),
        )
        store.deleteAllForAccount("local1")
        assertNull(store.loadSnapshot("local1"))
        assertNull(kv.read(ResourcesStore.RESOURCES_KEY))
    }
}
