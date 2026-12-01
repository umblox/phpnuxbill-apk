package com.phpnuxbill.mobile.core.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import java.text.SimpleDateFormat
import java.util.Locale

enum class ValidityTone {
    NORMAL,
    WARNING,
    CRITICAL
}

data class ServiceValidityUi(
    val progress: Float,
    val remainingLabel: String,
    val tone: ValidityTone,
    val remainingMs: Long,
    val totalDurationMs: Long
)

@Composable
fun ValidityTone.toIndicatorColor(): Color = when (this) {
    ValidityTone.NORMAL -> MaterialTheme.colorScheme.primary
    ValidityTone.WARNING -> Color(0xFFD97706)
    ValidityTone.CRITICAL -> MaterialTheme.colorScheme.error
}

/**
 * Menghitung progress bar proporsional terhadap durasi asli paket (Harian/Jam/Mingguan/Bulanan)
 * serta label sisa waktu adaptif (menit -> jam+menit -> hari+jam -> hari).
 */
fun computeServiceValidity(
    rechargedOn: String,
    rechargedTime: String = "",
    expiration: String,
    expirationTime: String = "",
    validityText: String = "",
    planName: String = "",
    isOn: Boolean,
    isEn: Boolean,
    nowMs: Long = System.currentTimeMillis()
): ServiceValidityUi {
    val expiredLabel = if (isEn) "Expired" else "Kedaluwarsa"

    if (!isOn) {
        return ServiceValidityUi(
            progress = 0.04f,
            remainingLabel = expiredLabel,
            tone = ValidityTone.CRITICAL,
            remainingMs = 0L,
            totalDurationMs = 0L
        )
    }

    val expMs = parseDateTimeMs(expiration, expirationTime, defaultTime = "23:59:59")
        ?: return ServiceValidityUi(
            progress = 1f,
            remainingLabel = "",
            tone = ValidityTone.NORMAL,
            remainingMs = 0L,
            totalDurationMs = 0L
        )

    val remainingMs = expMs - nowMs
    if (remainingMs <= 0L) {
        return ServiceValidityUi(
            progress = 0.04f,
            remainingLabel = expiredLabel,
            tone = ValidityTone.CRITICAL,
            remainingMs = 0L,
            totalDurationMs = 0L
        )
    }

    val parsedValidityMs = parseValidityDurationMs(validityText)
        ?: inferDurationFromPlanNameMs(planName)

    val hasExplicitRechargedTime = rechargedTime.trim().length >= 5
    val startMs = parseDateTimeMs(
        dateStr = rechargedOn,
        timeStr = if (hasExplicitRechargedTime) rechargedTime else expirationTime,
        defaultTime = "00:00:00"
    )
    val spanMs = if (startMs != null && expMs > startMs) (expMs - startMs) else null

    val totalDurationMs: Long = when {
        // 1. Jika recharged_time tersedia (mis. Admin ServicesScreen), selisih exact exp - start paling akurat
        hasExplicitRechargedTime && spanMs != null && spanMs > 0L -> spanMs
        // 2. Jika recharged_time kosong (mis. CustomerPackageItem) tapi validity paket tersedia
        parsedValidityMs != null && parsedValidityMs > 0L -> {
            if (remainingMs <= parsedValidityMs) {
                parsedValidityMs
            } else {
                maxOf(spanMs ?: remainingMs, remainingMs)
            }
        }
        // 3. Fallback ke selisih tanggal rechargedOn -> expiration
        spanMs != null && spanMs > 0L -> spanMs
        // 4. Fallback terakhir bila semua metadata durasi kosong
        remainingMs <= DAY_MS -> DAY_MS
        remainingMs <= 7L * DAY_MS -> 7L * DAY_MS
        else -> maxOf(30L * DAY_MS, remainingMs)
    }

    val rawRatio = (remainingMs.toDouble() / totalDurationMs.coerceAtLeast(1L).toDouble()).toFloat()
    val progress = rawRatio.coerceIn(0.05f, 1f)
    val tone = when {
        rawRatio <= 0.10f -> ValidityTone.CRITICAL
        rawRatio <= 0.25f -> ValidityTone.WARNING
        else -> ValidityTone.NORMAL
    }

    val label = formatAdaptiveRemaining(remainingMs = remainingMs, isEn = isEn)

    return ServiceValidityUi(
        progress = progress,
        remainingLabel = label,
        tone = tone,
        remainingMs = remainingMs,
        totalDurationMs = totalDurationMs
    )
}

