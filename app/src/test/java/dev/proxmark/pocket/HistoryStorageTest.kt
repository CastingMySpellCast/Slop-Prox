package dev.proxmark.pocket

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** One unreadable stored report must not hide, or cost, the others (audit F05). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HistoryStorageTest {
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("history-test", Context.MODE_PRIVATE)

    @Before fun empty() { prefs.edit().clear().commit() }

    private fun report(n: Int) = Report(TestKind.LINK, "Reader $n", "$n ms average",
        listOf("Replies" to "1 of 1"), listOf(n), timestamp = n.toLong())

    /** Stores three reports, the middle one damaged by [damage], and returns that entry. */
    private fun mixed(damage: JSONObject.() -> Unit): JSONObject {
        History(prefs).save(listOf(report(3), report(2), report(1)))
        val array = JSONArray(prefs.getString("reports", null))
        val bad = array.getJSONObject(1).apply(damage)
        prefs.edit().putString("reports", array.toString()).commit()
        return JSONObject(bad.toString())
    }

    private fun stored(): List<Any> {
        val array = JSONArray(prefs.getString("reports", "[]"))
        return List(array.length()) { array.get(it) }
    }

    private fun assertStored(original: JSONObject) =
        assertEquals(1, stored().count { (it as? JSONObject)?.similar(original) == true })

    private fun JSONObject.similar(other: JSONObject): Boolean =
        keys().asSequence().toSet() == other.keys().asSequence().toSet() &&
            keys().asSequence().all { get(it).toString() == other.get(it).toString() }

    @Test fun pingBarsCoverNoneOneAndSeveralSamples() {
        assertTrue(pingBars(emptyList()).isEmpty())
        assertEquals(listOf(1f), pingBars(listOf(7)))
        assertEquals(listOf(0f), pingBars(listOf(0)))
        assertEquals(listOf(.5f, 1f, .25f), pingBars(listOf(2, 4, 1)))
    }

    @Test fun theClearWarningCountsReportsAndSaysWhatIsKept() {
        assertEquals("This permanently removes 1 diagnostic report.", clearHistoryWarning(1, 0))
        assertEquals("This permanently removes 2 diagnostic reports. 1 stored entry that can’t be read is kept.",
            clearHistoryWarning(2, 1))
        assertTrue(clearHistoryWarning(3, 2).endsWith(" 2 stored entries that can’t be read are kept."))
    }

    @Test fun anUnknownKindHidesOnlyItself() {
        mixed { put("kind", "FROM_THE_FUTURE") }
        assertEquals(listOf(report(3), report(1)), History(prefs).load())
    }

    @Test fun aMissingTimeHidesOnlyItself() {
        mixed { remove("time") }
        assertEquals(listOf(report(3), report(1)), History(prefs).load())
    }

    @Test fun theNextSaveKeepsBothOldReportsAndTheUnreadableOriginal() {
        for (damage in listOf<JSONObject.() -> Unit>(
            { put("kind", "FROM_THE_FUTURE") }, { remove("time") }, { put("samples", "none") })) {
            prefs.edit().clear().commit()
            val original = mixed(damage)
            val history = History(prefs)
            history.save(listOf(report(4)) + history.load())
            assertEquals(listOf(report(4), report(3), report(1)), History(prefs).load())
            assertStored(original)
        }
    }

    @Test fun entriesThatAreNotObjectsSurvive() {
        prefs.edit().putString("reports", """["text",null,7,[1]]""").commit()
        val history = History(prefs)
        assertTrue(history.load().isEmpty())
        history.save(listOf(report(1)))
        assertEquals(listOf(report(1)), history.load())
        assertEquals(listOf("text", "null", "7", "[1]"), stored().drop(1).map { it.toString() })
    }

    @Test fun clearTheLimitAndDemoFilteringKeepUnreadableOriginals() {
        val original = mixed { put("kind", "FROM_THE_FUTURE") }
        val history = History(prefs)
        history.save(List(History.LIMIT + 5) { report(it) })
        assertEquals(History.LIMIT, history.load().size)
        assertStored(original)
        history.save(listOf(report(9).copy(demo = true)))
        assertTrue(history.load().isEmpty())
        assertStored(original)
        history.save(emptyList())
        assertStored(original)
        assertEquals(1, history.unreadableCount())
    }

    @Test fun aValueThatIsNotAListIsSetAsideBeforeItIsReplaced() {
        for ((index, raw) in listOf("""[{"kind":"LINK",""", "not json").withIndex()) {
            prefs.edit().putString("reports", raw).commit()
            val history = History(prefs)
            assertTrue(history.load().isEmpty())
            history.save(listOf(report(1)))
            history.save(emptyList())
            assertEquals(raw, prefs.getString("reports_recovery_$index", null))
        }
    }

    @Test fun aValueOfTheWrongTypeIsSetAsideToo() {
        prefs.edit().putInt("reports", 12).commit()
        val history = History(prefs)
        assertTrue(history.load().isEmpty())
        history.save(listOf(report(1)))
        assertEquals("12", prefs.getString("reports_recovery_0", null))
        assertEquals(listOf(report(1)), history.load())
    }

    @Test fun anEntryThatCannotBeWrittenBackDoesNotEraseTheStore() {
        val raw = """[{"kind":"LINK","huge":1e999}]"""
        prefs.edit().putString("reports", raw).commit()
        val history = History(prefs)
        history.save(listOf(report(1)))
        assertEquals(listOf(report(1)), history.load())
        assertEquals(raw, prefs.getString("reports_recovery_0", null))
    }
}
