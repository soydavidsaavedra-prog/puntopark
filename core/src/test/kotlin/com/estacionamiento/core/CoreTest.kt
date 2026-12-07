package com.estacionamiento.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreTest {

    private val noDecimals = CurrencySpec("CLP", 0)
    private val twoDecimals = CurrencySpec("USD", 2)

    @Test
    fun parseWithoutDecimals() {
        assertEquals(Money(1200), noDecimals.parse("1200"))
        assertNull(noDecimals.parse("12,5"))
        assertNull(noDecimals.parse("-5"))
        assertNull(noDecimals.parse("abc"))
        assertNull(noDecimals.parse(""))
    }

    @Test
    fun parseWithDecimals() {
        assertEquals(Money(1250), twoDecimals.parse("12,50"))
        assertEquals(Money(1250), twoDecimals.parse("12.5"))
        assertEquals(Money(1200), twoDecimals.parse("12"))
        assertNull(twoDecimals.parse("12.505"))
    }

    @Test
    fun formatGroupsThousands() {
        assertEquals("CLP 1.234.567", noDecimals.format(Money(1_234_567)))
        assertEquals("CLP 0", noDecimals.format(Money.ZERO))
        assertEquals("USD 12,05", twoDecimals.format(Money(1205)))
        assertEquals("USD -0,50", twoDecimals.format(Money(-50)))
    }

    @Test
    fun inputRoundTrip() {
        assertEquals("1200", noDecimals.toInput(1200))
        assertEquals("12,50", twoDecimals.toInput(1250))
        listOf(0L, 5L, 1250L, 99_999L).forEach { assertEquals(Money(it), twoDecimals.parse(twoDecimals.toInput(it))) }
    }

    @Test(expected = ArithmeticException::class)
    fun moneyOverflowIsDetected() {
        Money(Long.MAX_VALUE) + Money(1)
    }

    @Test
    fun asciiTransliteration() {
        assertEquals("Ano nino, accion! Que?", AsciiText.transliterate("Año niño, acción! ¿Qué?"))
        assertEquals("Pinguino Nandu", AsciiText.transliterate("Pingüino Ñandú"))
        assertEquals("Precio 10 EUR", AsciiText.transliterate("Precio 10 €"))
        assertTrue(AsciiText.bytes("Señal 漢字").all { it == 0x0A.toByte() || it in 0x20..0x7E })
    }
}
