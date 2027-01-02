package io.github.cfmulti.cf_multi.importing

import io.github.cfmulti.cf_multi.core.QuotaLimits
import io.github.cfmulti.cf_multi.core.QuotaMetric
import io.github.cfmulti.cf_multi.core.QuotaSummary
import io.github.cfmulti.cf_multi.core.QuotaSummaryLogic

/**
 * Build the account-list [QuotaSummary] from cached [AccountUsage]
 * (GraphqlUsage sections). Pure: no I/O, no clock — the summary
 * carries the usage's own fetch timestamp so the UI can show its
 * age honestly.
 *
 * Window rule: operation metrics (Workers/KV/D1) come from the
 * TODAY section only, because the reference limits are daily —
 * 近7天/近30天 totals against a daily limit would be a false
 * comparison. R2 storage is a latest snapshot (window = null)
 * against the storage reference. A section that is missing or
 * errored contributes nothing (absent, never zero-filled), with
 * one exception: a KV action with no line in a *successful*
 * section recorded zero of that action, which is a real 0 (same
 * rule as the resources page). Negative values are corrupt data
 * and are treated as absent. Returns null when no metric at all
 * could be built.
 */
fun buildQuotaSummary(usage: AccountUsage?): QuotaSummary? {
    if (usage == null) return null

    /** First section with this key+window, only if it succeeded. */
    fun section(key: String, window: UsageWindow?): UsageSection? =
        usage.sections
            .firstOrNull { it.key == key && it.window == window }
            ?.takeIf { it.error == null }

    // Workers headline: the 请求 line, never 错误/子请求 (子请求
    // contains 请求, so the exclusions are load-bearing).
    val workers = section("workers", UsageWindow.TODAY)
        ?.lines
        ?.firstOrNull { line ->
            line.label.contains("请求") &&
                !line.label.contains("错误") &&
                !line.label.contains("子请求")
        }
        ?.value
        ?.let { used ->
            QuotaSummaryLogic.metric(
                "Workers", used, QuotaLimits.WORKERS_DAILY,
            )
        }

    val dots = listOfNotNull(
        kvActionMetric(section("kv_ops", UsageWindow.TODAY), "read")
            ?.let { used ->
                QuotaSummaryLogic.metric(
                    "KV 读", used, QuotaLimits.KV_READ_DAILY,
                )
            },
        kvActionMetric(section("kv_ops", UsageWindow.TODAY), "write")
            ?.let { used ->
                QuotaSummaryLogic.metric(
                    "KV 写", used, QuotaLimits.KV_WRITE_DAILY,
                )
            },
        d1Metric(section("d1_rows", UsageWindow.TODAY), "rowsRead")
            ?.let { used ->
                QuotaSummaryLogic.metric(
                    "D1 行读", used, QuotaLimits.D1_ROWS_READ_DAILY,
                )
            },
        d1Metric(section("d1_rows", UsageWindow.TODAY), "rowsWritten")
            ?.let { used ->
                QuotaSummaryLogic.metric(
                    "D1 行写", used, QuotaLimits.D1_ROWS_WRITTEN_DAILY,
                )
            },
        r2StorageMetric(section("r2_storage", null)),
    )

    return QuotaSummaryLogic.summarize(usage.fetchedAtMillis, workers, dots)
}

/**
 * KV action value: the line label is the raw actionType, matched
 * exactly (case-insensitive) so e.g. a hypothetical "readRequests"
 * line never counts as "read". Absent line in a successful section
 * = real 0; a present line with a null value is unknown = absent.
 * Null section (missing/errored) = absent.
 */
private fun kvActionMetric(section: UsageSection?, action: String): Long? {
    if (section == null) return null
    val line = section.lines.firstOrNull {
        it.label.trim().equals(action, ignoreCase = true)
    } ?: return 0L
    return line.value?.takeIf { it >= 0L }
}

/** D1 line by field-name hint ("行读 rowsRead"); absent = absent. */
private fun d1Metric(section: UsageSection?, field: String): Long? =
    section?.lines
        ?.firstOrNull { it.label.contains(field, ignoreCase = true) }
        ?.value
        ?.takeIf { it >= 0L }

/**
 * R2 storage = payloadSize + metadataSize (bytes). Payload is
 * required; metadata absent/null counts as 0 (resources-page
 * rule). Any negative component makes the metric absent.
 */
private fun r2StorageMetric(section: UsageSection?): QuotaMetric? {
    if (section == null) return null
    fun lineValue(field: String): Long? = section.lines
        .firstOrNull { it.label.contains(field, ignoreCase = true) }
        ?.value
    val payload = lineValue("payloadSize")?.takeIf { it >= 0L }
        ?: return null
    val metadata = lineValue("metadataSize") ?: 0L
    if (metadata < 0L) return null
    return QuotaSummaryLogic.metric(
        "R2 存储", payload + metadata,
        QuotaLimits.R2_STORAGE_BYTES, bytes = true,
    )
}
