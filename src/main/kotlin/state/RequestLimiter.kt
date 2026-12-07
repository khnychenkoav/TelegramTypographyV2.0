package com.azarin.typography.state

import com.azarin.typography.desktop.LocalDatabase
import com.azarin.typography.desktop.exec
import java.time.Clock
import java.time.LocalDate

internal enum class LimitType(val maximum: Int) {
    COMPLEX_LLM_REQUEST(10), IMAGE_GENERATION(2)
}

internal class RequestLimiter(private val db: LocalDatabase, private val scope: String,
                              private val clock: Clock = Clock.systemDefaultZone(),
                              private val expertMaximum: Int = LimitType.COMPLEX_LLM_REQUEST.maximum,
                              private val imageMaximum: Int = LimitType.IMAGE_GENERATION.maximum) {
    private var lastCleanup: LocalDate? = null

    @Synchronized
    fun isAllowed(userId: Long, type: LimitType): Boolean {
        val today = LocalDate.now(clock)
        val maximum = when (type) {
            LimitType.COMPLEX_LLM_REQUEST -> expertMaximum
            LimitType.IMAGE_GENERATION -> imageMaximum
        }
        if (maximum == 0) return false
        val changed = db.transaction {
            if (lastCleanup != today) exec("DELETE FROM limits WHERE day < ?", today.toString())
            exec("""INSERT INTO limits VALUES (?,?,?,?,1)
                ON CONFLICT(scope,chat,category,day) DO UPDATE SET count=count+1 WHERE count < ?""",
                scope, userId, type.name, today.toString(), maximum)
        }
        lastCleanup = today
        return changed == 1
    }

    fun reset(userId: Long) = db.transaction {
        exec("DELETE FROM limits WHERE scope=? AND chat=? AND day=?", scope, userId, LocalDate.now(clock).toString())
    }
}
