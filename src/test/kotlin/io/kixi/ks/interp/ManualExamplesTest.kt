package io.kixi.ks.interp

import io.kixi.ks.KSRuntime
import io.kixi.ks.RuntimeError
import io.kixi.ks.lexer.Lexer
import io.kixi.ks.completion.buildKSTypeModel
import io.kixi.uom.IncompatibleUnitsException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.PrintWriter
import java.io.StringWriter

/**
 * What the manual promises for division, unit conversion, grid functions, `extend` on
 * built-in types, KSException and `try`.
 */
class ManualExamplesTest : FunSpec({

    fun run(source: String, hostLang: Boolean = false): String {
        val output = StringWriter()
        val runtime = KSRuntime(
            hostLang = hostLang, colorOutput = false,
            outputWriter = PrintWriter(output, true), errorWriter = PrintWriter(output, true)
        )
        Interpreter(runtime).execute(source)
        return output.toString().trim()
    }

    context("division") {
        listOf(
            "7L / 2.0" to "3.5", "7.0 / 2L" to "3.5", "7L / 2.0f" to "3.5", "7f / 2L" to "3.5",
            "7 / 2.0" to "3.5", "7L / 2BD" to "3.5",
            "7L / 2" to "3", "7 / 2L" to "3", "7L / 2L" to "3", "7 / 2" to "3", "-7L / 2" to "-3",
            "9007199254740993L / 1" to "9007199254740993"
        ).forEach { (source, result) -> test(source) { run("say $source") shouldBe result } }

        test("/= keeps the decimals too") { run("var x = 7L\nx /= 2.0\nsay x") shouldBe "3.5" }
        test("by zero") {
            run("""say try { 7L / 0.0 } catch(e: DivisionByZeroError) { "zero" }""") shouldBe "zero"
            run("""say try { 7L / 0 } catch(e: DivisionByZeroError) { "zero" }""") shouldBe "zero"
        }
        test("text is a script's error, not a ClassCastException") {
            shouldThrow<RuntimeError> { run("""say "a" / 5L""") }
        }
    }

    context("as with a unit's own symbol") {
        test("°F and °C") {
            run("say 20°C as °F") shouldBe "68°F"
            run("say 68°F as °C") shouldBe "20°C"
            run("let t = 100°C\nlet f = t as °F\nsay f") shouldBe "212°F"
        }
        test("areas and volumes") {
            run("say 5m² as cm²") shouldBe "50000cm²"
            run("say 1m³ as cm³") shouldBe "1000000cm³"
        }
        test("in a string") { run("say \"\${20°C as °F}\"") shouldBe "68°F" }
        test("° stays an error anywhere else") { shouldThrow<Exception> { Lexer("let °F = 1").tokenize() } }
    }

    context("grid functions") {
        val g = "let g = .grid { 1 2 3; 4 5 6 }\n"
        for (hostLang in listOf(false, true)) test("hostLang=$hostLang") {
            fun of(source: String) = run(g + source, hostLang)
            of("say g.map { it * 2 }.toRowList()") shouldBe "[[2, 4, 6], [8, 10, 12]]"
            of("g.map { it * 2 }\nsay g.toList()") shouldBe "[1, 2, 3, 4, 5, 6]"
            of("say g.mapIndexed { x, y, v -> v + x + y }.toRowList()") shouldBe "[[1, 3, 5], [5, 7, 9]]"
            of("say g.find { it > 5 }") shouldBe "(.coordinate(x=2, y=1), 6)"
            of("say g.find { it > 5 }.first.x") shouldBe "2"
            of("say g.find { it > 5 }.second") shouldBe "6"
            of("say g.find { it > 9 }") shouldBe "nil"
            of("say g.findAll { it % 2 == 0 }.map { it.second }") shouldBe "[2, 4, 6]"
            of("say g.count { it > 3 }") shouldBe "3"
            of("say g.any { it == 5 }") shouldBe "true"
            of("say g.all { it > 0 }") shouldBe "true"
            of("say g.none { it > 100 }") shouldBe "true"
            of("g.forEach { say it }").lines() shouldBe listOf("1", "2", "3", "4", "5", "6")
            of("g.forEachIndexed { x, y, v -> say \"\$x,\$y = \$v\" }").lines() shouldBe
                listOf("0,0 = 1", "1,0 = 2", "2,0 = 3", "0,1 = 4", "1,1 = 5", "2,1 = 6")
        }
        test("map of a typed grid takes the new cells' type") {
            run("let g = .grid<Int> { 1 2 }\nsay g.map { it * 0.5 }") shouldContain ".grid<Double> {"
            run("let g = .grid<Int> { 1 2 }\nsay g.map { if it == 1 { \"a\" } else { 2 } }") shouldNotContain "<"
        }
        test("needs a function") {
            shouldThrow<RuntimeError> { run(g + "g.map()") }.message shouldContain "requires a function"
            shouldThrow<RuntimeError> { run(g + "g.map(3)") }.message shouldContain "must be a function"
        }
    }

    context("extend a built-in type") {
        for (hostLang in listOf(false, true)) test("the manual's isPalindrome, hostLang=$hostLang") {
            run("""
                extend String {
                    fun isPalindrome(): Bool {
                        let reversed = this.reversed()
                        return this == reversed
                    }
                }
                say "racecar".isPalindrome()
                say "hello".isPalindrome()
            """.trimIndent(), hostLang) shouldBe "true\nfalse"
        }
        test("Int, List, Quantity, Grid") {
            run("extend Int { fun double(): Int = this * 2 }\nsay 4.double()") shouldBe "8"
            run("extend List { fun second() = this[1] }\nsay [1, 2, 3].second()") shouldBe "2"
            run("extend Quantity { fun half() = this / 2 }\nsay 10cm.half()") shouldBe "5cm"
            run("extend Grid { fun total() { var t = 0\nthis.forEach { t += it }\nreturn t } }\nlet g = .grid { 1 2; 3 4 }\nsay g.total()") shouldBe "10"
        }
        test("arguments by name, defaults and other added methods") {
            run("""
                extend String {
                    fun wrap(left: String = "<", right: String = ">"): String = left + this + right
                    fun twice(): String = wrap() + wrap()
                }
                say "a".wrap(right = "]")
                say "a".twice()
            """.trimIndent()) shouldBe "<a]\n<a><a>"
        }
        test("infix") {
            run("extend Int { infix fun plus3(n: Int): Int = this + n + 3 }\nsay 1 plus3 2") shouldBe "6"
        }
        test("stays in its interpreter and on its type") {
            run("extend String { fun shout() = this + \"!\" }")
            shouldThrow<RuntimeError> { run("say \"a\".shout()") }
            shouldThrow<RuntimeError> { run("extend String { fun shout() = this + \"!\" }\nsay 5.shout()") }
        }
        test("a type of your own with a built-in's name comes first") {
            run("struct Tag(let n: Int)\nextend Tag { fun up() = this.n + 1 }\nsay Tag(1).up()") shouldBe "2"
        }
        test("type arguments and unknown types are errors") {
            shouldThrow<RuntimeError> { run("extend List<Int> { fun f() = 1 }") }.message shouldContain "without type arguments"
            shouldThrow<RuntimeError> { run("extend Bogus { fun f() = 1 }") }.message shouldContain "Cannot extend unknown type"
        }
        test("completion lists the method") {
            val model = buildKSTypeModel("extend String { fun shout() = this + \"!\" }\n")
            model.members(model.resolveType("String")!!).map { it.name } shouldContain "shout"
        }
    }

    context("KSException") {
        test("the manual's divide") {
            run("""
                fun divide(a: Int, b: Int): Int {
                    if b == 0 throw KSException("Division by zero!")
                    return a / b
                }
                try { divide(10, 0) } catch(e) { say.error e }
            """.trimIndent()) shouldContain "Division by zero!"
        }
        test("by name, and only by its name") {
            run("""say try { throw KSException("x") } catch(e: TypeError) { "type" } catch(e: KSException) { "ks " + e.message }""") shouldContain "ks "
            run("""let e = KSException("x")${"\n"}say e is KSException""") shouldBe "true"
        }
        test("uncaught, it is the script's error with its place") {
            shouldThrow<RuntimeError> { run("throw KSException(\"empty plate\")") }.location!!.line shouldBe 1
        }
    }

    context("try catches errors of the libraries under KS") {
        test("units that don't fit") {
            for (op in listOf("10cm + 5kg", "10cm - 5kg", "5kg as cm", "5kg < 3cm", "5kg == 3cm")) {
                run("say try { $op } catch(e) { \"caught\" }") shouldBe "caught"
                run("say try { $op } catch(e: TypeError) { \"caught\" }") shouldBe "caught"
                run("say try { $op } catch(e: IncompatibleUnitsException) { \"caught\" }") shouldBe "caught"
                run("say try { $op } catch(*) { \"caught\" }") shouldBe "caught"
            }
        }
        test("the message gives its suggestion once") {
            run("try { 10cm + 5kg } catch(e) { say e }").split("Suggestion:").size shouldBe 2
        }
        test("an attempt's error, at await") {
            run("let t = attempt { 10cm + 5kg }\nsay try { await(t) } catch(e) { \"caught\" }") shouldBe "caught"
        }
        test("the host still gets the library's own error when no clause takes it") {
            shouldThrow<IncompatibleUnitsException> { run("10cm + 5kg") }
            shouldThrow<IncompatibleUnitsException> { run("try { 10cm + 5kg } catch(e: KSException) { 1 }") }
        }
        test("return, break and continue pass through a try") {
            run("fun f(): Int { try { return 1 } catch(*) { return 2 } }\nsay f()") shouldBe "1"
            run("for i in 1..5 { try { if i == 2 { continue }\nif i == 4 { break }\nsay i } catch(*) { say \"caught\" } }") shouldBe "1\n3"
        }
        test("finally runs and variables outside keep their scope") {
            run("var x = 1\ntry { let x2 = 2\n10cm + 5kg } catch(*) { x = 5 } finally { say \"done\" }\nsay x") shouldBe "done\n5"
        }
    }
})
