package com.estacionamiento.domain

import com.estacionamiento.domain.plate.PlateCandidates
import com.estacionamiento.domain.plate.PlateVotes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlateCandidatesTest {
    @Test
    fun extractsPlausiblePlatesAndIgnoresNoise() {
        val c = PlateCandidates.fromLines(listOf("CHILE", "AB-CD 12", "www.concesionario.cl", "2024"))
        assertTrue("ABCD12" in c)
        assertFalse("CHILE" in c) // sin dígitos
        assertFalse("2024" in c)  // sin letras
        assertTrue(c.all { it.length in 4..8 })
    }

    @Test
    fun joinsSplitTokens() {
        assertTrue("AB1234" in PlateCandidates.fromLines(listOf("AB12 34")))
    }

    @Test
    fun votesFavourStableReadings() {
        val v = PlateVotes()
        v.add(listOf("AB1234", "A81234"))
        v.add(listOf("AB1234"))
        v.add(listOf("AB1234", "XY9"))
        assertEquals("AB1234", v.ranking().first())
    }

    @Test
    fun leaderVotesCountsTheMostRepeatedReading() {
        val v = PlateVotes()
        assertEquals(0, v.leaderVotes())
        v.add(listOf("AB1234", "A81234"))
        v.add(listOf("AB1234"))
        assertEquals(2, v.leaderVotes())
        v.clear()
        assertEquals(0, v.leaderVotes())
    }
}
