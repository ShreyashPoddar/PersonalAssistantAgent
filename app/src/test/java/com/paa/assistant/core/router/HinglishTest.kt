package com.paa.assistant.core.router

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar

class HinglishTest {
    private val parser = LocalTaskParser()

    private fun cal(ts: Long?) = Calendar.getInstance().apply { timeInMillis = ts!! }
    private fun isTomorrow(ts: Long?) =
        cal(ts).get(Calendar.DAY_OF_YEAR) == Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1) }.get(Calendar.DAY_OF_YEAR)

    @Test fun `kal 5 baje call karna yaad dilana`() {
        val r = parser.parse("kal 5 baje senior ko call karna yaad dilana")
        assertEquals(LocalIntent.CREATE_TASK, r.intent)
        assertEquals("Call senior", r.taskTitle)
        assert(isTomorrow(r.timestamp))
        assertEquals(17, cal(r.timestamp).get(Calendar.HOUR_OF_DAY))
    }

    @Test fun `aaj raat 10 baje tak submit`() {
        val r = parser.parse("aaj raat 10 baje tak assignment submit karna hai, remind kar dena")
        assertEquals(LocalIntent.CREATE_TASK, r.intent)
        assertEquals("Submit assignment", r.taskTitle)
        assertEquals(22, cal(r.timestamp).get(Calendar.HOUR_OF_DAY))
    }

    @Test fun `subah sadhe 7 baje`() {
        val r = parser.parse("kal subah sadhe 7 baje gym jaana yaad dilana")
        assert(isTomorrow(r.timestamp))
        assertEquals(7, cal(r.timestamp).get(Calendar.HOUR_OF_DAY))
        assertEquals(30, cal(r.timestamp).get(Calendar.MINUTE))
    }

    @Test fun `thodi der mein`() {
        val r = parser.parse("thodi der mein mummy ko call karna yaad dila dena")
        assertEquals("Call mummy", r.taskTitle)
        val mins = (r.timestamp!! - System.currentTimeMillis()) / 60_000.0
        assert(mins in 19.0..21.0)
    }

    @Test fun `fractional durations become minutes`() {
        val t = HinglishNormalizer::translateTimes
        assertEquals("in 90 minutes", t("dedh ghante mein"))
        assertEquals("in 150 minutes", t("dhai ghante baad"))
        assertEquals("in 30 minutes", t("aadhe ghante mein"))
        assertEquals("in 330 minutes", t("sadhe 5 ghante mein"))
        assertEquals("in 75 minutes", t("sava 1 ghanta baad"))
        assertEquals("in 105 minutes", t("paune 2 ghante mein"))
        // clock fractions are unchanged
        assertEquals("at 5:30", t("sadhe 5 baje"))
        assertEquals("at 1:30", t("dedh baje"))
        // no number where one is needed: left alone, no crash
        assertEquals("sadhe ghante mein", t("sadhe ghante mein"))
    }

    @Test fun `number words before durations`() {
        val t = HinglishNormalizer::translateTimes
        assertEquals("in 2 hours", t("do ghante mein"))
        assertEquals("in 3 days", t("teen din baad"))
        assertEquals("in 15 minutes", t("pandrah minute mein"))
        assertEquals("in 1 hours", t("ek ghante mein"))
        assertEquals("in 2 weeks", t("do hafte baad"))
        assertEquals("in 210 minutes", t("sadhe teen ghante mein"))
        // 'do' as 'give' stays
        assertEquals("notes bhej do", t("notes bhej do"))
        assertEquals("kar do in 5 minutes", t("kar do 5 minute mein"))
    }

    @Test fun `dedh ghante mein reminder`() {
        val r = parser.parse("dedh ghante mein mummy ko call karna yaad dila dena")
        assertEquals("Call mummy", r.taskTitle)
        val mins = (r.timestamp!! - System.currentTimeMillis()) / 60_000.0
        assert(mins in 89.0..91.0) { "was $mins" }
    }

    @Test fun `plain durations and days`() {
        val t = HinglishNormalizer::translateTimes
        assertEquals("in 2 hours", t("2 ghante mein"))
        assertEquals("in 10 minutes", t("10 min baad"))
        assertEquals("tomorrow at 9 pm", t("kal raat 9 baje"))
        assertEquals("day after tomorrow", t("parso"))
        assertEquals("kalpana", t("kalpana"))   // 'kal' inside a word stays
    }

    @Test fun `day spelling variants`() {
        val t = HinglishNormalizer::translateTimes
        assertEquals("day after tomorrow", t("parson"))
        assertEquals("tomorrow evening", t("kal sham"))
        assertEquals("tomorrow afternoon", t("kal dopehar"))
        assertEquals("this evening", t("aaj sham"))
        assertEquals("monday", t("somwar"))
        assertEquals("friday", t("shukrawar"))
        assertEquals("wednesday", t("budhwar"))
        assertEquals("next saturday", t("agle shaniwar"))
        assertEquals("parsons", t("parsons"))   // inside a word stays
    }

    @Test fun `ho gaya marks done`() {
        val r = parser.parse("assignment ho gaya")
        assertEquals(LocalIntent.COMPLETE_TASK, r.intent)
        assertEquals("Assignment", r.taskTitle)
    }

    @Test fun `hata do deletes`() {
        val r = parser.parse("gym wala task hata do")
        assertEquals(LocalIntent.DELETE_TASK, r.intent)
    }

    @Test fun `kya kaam hai tonight`() {
        val r = parser.parse("aaj raat tak kya kaam hai")
        assertEquals(LocalIntent.LIST_TASKS, r.intent)
        assertEquals(23, cal(r.timestamp).get(Calendar.HOUR_OF_DAY))
    }

    @Test fun `kaise khatam karu`() {
        val r = parser.parse("aaj raat tak sab kaise khatam karu")
        assertEquals(LocalIntent.PLAN_TASKS, r.intent)
    }

    @Test fun `english still works`() {
        val r = parser.parse("remind me to call mom tomorrow at 5 pm")
        assertEquals("Call mom", r.taskTitle)
    }

    private fun daysFromNow(ts: Long?): Int {
        val today = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 12); set(Calendar.MINUTE, 0) }
        val d = cal(ts).apply { set(Calendar.HOUR_OF_DAY, 12); set(Calendar.MINUTE, 0) }
        return Math.round((d.timeInMillis - today.timeInMillis) / 86_400_000.0).toInt()
    }

    @Test fun `months ahead`() {
        val t = HinglishNormalizer::translateTimes
        assertEquals("in 2 months", t("2 mahine baad"))
        assertEquals("in 1 months", t("ek mahine mein"))
        assertEquals("in 3 months", t("teen mahine mein"))
        assertEquals("next month", t("agle mahine"))

        val r = parser.parse("agle mahine passport renew karna yaad dilana")
        val title = r.taskTitle!!.lowercase()
        assert("passport" in title && "month" !in title && "mahine" !in title) { title }
        val want = Calendar.getInstance().apply { add(Calendar.MONTH, 1) }
        assertEquals(want.get(Calendar.MONTH), cal(r.timestamp).get(Calendar.MONTH))

        val m = parser.parse("remind me to renew insurance in 2 months")
        assertEquals("Renew insurance", m.taskTitle)
        val want2 = Calendar.getInstance().apply { add(Calendar.MONTH, 2) }
        assertEquals(want2.get(Calendar.MONTH), cal(m.timestamp).get(Calendar.MONTH))
        assertEquals(9, cal(m.timestamp).get(Calendar.HOUR_OF_DAY))
    }

    @Test fun `days and weeks ahead`() {
        val t = HinglishNormalizer::translateTimes
        assertEquals("in 3 days", t("3 din mein"))
        assertEquals("in 2 weeks", t("2 hafte baad"))
        assertEquals("next week", t("agle hafte"))
        assertEquals("next friday", t("agle shukravar"))

        val r = parser.parse("3 din mein fees bharna yaad dilana")
        val title = r.taskTitle!!.lowercase()
        assert("fees" in title && "days" !in title && "din" !in title) { title }
        assertEquals(3, daysFromNow(r.timestamp))
        assertEquals(9, cal(r.timestamp).get(Calendar.HOUR_OF_DAY))

        val w = parser.parse("remind me to pay rent next week")
        assertEquals("Pay rent", w.taskTitle)
        assertEquals(7, daysFromNow(w.timestamp))

        val e = parser.parse("remind me to call dad in 2 days at 6 pm")
        assertEquals("Call dad", e.taskTitle)
        assertEquals(2, daysFromNow(e.timestamp))
        assertEquals(18, cal(e.timestamp).get(Calendar.HOUR_OF_DAY))
    }

    @Test fun `this weekend and is weekend`() {
        fun isWeekend(ts: Long?) = cal(ts).get(Calendar.DAY_OF_WEEK).let { it == Calendar.SATURDAY || it == Calendar.SUNDAY }
        assertEquals("this weekend", HinglishNormalizer.translateTimes("is weekend"))
        assertEquals("this weekend", HinglishNormalizer.translateTimes("weekend pe"))

        val r = parser.parse("remind me to clean my room this weekend")
        assertEquals("Clean my room", r.taskTitle)
        assert(isWeekend(r.timestamp))
        assert(r.timestamp!! > System.currentTimeMillis())
        assert(daysFromNow(r.timestamp) in 0..6)

        val h = parser.parse("weekend pe laundry karna yaad dilana")
        val title = h.taskTitle!!.lowercase()
        assert("laundry" in title && "weekend" !in title && " pe" !in title) { title }
        assert(isWeekend(h.timestamp))

        val e = parser.parse("remind me to call dad by the weekend at 6 pm")
        assertEquals("Call dad", e.taskTitle)
        assert(isWeekend(e.timestamp))
        assertEquals(18, cal(e.timestamp).get(Calendar.HOUR_OF_DAY))
    }
}
