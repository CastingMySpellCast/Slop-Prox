package dev.proxmark.pocket.docs

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DocsSearchTest {
    private val library by lazy {
        fixture("doc/a.md" to "# A\n\nThe blue\u00a0mountain is\nhigh.\n\n```\nblue\tmountain\n```\n")
    }

    @Test fun wordsAreFoundAcrossAnyWhitespace() {
        val spaced = library.search("blue mountain")
        assertEquals(2, spaced.size)
        for (query in listOf("blue\tmountain", "  blue \n mountain ", "blue\u00a0mountain")) {
            assertEquals(query, spaced, library.search(query))
        }
    }

    @Test fun aScanEndsWhenItIsNoLongerWanted() {
        var looked = 0
        assertThrows(CancellationException::class.java) {
            library.search("blue mountain") {
                looked++
                throw CancellationException()
            }
        }
        assertEquals(1, looked)
    }

    @Test fun queriesReplacedWhileTypingAreNeverScanned() = runBlocking {
        library.entries
        val typed = launch { library.find("blue") }
        typed.cancelAndJoin()
        assertTrue(typed.isCancelled)
        assertEquals(library.search("blue mountain"), library.find("blue mountain"))
    }
}
