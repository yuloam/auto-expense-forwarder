package io.openbot.autoexpense.domain

enum class BatchProfile(val idleMs: Long, val maxMs: Long) {
    STANDARD(120_000L, 120_000L),
    LONG(90_000, 300_000),
    IMMEDIATE(0, 0);

    fun dueAt(firstAt: Long, lastAt: Long): Long = minOf(lastAt + idleMs, firstAt + maxMs)
}