private fun formatAdaptiveRemaining(remainingMs: Long, isEn: Boolean): String {
    if (remainingMs <= 0L) return if (isEn) "Expired" else "Kedaluwarsa"
    if (remainingMs < MINUTE_MS) return if (isEn) "< 1 min left" else "< 1 Menit"

    // < 1 jam -> tampilkan menit
    if (remainingMs < HOUR_MS) {
        val mins = (remainingMs / MINUTE_MS).coerceAtLeast(1L)
        return if (isEn) "${mins}m left" else "Sisa $mins Menit"
    }

    // 1 jam s/d < 24 jam (paket harian / jam-jaman / hari terakhir) -> tampilkan jam & menit
    if (remainingMs < DAY_MS) {
        val hours = remainingMs / HOUR_MS
        val mins = (remainingMs % HOUR_MS) / MINUTE_MS
        return when {
            mins > 0L && isEn -> "${hours}h ${mins}m left"
            mins > 0L -> "Sisa $hours Jam $mins Menit"
            isEn -> "${hours}h left"
            else -> "Sisa $hours Jam"
        }
    }

    // 1 hari s/d < 7 hari -> tampilkan hari & jam agar presisi untuk paket mingguan/multi-hari
    if (remainingMs < 7L * DAY_MS) {
        val days = remainingMs / DAY_MS
        val hours = (remainingMs % DAY_MS) / HOUR_MS
        return when {
            hours > 0L && isEn -> "${days}d ${hours}h left"
            hours > 0L -> "Sisa $days Hari $hours Jam"
            isEn -> "${days}d left"
            else -> "Sisa $days Hari"
        }
    }

    // >= 7 hari -> tampilkan total sisa hari
    val days = remainingMs / DAY_MS
    return if (isEn) "${days}d left" else "Sisa $days Hari"
}

private fun parseDateTimeMs(dateStr: String, timeStr: String, defaultTime: String): Long? {
    val cleanDate = dateStr.trim().take(10)
    if (cleanDate.length < 10) return null
    val normalizedTime = normalizeTimeString(timeStr).ifBlank { defaultTime }
    return runCatching {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            isLenient = false
        }.parse("$cleanDate $normalizedTime")?.time
    }.getOrNull()
}

private fun normalizeTimeString(raw: String): String {
    val t = raw.trim()
    if (t.isBlank()) return ""
    val parts = t.split(":")
    return when {
        parts.size >= 3 -> "${parts[0].padStart(2, '0')}:${parts[1].padStart(2, '0')}:${parts[2].take(2).padStart(2, '0')}"
        parts.size == 2 -> "${parts[0].padStart(2, '0')}:${parts[1].take(2).padStart(2, '0')}:00"
        else -> ""
    }
}

private fun parseValidityDurationMs(rawValidity: String): Long? {
    val clean = rawValidity.trim()
    if (clean.isBlank()) return null
    val match = Regex("(\\d+)\\s*([A-Za-z]+)").find(clean) ?: return null
    val amount = match.groupValues[1].toLongOrNull()?.takeIf { it > 0L } ?: return null
    val unit = match.groupValues[2].lowercase(Locale.US)
    return when {
        unit.startsWith("min") || unit.startsWith("menit") -> amount * MINUTE_MS
        unit.startsWith("hr") || unit.startsWith("hour") || unit.startsWith("jam") -> amount * HOUR_MS
        unit.startsWith("day") || unit.startsWith("hari") -> amount * DAY_MS
        unit.startsWith("week") || unit.startsWith("minggu") -> amount * 7L * DAY_MS
        unit.startsWith("mon") || unit.startsWith("bulan") || unit.startsWith("period") -> amount * 30L * DAY_MS
        unit.startsWith("year") || unit.startsWith("tahun") -> amount * 365L * DAY_MS
        else -> null
    }
}

private fun inferDurationFromPlanNameMs(planName: String): Long? {
    val lower = planName.trim().lowercase(Locale.US)
    if (lower.isBlank()) return null
    return when {
        lower.contains("harian") || lower.contains("daily") -> DAY_MS
        lower.contains("mingguan") || lower.contains("weekly") -> 7L * DAY_MS
        lower.contains("bulanan") || lower.contains("monthly") -> 30L * DAY_MS
        lower.contains("tahunan") || lower.contains("yearly") -> 365L * DAY_MS
        else -> null
    }
}

private const val MINUTE_MS = 60_000L
private const val HOUR_MS = 3_600_000L
private const val DAY_MS = 86_400_000L
