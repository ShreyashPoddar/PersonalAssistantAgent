package com.paa.assistant.core.srm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StudentPortalMenuTest {
    @Test fun `onclick call gives label, page and id`() {
        val html = """<a href="#" onclick="openPage(9,'studentAttendanceDetails.jsp')"><i></i>&nbsp;Attendance   Details</a>"""
        val items = StudentPortal.menu(html)
        assertEquals(1, items.size)
        assertEquals("Attendance Details", items[0].label)
        assertEquals("studentAttendanceDetails.jsp", items[0].jsp)
        assertEquals("9", items[0].iden)
    }

    @Test fun `page before id is read too`() {
        val items = StudentPortal.menu("""<a onclick="go('examSchedule.jsp', 12)">Exam Schedule</a>""")
        assertEquals("examSchedule.jsp", items.single().jsp)
        assertEquals("12", items.single().iden)
    }

    @Test fun `plain links kept, login and logout skipped`() {
        val html = """<a href="results/gradeSheet.jsp?x=1">Grade Sheet</a>
            <a href="loginManager/youLogin.jsp">Login</a><a href="logout.jsp">Sign out</a><a href="/home">Home</a>"""
        val items = StudentPortal.menu(html)
        assertEquals(listOf("results/gradeSheet.jsp?x=1"), items.map { it.jsp })
        assertNull(items[0].iden)
    }

    @Test fun `same page listed twice is kept once`() {
        val html = """<a onclick="p(3,'hallTicket.jsp')">Hall Ticket</a><a onclick="p(3,'hallTicket.jsp')">Hall ticket (again)</a>"""
        val items = StudentPortal.menu(html)
        assertEquals(1, items.size)
        assertEquals("Hall Ticket", items[0].label)
    }

    @Test fun `no links gives nothing`() {
        assertTrue(StudentPortal.menu("<div>no menu</div>").isEmpty())
    }
}
