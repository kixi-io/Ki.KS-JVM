package io.kixi.ks.interp

import io.kixi.ks.KSRuntime
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import java.math.BigInteger

/** Ints and Longs keep every digit, however large, until a result no longer fits a Long. */
class WholeNumberTest : FunSpec({

    fun eval(source: String): Any? = Interpreter(KSRuntime(hostLang = false)).execute(source)

    listOf<Pair<String, Any>>(
        "9007199254740993L + 0L" to 9007199254740993L,
        "9007199254740993L - 1" to 9007199254740992L,
        "9007199254740993L * 1L" to 9007199254740993L,
        "3037000499L * 3037000499L" to 9223372030926249001L,
        "9007199254740993L % 10L" to 3L,
        "3L ** 39" to 4052555153018976267L,
        "9223372036854775806L + 1L" to Long.MAX_VALUE,
        "(-2) ** 63" to Long.MIN_VALUE,
        // the types stay as they were
        "2 + 3" to 5, "2 * 3L" to 6L, "7 % 4" to 3, "-7L % 3" to -1L, "2 ** 10" to 1024, "2L ** 10" to 1024L,
        "0 ** 0" to 1, "2 ** -1" to 0.5, "2 + 0.5" to 2.5,
        "2147483647 + 1" to 2147483648L, "2 ** 31" to 2147483648L, "65536 * 65536" to 4294967296L,
        // past the largest Long: a Double
        "9223372036854775807L + 1L" to 9.223372036854775807E18, "3L ** 41" to Math.pow(3.0, 41.0), "2 ** 63" to Math.pow(2.0, 63.0),
    ).forEach { (source, result) -> test(source.replace("*", "×")) { eval(source) shouldBe result } }

    test("comparison tells neighbors apart") {
        eval("9007199254740993L == 9007199254740992L") shouldBe false
        eval("9007199254740993L != 9007199254740992L") shouldBe true
        eval("9007199254740993L > 9007199254740992L") shouldBe true
        eval("9007199254740992L < 9007199254740993L") shouldBe true
        eval("5 == 5L") shouldBe true
        eval("5L == 5.0") shouldBe true
    }

    test("% 0 is still NaN") { (eval("7 % 0") as Double).isNaN() shouldBe true }

    test("+= and ++") {
        eval("var x = 9007199254740993L\nx += 2\nx++\nx") shouldBe 9007199254740996L
    }

    test("agrees with BigInteger") {
        val ops = InterpreterOps(Interpreter())
        fun check(exact: BigInteger, got: Any) =
            if (exact.bitLength() < 64) got shouldBe exact.toLong() else (got is Double) shouldBe true
        checkAll(2000, Arb.long(), Arb.long()) { a, b ->
            for (shift in listOf(0, 20, 34)) {
                val x = a shr shift; val y = b shr shift
                val p = BigInteger.valueOf(x); val q = BigInteger.valueOf(y)
                check(p + q, ops.add(x, y)); check(p - q, ops.subtract(x, y)); check(p * q, ops.multiply(x, y))
                if (y != 0L) check(p.rem(q), ops.modulo(x, y))
                ops.compare(x, y) shouldBe p.compareTo(q)
            }
        }
        checkAll(2000, Arb.long(-50L..50L), Arb.int(0..70)) { a, n -> check(BigInteger.valueOf(a).pow(n), ops.power(a, n)) }
    }
})
