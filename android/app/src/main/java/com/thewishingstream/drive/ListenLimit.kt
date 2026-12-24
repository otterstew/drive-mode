package com.thewishingstream.drive

// When listening for the name has gone on long enough (1.44, Stewart 24 Dec
// 2026: he left it on "always" for a day by mistake). Everything loud enough
// to be speech is sent off to be written out, his or not, so a forgotten phone
// next to a podcast costs money all day. Two limits, both in Settings:
//   quiet  minutes since he last talked to it. Only things it answered, a tap
//          or dictation count, so overheard talk doesn't keep it going.
//   total  minutes since he started it, or last tapped it.
// Plain arithmetic with no Android in it, so it can be tested on its own.
object ListenLimit {
    const val QUIET_MINS = 20L
    const val TOTAL_MINS = 60L
    // The total never cuts him off mid-conversation, but can't be put off for ever.
    private const val GRACE_MINS = 10L

    // "quiet" or "total" once that limit is reached, else null.
    fun reached(now: Long, startedAt: Long, talkedAt: Long, quietMins: Long, totalMins: Long, midTalk: Boolean): String? = when {
        now - talkedAt >= quietMins * 60_000 -> "quiet"
        now - startedAt >= (totalMins + if (midTalk) GRACE_MINS else 0) * 60_000 -> "total"
        else -> null
    }
}
