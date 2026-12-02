package com.glory.ev6lock

import java.util.Calendar

/**
 * 시간 설정: 자동 동작을 쉴 시간('쉬는 시간') 또는 이 시간에만 동작할 시간('동작 시간')을 여러 개 등록.
 *  - 쉬는 시간이 지금에 걸리면 → 동작 안 함 (쉬는 시간이 항상 우선)
 *  - 동작 시간이 하나라도 있으면 → 그 시간 안에서만 동작 (대상별로 따로 계산)
 *  저장 형식: "A|시작분|끝분|요일비트|대상비트;O|..."  (A=쉬는 시간, O=동작 시간 / 요일비트 월=1…일=64 / 대상 열기=1 잠금=2)
 *  시작=끝이면 하루 종일, 시작>끝이면 자정을 넘김(예: 22:00~06:00)
 */
object Schedule {
    const val OPEN = 1
    const val LOCK = 2
    const val ALL_DAYS = 127

    data class Rule(val avoid: Boolean, val start: Int, val end: Int, val days: Int, val targets: Int)

    fun parse(s: String): List<Rule> = s.split(";").mapNotNull { r ->
        val f = r.split("|")
        if (f.size < 5) null else try { Rule(f[0] == "A", f[1].toInt(), f[2].toInt(), f[3].toInt(), f[4].toInt()) } catch (_: Exception) { null }
    }

    fun encode(l: List<Rule>) = l.joinToString(";") { "${if (it.avoid) "A" else "O"}|${it.start}|${it.end}|${it.days}|${it.targets}" }

    fun hhmm(m: Int) = "%02d:%02d".format(m / 60, m % 60)

    private val DAY_NAMES = listOf("월", "화", "수", "목", "금", "토", "일")
    fun daysText(mask: Int) = when (mask and ALL_DAYS) {
        ALL_DAYS -> "매일"
        31 -> "평일"
        96 -> "주말"
        else -> DAY_NAMES.filterIndexed { i, _ -> mask and (1 shl i) != 0 }.joinToString("")
    }
    fun targetText(t: Int) = listOfNotNull(if (t and OPEN != 0) "열기" else null, if (t and LOCK != 0) "잠금" else null).joinToString("·")

    fun describe(r: Rule): String {
        val time = if (r.start == r.end) "하루 종일" else "${hhmm(r.start)}~${hhmm(r.end)}"
        return "${if (r.avoid) "쉬는 시간" else "이 시간에만 동작"} · $time · ${daysText(r.days)} · ${targetText(r.targets)}"
    }

    private fun active(r: Rule, cal: Calendar): Boolean {
        val min = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val dow = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7      // 월=0 … 일=6
        fun on(d: Int) = r.days and (1 shl d) != 0
        return when {
            r.start == r.end -> on(dow)
            r.start < r.end -> on(dow) && min >= r.start && min < r.end
            else -> (on(dow) && min >= r.start) || (on((dow + 6) % 7) && min < r.end)   // 자정 넘김
        }
    }

    /** 지금 이 동작(OPEN/LOCK)을 하면 안 되는 시간이면 true */
    fun blocked(p: Prefs, target: Int, cal: Calendar = Calendar.getInstance()): Boolean {
        val rules = parse(p.schedules).filter { it.targets and target != 0 }
        if (rules.isEmpty()) return false
        if (rules.any { it.avoid && active(it, cal) }) return true
        val only = rules.filter { !it.avoid }
        return only.isNotEmpty() && only.none { active(it, cal) }
    }
}
