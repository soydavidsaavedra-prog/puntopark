package com.estacionamiento.domain

import com.estacionamiento.core.Money
import com.estacionamiento.domain.code.PublicCode
import com.estacionamiento.domain.code.QrPayload
import com.estacionamiento.domain.code.ScannedCode
import com.estacionamiento.domain.model.AmountRounding
import com.estacionamiento.domain.model.GraceMode
import com.estacionamiento.domain.model.TariffMode
import com.estacionamiento.domain.plate.Plate
import com.estacionamiento.domain.tariff.TariffParams
import com.estacionamiento.domain.tariff.TariffSnapshotCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class DomainBasicsTest {

    @Test
    fun generatedCodesAreValidAndDistinct() {
        val rnd = Random(42)
        val codes = (1..20_000).map { PublicCode.generate(rnd) }
        codes.forEach { assertTrue(it, PublicCode.isValid(it)) }
        // 32^7 combinaciones: en 20 000 códigos no se espera ninguna colisión.
        // La unicidad real la garantiza el índice único de Room.
        assertEquals(codes.size, codes.toSet().size)
    }

    @Test
    fun checkCharDetectsEverySingleCharacterError() {
        val code = PublicCode.generate(Random(7))
        for (i in code.indices) {
            for (c in PublicCode.ALPHABET) {
                if (c == code[i]) continue
                val altered = code.substring(0, i) + c + code.substring(i + 1)
                assertFalse("Error no detectado: $altered", PublicCode.isValid(altered))
            }
        }
    }

    @Test
    fun checkCharDetectsAdjacentTranspositions() {
        val rnd = Random(3)
        repeat(500) {
            val code = PublicCode.generate(rnd)
            for (i in 0 until code.length - 1) {
                if (code[i] == code[i + 1]) continue
                // Limitación conocida de Luhn mod N: no detecta el intercambio A<->9
                // (primer y último símbolo del alfabeto).
                if (setOf(code[i], code[i + 1]) == setOf('A', '9')) continue
                val swapped = code.toCharArray().also { a -> val t = a[i]; a[i] = a[i + 1]; a[i + 1] = t }.concatToString()
                assertFalse("Transposición no detectada: $code -> $swapped", PublicCode.isValid(swapped))
            }
        }
    }

    @Test
    fun qrPayloadRoundTripAndManualEntry() {
        val code = PublicCode.generate(Random(1))
        assertEquals(ScannedCode.Stay(code), QrPayload.parse(QrPayload.forStay(code)))
        assertEquals(ScannedCode.Special(code), QrPayload.parse(QrPayload.forSpecial(code)))
        assertEquals(ScannedCode.Stay(code), QrPayload.parse(PublicCode.display(code).lowercase()))
        assertTrue(QrPayload.parse("https://example.com") is ScannedCode.Unknown)
        assertTrue(QrPayload.parse("MPT-II-DEMO|ID=ABCD2345") is ScannedCode.Unknown)
        val bad = code.dropLast(1) + PublicCode.ALPHABET.first { it != code.last() }
        assertTrue(QrPayload.parse(bad) is ScannedCode.Invalid)
    }

    @Test
    fun qrPayloadContainsNoPlate() {
        val payload = QrPayload.forStay(PublicCode.generate(Random(9)))
        assertTrue(payload.length <= 13)
    }

    @Test
    fun plateNormalization() {
        assertEquals("ABCD12", Plate.normalize(" ab-cd·12 "))
        assertEquals("NANDU1", Plate.normalize("ñandú 1"))
        assertNotNull(Plate.validate("A"))
        assertNull(Plate.validate("AB12"))
        assertNotNull(Plate.validate("ABCDEFGHIJK"))
    }

    @Test
    fun tariffSnapshotRoundTrip() {
        val p = TariffParams(
            tariffId = 3, version = 2, name = "Hora; con = símbolos & ñ",
            mode = TariffMode.PER_BLOCK, unitPrice = Money(1200), unitMinutes = 60, fractionMinutes = 15,
            graceMinutes = 10, graceMode = GraceMode.FREE_WITHIN_THEN_FULL,
            maxAmount = Money(9000), maxWindowMinutes = 1440, roundingStep = 10, rounding = AmountRounding.UP,
        )
        assertNull(p.validationError())
        assertEquals(p, TariffSnapshotCodec.decode(TariffSnapshotCodec.encode(p)))
        val noMax = p.copy(maxAmount = null, maxWindowMinutes = null)
        assertEquals(noMax, TariffSnapshotCodec.decode(TariffSnapshotCodec.encode(noMax)))
    }

    @Test
    fun tariffValidation() {
        val base = TariffParams(
            1, 1, "X", TariffMode.PER_BLOCK, Money(100), 60, 15, 0, GraceMode.ALWAYS_DEDUCTED,
            null, null, 1, AmountRounding.UP,
        )
        assertNotNull(base.copy(fractionMinutes = 25).validationError())
        assertNotNull(base.copy(fractionMinutes = 90).validationError())
        assertNotNull(base.copy(mode = TariffMode.PER_MINUTE).validationError())
        assertNull(base.copy(mode = TariffMode.PER_MINUTE, unitMinutes = 1, fractionMinutes = 1).validationError())
        assertNotNull(base.copy(maxWindowMinutes = 1440).validationError())
        assertNotNull(base.copy(roundingStep = 0).validationError())
    }
}
