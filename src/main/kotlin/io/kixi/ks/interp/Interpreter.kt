package io.kixi.ks.interp

import io.kixi.ks.*
import io.kixi.ks.lexer.*
import io.kixi.ks.parser.*
import io.kixi.Grid

/**
 * KS Interpreter
 *
 * Tree-walking interpreter that executes KS programs by recursively evaluating
 * AST nodes. Uses [Environment] for lexical scoping and [KSFunction] for
 * first-class function support.
 *
 * ## Architecture
 *
 * The interpreter uses a delegation pattern where evaluation logic is split
 * into focused sub-evaluators, each holding a reference back to this core:
 *
 * - [InterpreterOps] — arithmetic, type conversions, constraint checking,
 *   built-in member access (String, List, Map, Range, Regex, etc.), stringify
 * - [ExpressionEvaluator] — literals, string templates, collections, member
 *   access, index access, assignment, binary/unary operators, type operations
 * - [TypeDeclarationEvaluator] — class/trait/struct/enum declarations,
 *   instantiation, extend blocks, lang blocks, reflection, use declarations
 *
 * The core [Interpreter] retains:
 * - All mutable state (environment, registries, recursion depth)
 * - Public API ([execute], [executeProgram], [callFunction], [callMethod])
 * - The central [evaluate] dispatch
 * - Variable and function declarations
 * - Control flow (if, when, for, while, try/catch, block)
 * - Say statement
 *
 * ## Supported Features
 *
 * - Variables: `var`/`let` declarations, assignments (=, +=, -=, etc.)
 * - Literals: Int, Long, Float, Double, Dec, String, Char, Bool, Nil, URL, Quantity
 * - Quantities: unit quantities (23cm, 25°C), currency ($50.25), combine (⚭)
 * - String interpolation: `"Hello $name"`, `"Sum: ${a + b}"`
 * - Operators: arithmetic, comparison, logical, elvis (?:)
 * - Unary: -, !, ++, --, !!
 * - Control flow: if/else, when, try/catch/finally, for, while
 * - Functions: declarations, calls, closures, recursion
 * - Classes: declaration, instantiation, methods, properties, static members
 * - Traits: declaration, implementation, default methods
 * - Enums: declaration, constants, iteration, DPEC matching
 * - Structs: declaration, copy semantics, value equality
 * - Say: `say`, `say.error`, `say.warn`, `say.note`
 * - Lang blocks: `lang KD { ... }` for embedded DSLs
 * - Reflection: `::class`
 *
 * @param runtime Configuration for interpreter behavior (optional)
 */
class Interpreter(internal val runtime: KSRuntime = KSRuntime.DEFAULT) {

    // ========================================================================
    // State
    // ========================================================================

    /** Current execution environment (scope chain). */
    internal var environment = Environment.global()

    /** Recursion depth counter for stack overflow protection. */
    internal var recursionDepth = 0

    /** Registry of defined classes by name. */
    internal val classes = mutableMapOf<String, KSClass>()

    /** Registry of defined traits by name. */
    internal val traits = mutableMapOf<String, KSTrait>()

    /** Registry of defined enums by name. */
    internal val enums = mutableMapOf<String, KSEnum>()

    /** Registry of defined structs by name. */
    internal val structs = mutableMapOf<String, KSStruct>()

    /** Native Ki.Core type registry — lazy-loaded constructors and static methods. */
    internal val nativeTypes = NativeTypeRegistry()

    /** Import registry for `use` statement resolution (the script's; each crate file has its own). */
    internal val importRegistry = ImportRegistry(runtime)

    /**
     * The values the host bound with [define] before running anything, in a scope
     * of their own: the outermost scope of crate code, which sees them but never
     * the using script's declarations.
     */
    internal val hostScope = Environment(null, "host")

    /** The crates this interpreter has loaded, and their loader. */
    internal val crates = CrateRegistry(this)

    init {
        importRegistry.crates = crates
    }

    /** Built-in type sentinels for reflective access (e.g. String.type). */
    internal val builtinTypes = mapOf(
        "String"     to KSBuiltinType("String"),
        "Int"        to KSBuiltinType("Int"),
        "Long"       to KSBuiltinType("Long"),
        "Float"      to KSBuiltinType("Float"),
        "Double"     to KSBuiltinType("Double"),
        "Dec"        to KSBuiltinType("Dec"),
        "Bool"       to KSBuiltinType("Bool"),
        "Char"       to KSBuiltinType("Char"),
        "List"       to KSBuiltinType("List"),
        "Map"        to KSBuiltinType("Map"),
        "Range"      to KSBuiltinType("Range"),
        "Regex"      to KSBuiltinType("Regex"),
        "Quantity"   to KSBuiltinType("Quantity"),
        "Version"    to KSBuiltinType("Version"),
        "Grid"       to KSBuiltinType("Grid"),
        "Measure"    to KSBuiltinType("Measure"),
        "Vector"     to KSBuiltinType("Vector"),
        "Coordinate" to KSBuiltinType("Coordinate"),
        "Blob"       to KSBuiltinType("Blob"),
        "NSID"       to KSBuiltinType("NSID"),
        "Call"       to KSBuiltinType("Call"),
        "Tag"        to KSBuiltinType("Tag"),
        "Nil"        to KSBuiltinType("Nil"),
        "Any"        to KSBuiltinType("Any"),
        "Type"       to KSBuiltinType("Type"),
    )

    /** Methods scripts added to built-in types (`extend String { ... }`), by type name, then method name. */
    private val extensions = LinkedHashMap<String, MutableMap<String, KSFunction>>()

    /** True when [name] is a built-in type, or a type bag's, that `extend` can add methods to. */
    internal fun isExtensibleBuiltin(name: String): Boolean =
        name in EXTENSIBLE_BUILTINS || io.kixi.types.TypeBags.typeNamed(name) != null

    /** Adds [method] to the values of the built-in type [typeName]; a method of the same name is replaced. */
    internal fun addExtension(typeName: String, method: KSFunction) {
        extensions.getOrPut(typeName) { mutableMapOf() }[method.name] = method
    }

    /**
     * The method called [name] that a script added to [value]'s built-in type, or null.
     * The value's own type comes first (`Int`), then any other it counts as in an `is`
     * check (an Int is a Long, a Tag is a Call).
     */
    internal fun findExtension(value: Any, name: String): KSFunction? {
        if (extensions.isEmpty() || value is KSObject || value is KSStructInstance || value is KSEnumConstant) return null
        extensions[ops.runtimeTypeName(value)]?.get(name)?.let { return it }
        for ((typeName, methods) in extensions) {
            val method = methods[name] ?: continue
            if (ops.checkType(value, TypeRef(typeName, emptyList(), false, method.location))) return method
        }
        return null
    }

    /** Current enum context for DPEC resolution (set during when subject evaluation). */
    internal var currentEnumContext: KSEnum? = null

    /**
     * The interpreter's tasks: KS's concurrency (`async`, `wait` and the rest;
     * see [TaskDomain]). A script that starts no task runs on its caller's
     * thread as before, and no thread is made for it.
     */
    internal val tasks = TaskDomain(this)

    // ========================================================================
    // Sub-evaluators (delegation pattern)
    // ========================================================================

    /** Operations: arithmetic, type conversions, constraints, built-in members, stringify. */
    internal val ops = InterpreterOps(this)

    /** Type declarations: class, trait, struct, enum, extend, lang, reflection, use. */
    internal val typeDecls = TypeDeclarationEvaluator(this)

    /** Expressions: literals, templates, collections, access, assign, operators. */
    internal val expr = ExpressionEvaluator(this)

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Execute KS source code.
     *
     * @param source The KS source code to execute
     * @return The result of the last evaluated expression/statement
     */
    fun execute(source: String): Any? {
        val lexer = Lexer(source)
        val tokens = lexer.tokenize()
        val parser = Parser(tokens)
        val program = parser.parse()
        return executeProgram(program)
    }

    /*
    fun execute(source: String): Any? {
        println("executing: $source")

        try {
            val lexer = Lexer(source)
            println("Lexer initialized")

            val tokens = lexer.tokenize()
            val parser = Parser(tokens)
            val program = parser.parse()

            return executeProgram(program)
        } catch (e: Exception) {
            println("Exception: ${e.message}")
            e.printStackTrace()
            return null
        }
    }
    */

    /**
     * Execute a parsed program.
     *
     * A program that starts with a crate line (`crate lab.assays`) is a crate
     * file: it holds declarations for scripts to `use` and is never run itself.
     *
     * A script's top level is a scope for its tasks (see [TaskDomain]): this
     * returns when every task the script started has ended, and throws the
     * error of a task that failed.
     *
     * @param program The AST program to execute
     * @return The result of the last evaluated node
     * @throws CrateError when [program] is a crate file
     */
    fun executeProgram(program: Program): Any? {
        (program.body.firstOrNull() as? CrateDecl)?.let { throw crateFileRunError(it) }
        // A program run from inside a running one (by a task, or nested in the script's own run).
        if (tasks.runningHere() != null) return runBody(program)
        // The script itself: its top level is a scope, so it ends when its tasks have.
        return tasks.rootRun { runBody(program) }
    }

    private fun runBody(program: Program): Any? {
        var result: Any? = null
        for (node in program.body) {
            result = evaluate(node)
        }
        return result
    }

    /**
     * This interpreter's concurrency (see [TaskDomain]). For hosts and tests:
     * `interp.concurrency.virtualTime = true` before running, and
     * `interp.concurrency.cancelAll()` to stop a running script.
     */
    val concurrency: TaskDomain get() = tasks

    /**
     * Runs a host call that blocks (a device move, a network read, a
     * `future.get()`) so that the script's other tasks run meanwhile. Use it
     * in a [io.kixi.ks.NativeFunction] or a [io.kixi.ks.KSMembers] method that
     * a script calls:
     *
     * ```kotlin
     * interp.define("moveTo", NativeFunction("moveTo", 1) { args ->
     *     interp.blocking { arm.moveTo(args[0]).get() }    // returns when the move is done
     * })
     * ```
     *
     * [block] runs on the calling task's own thread and must not touch the
     * interpreter. If the task is cancelled while it runs, the thread is
     * interrupted. Called with no script running, this just runs [block].
     */
    fun <T> blocking(block: () -> T): T {
        val me = tasks.runningHere() ?: return block()
        return tasks.blocking(me, block)
    }

    /**
     * Runs [op] for the task that is running now. Called by the built-in
     * concurrency functions. A call that comes straight from the host (no
     * script running: a KS function called through [callFunction], say) gets
     * a root task and scope for the length of the call.
     */
    internal inline fun <T> withTasks(crossinline op: (TaskDomain, KSTask) -> T): T {
        val me = tasks.runningHere() ?: return tasks.rootRun { op(tasks, tasks.root) }
        return op(tasks, me)
    }

    /**
     * Stringify a runtime value for display (delegates to [InterpreterOps]).
     *
     * Public API for REPL and external consumers.
     */
    fun stringify(value: Any?): String = ops.stringify(value)

    /**
     * Binds [value] to [name] in the current scope — the global scope when
     * called before any execution — as an immutable (`let`) binding.
     *
     * This is the host-interop seam: the way Kotlin code injects values
     * and callables that have no source spelling. A [io.kixi.ks.NativeFunction]
     * bound here is called exactly as a lambda held in a `let` is — the
     * call evaluator resolves the identifier to the value and dispatches
     * on `Callable` — so `mw("NaCl")` works with no parser or evaluator
     * change. Before this, hosts could only generate source
     * (`let A1 = 5`), which covers literals and nothing else. The Boa
     * counterpart is `Interpreter.set(name, value)`.
     *
     * Throws [io.kixi.ks.RedefinitionError] if [name] is already bound in
     * the current scope: hosts bind each name once per interpreter, which
     * suits the fresh-interpreter-per-evaluation model. Arity of a
     * [io.kixi.ks.NativeFunction] is not enforced by the call evaluator;
     * the function validates its own arguments.
     *
     * A value bound before anything runs (at the top level) is visible to
     * crate code as well, so a crate can use what the host provides (a
     * database, say) without the script passing it in.
     *
     * ```kotlin
     * val interp = Interpreter(KSRuntime.PORTABLE)
     * interp.define("mw", NativeFunction("mw", 1) { args -> molarMass(args[0]) })
     * interp.execute("mw(\"NaCl\")")   // 58.44Da
     * ```
     *
     * @param name  The identifier to bind. Must be a legal KS identifier.
     * @param value The value: any KS runtime value, a [io.kixi.ks.Callable],
     *              or a host object (see [io.kixi.ks.KSMembers] for
     *              exposing its members without `hostLang`).
     */
    fun define(name: String, value: Any?) {
        environment.define(name, value, mutable = false)
        // Bound at the top level: crate code sees it too (see hostScope).
        if (environment.parent() == null) hostScope.define(name, value, mutable = false)
    }

    /**
     * The crate called [name] (`"lab.assays"`), loaded from [KSRuntime.crateRoots]
     * on first use and cached, or null when no crate root holds it. For hosts and
     * tools: a crate's [Crate.description], files and public names.
     *
     * @throws CrateError when the crate's files cannot be loaded
     */
    fun crate(name: String): Crate? = crates.find(name, null, null)

    /** The crates this interpreter has loaded so far, in load order. */
    val loadedCrates: List<Crate> get() = crates.all.toList()

    /** The error for running a crate file as a script, whose first item is [line]. */
    private fun crateFileRunError(line: CrateDecl) = CrateError(
        "This file belongs to crate ${line.name}: a crate file holds declarations and is used from a script, not run",
        line.location, line.name,
        suggestion = "Run a script that says use ${line.name}.<name> (or use ${line.name}.*)"
    )

    /**
     * Reset all import state. Called by REPL on `:reset`.
     */
    fun resetImports() {
        importRegistry.clear()
    }

    // ========================================================================
    // Core Evaluation Dispatch
    // ========================================================================

    /**
     * Evaluate any AST node.
     *
     * This is the central dispatch method that routes to specialized evaluators.
     * Sub-evaluators call back to this method for recursive evaluation.
     */
    internal fun evaluate(node: Node): Any? {
        return when (node) {
            // --- Declarations (core + typeDecls) ---
            is VarDecl -> evaluateVarDecl(node)
            is FunDecl -> evaluateFunDecl(node)
            is ClassDecl -> typeDecls.evaluateClassDecl(node)
            is TraitDecl -> typeDecls.evaluateTraitDecl(node)
            is EnumDecl -> typeDecls.evaluateEnumDecl(node)
            is StructDecl -> typeDecls.evaluateStructDecl(node)
            is UseDecl -> typeDecls.evaluateUseDecl(node)
            is ExtendDecl -> typeDecls.evaluateExtendDecl(node)
            is StaticBlock -> typeDecls.evaluateStaticBlock(node)
            is CrateDecl -> throw crateFileRunError(node)

            // --- Statements (core) ---
            is SayStmt -> evaluateSay(node)
            // is ExprStmt -> evaluate(node.expression)
            is ExprStmt -> {
                val expression = node.expression
                // Standalone { ... } at statement level — execute as a block, not a lambda.
                // Trailing lambdas and `val f = { ... }` go through other AST paths
                // (CallExpr and VarDecl respectively), so this only catches bare blocks.
                if (expression is LambdaExpr && !expression.hasArrow && expression.params.isEmpty()) {
                    val blockEnv = environment.child("block")
                    val previousEnv = environment
                    environment = blockEnv
                    try {
                        var result: Any? = null
                        for (stmt in expression.body) {
                            result = evaluate(stmt)
                        }
                        result
                    } finally {
                        environment = previousEnv
                    }
                } else {
                    evaluate(expression)
                }
            }
            is ReturnStmt -> evaluateReturn(node)
            is ForStmt -> evaluateFor(node)
            is WhileStmt -> evaluateWhile(node)
            is BreakStmt -> throw BreakSignal()
            is ContinueStmt -> throw ContinueSignal()
            is ThrowStmt -> evaluateThrow(node)

            // --- Expressions: Literals (expr) ---
            is LiteralExpr -> expr.evaluateLiteral(node)
            is StringTemplateExpr -> expr.evaluateStringTemplate(node)
            is ListExpr -> expr.evaluateList(node)
            is MapExpr -> expr.evaluateMap(node)

            // --- Expressions: Variables & Access (core + expr) ---
            is IdentifierExpr -> lookupIdentifier(node)
            is ThisExpr -> environment.get("this", node.location)
            is MemberAccessExpr -> expr.evaluateMemberAccess(node)
            is IndexExpr -> expr.evaluateIndex(node)
            is DPECExpr -> typeDecls.evaluateDPEC(node)

            // --- Expressions: Operators (expr) ---
            is BinaryExpr -> expr.evaluateBinary(node)
            is UnaryExpr -> expr.evaluateUnary(node)
            is AssignExpr -> expr.evaluateAssign(node)
            is TernaryExpr -> evaluateTernary(node)

            // --- Expressions: Calls (core) ---
            is CallExpr -> evaluateCall(node)
            is InfixCallExpr -> evaluateInfixCall(node)

            // --- Expressions: Control Flow (core) ---
            is IfExpr -> evaluateIf(node)
            is WhenExpr -> evaluateWhen(node)
            is TryExpr -> evaluateTry(node)
            is BlockExpr -> evaluateBlock(node)

            // --- Expressions: Type Operations (expr) ---
            is TypeCheckExpr -> expr.evaluateTypeCheck(node)
            is TypeCastExpr -> expr.evaluateTypeCast(node)
            is InCheckExpr -> expr.evaluateInCheck(node)
            is MatchesExpr -> expr.evaluateMatches(node)
            is RangeExpr -> expr.evaluateRange(node)

            // --- Expressions: Ki Literals (expr) ---
            is GridLiteralExpr -> expr.evaluateGridLiteral(node)
            is VectorLiteralExpr -> expr.evaluateVectorLiteral(node)
            is CoordinateLiteralExpr -> expr.evaluateCoordinateLiteral(node)

            // --- Expressions: Lambda ---
            is LambdaExpr -> evaluateLambda(node)

            // --- Expressions: Special (typeDecls) ---
            is LangBlockExpr -> typeDecls.evaluateLangBlock(node)
            is ReflectionExpr -> typeDecls.evaluateReflection(node)

            is Program -> executeProgram(node)
        }
    }

    // ========================================================================
    // Variable Declarations
    // ========================================================================

    private fun evaluateVarDecl(decl: VarDecl): Any? {
        val value = if (decl.initializer != null) {
            ops.copyIfStruct(evaluate(decl.initializer))
        } else {
            null
        }

        // Check null safety: reject nil for non-nullable types
        ops.checkNullSafety(decl.name, value, decl.typeAnnotation, decl.location)
        ops.checkTypeCompatibility(decl.name, value, decl.typeAnnotation, decl.location)

        // Check constraint if present
        if (decl.constraint != null && value != null) {
            ops.checkConstraint(decl.name, value, decl.constraint, decl.location)
        }

        environment.define(
            decl.name,
            value,
            decl.mutable,
            decl.typeAnnotation,
            decl.constraint,
            decl.location
        )
        return null
    }

    // ========================================================================
    // Function Declarations & Calls
    // ========================================================================

    private fun evaluateFunDecl(decl: FunDecl): Any? {
        // Create a function object that captures the current environment (closure)
        val function = KSFunction(decl, environment)
        environment.defineFunction(decl.name, function, decl.location)
        return null
    }

    /**
     * Evaluate a lambda expression — creates a [KSLambda] closure value.
     *
     * The lambda captures the current environment at definition time:
     *
     *     var x = 10
     *     let fn = { x + 1 }  // captures x
     *     x = 20
     *     say fn()             // 21 (lexical scoping)
     */
    private fun evaluateLambda(node: LambdaExpr): KSLambda {
        return KSLambda(node.params, node.hasArrow, node.body, environment)
    }

    /**
     * Call a KSFunction with the given arguments.
     *
     * This method is called by [KSFunctionCallable] and handles:
     * - Creating a new scope with the function's closure as parent
     * - Binding parameters to arguments (positional and default values; defaults
     *   are evaluated in the function's own scope, so a crate function's default
     *   may name its crate's declarations)
     * - Executing the function body
     * - Handling return values
     *
     * @param function The function to call
     * @param arguments Evaluated argument values
     * @param location Call site location for error reporting
     * @return The function's return value
     */
    fun callFunction(
        function: KSFunction,
        arguments: List<Any?>,
        location: SourceLocation?,
        argNodes: List<Argument> = emptyList()
    ): Any? {
        // Check recursion depth
        if (runtime.maxRecursionDepth > 0 && recursionDepth >= runtime.maxRecursionDepth) {
            throw RuntimeError("Maximum recursion depth exceeded (${runtime.maxRecursionDepth})", location)
        }

        // Check arity
        val params = function.params
        if (arguments.size < function.requiredArity) {
            throw ArityError(function.name, function.requiredArity, arguments.size, location)
        }
        if (arguments.size > function.totalArity) {
            throw ArityError(function.name, function.totalArity, arguments.size, location)
        }

        // Create new scope with function's closure as parent (lexical scoping)
        val functionEnv = function.closure.child("function:${function.name}")

        // Resolve arguments (named + positional + defaults), then bind
        val resolved = resolveArguments(params, argNodes, arguments, function.name, location, function.closure)
        for (i in params.indices) {
            val param = params[i]
            val value = ops.copyIfStruct(resolved[i])

            // Check null safety for non-nullable parameter types
            ops.checkNullSafety(param.name, value, param.type, location)
            ops.checkTypeCompatibility(param.name, value, param.type, location)

            // Check parameter constraint if present
            if (param.constraint != null && value != null) {
                ops.checkConstraint(param.name, value, param.constraint, param.location)
            }

            functionEnv.define(
                param.name,
                value,
                mutable = true, // Parameters can be reassigned within the function
                param.type,
                param.constraint,
                param.location
            )
        }

        // Execute function body
        val previousEnv = environment
        environment = functionEnv
        recursionDepth++

        try {
            val body = function.declaration.body
                ?: throw RuntimeError("Cannot call abstract function '${function.name}'", location)

            return if (function.isSingleExpr) {
                // Single-expression body: = expr
                evaluate(body)
            } else {
                // Block body: { ... }
                try {
                    evaluate(body) // Last expression value is implicitly returned
                } catch (ret: ReturnValue) {
                    ret.value
                }
            }.let { checkReturnType(function, it, location) }
        } finally {
            recursionDepth--
            environment = previousEnv
        }
    }

    /**
     * Call a [KSLambda] with the given arguments.
     *
     * Handles parameter binding for all lambda forms:
     *
     * - **Implicit `it`** (`{ it * 2 }`): binds the single argument as `it`
     * - **Explicit params** (`{ x, y -> x + y }`): binds positionally
     * - **Zero-arg** (`{ -> say "hi" }`): no binding, arity-checked
     *
     * The lambda body is a list of statements. The value of the lambda is
     * the value of the last expression (like block expressions in Kotlin).
     *
     * @param lambda The lambda closure to invoke
     * @param arguments Evaluated argument values
     * @param location Call site location for error reporting
     * @return The result of the last expression in the body
     */
    fun callLambda(lambda: KSLambda, arguments: List<Any?>, location: SourceLocation?): Any? {
        // Check recursion depth
        if (runtime.maxRecursionDepth > 0 && recursionDepth >= runtime.maxRecursionDepth) {
            throw RuntimeError("Maximum recursion depth exceeded (${runtime.maxRecursionDepth})", location)
        }

        // Arity check
        val expectedArity = lambda.arity
        if (lambda.isImplicitIt) {
            // Implicit `it`: accept 0 or 1 args (0 args → it = nil)
            if (arguments.size > 1) {
                throw ArityError("<lambda>", 1, arguments.size, location)
            }
        } else {
            if (arguments.size != expectedArity) {
                throw ArityError("<lambda>", expectedArity, arguments.size, location)
            }
        }

        // Create new scope with lambda's closure as parent (lexical scoping)
        val lambdaEnv = lambda.closure.child("lambda")

        // Bind parameters
        if (lambda.isImplicitIt) {
            // Bind `it` to the single argument (or nil if none)
            val value = if (arguments.isNotEmpty()) ops.copyIfStruct(arguments[0]) else null
            lambdaEnv.define("it", value, mutable = false)
        } else {
            for (i in lambda.params.indices) {
                val param = lambda.params[i]
                val value = ops.copyIfStruct(arguments[i])

                // Check null safety and type compatibility
                ops.checkNullSafety(param.name, value, param.type, location)
                ops.checkTypeCompatibility(param.name, value, param.type, location)

                lambdaEnv.define(
                    param.name,
                    value,
                    mutable = false, // Lambda parameters are immutable
                    param.type,
                    null, // no constraint
                    param.location
                )
            }
        }

        // Execute lambda body
        val previousEnv = environment
        environment = lambdaEnv
        recursionDepth++

        try {
            var result: Any? = null
            for (stmt in lambda.body) {
                result = evaluate(stmt)
            }
            return result
        } catch (ret: ReturnValue) {
            return ret.value
        } finally {
            recursionDepth--
            environment = previousEnv
        }
    }

    /**
     * Call a method on an object with proper `this` binding. Default values of
     * its parameters are evaluated in the method's own scope.
     *
     * @param receiver The object the method is being called on
     * @param method The method to call
     * @param arguments Evaluated argument values
     * @param location Call site location for error reporting
     * @return The method's return value
     */
    fun callMethod(
        receiver: KSObject,
        method: KSFunction,
        arguments: List<Any?>,
        location: SourceLocation?,
        argNodes: List<Argument> = emptyList()
    ): Any? = callWithThis(receiver, method, arguments, location, argNodes)

    /** Call a method a script added to a built-in type: `this` is the value itself (a String, a Grid). */
    internal fun callExtension(
        receiver: Any,
        method: KSFunction,
        arguments: List<Any?>,
        location: SourceLocation?,
        argNodes: List<Argument> = emptyList()
    ): Any? = callWithThis(receiver, method, arguments, location, argNodes)

    private fun callWithThis(
        receiver: Any,
        method: KSFunction,
        arguments: List<Any?>,
        location: SourceLocation?,
        argNodes: List<Argument>
    ): Any? {
        // Check recursion depth
        if (runtime.maxRecursionDepth > 0 && recursionDepth >= runtime.maxRecursionDepth) {
            throw RuntimeError("Maximum recursion depth exceeded (${runtime.maxRecursionDepth})", location)
        }

        // Check arity
        val params = method.params
        if (arguments.size < method.requiredArity) {
            throw ArityError(method.name, method.requiredArity, arguments.size, location)
        }
        if (arguments.size > method.totalArity) {
            throw ArityError(method.name, method.totalArity, arguments.size, location)
        }

        // Create new scope with method's closure as parent (lexical scoping)
        val methodEnv = method.closure.child("method:${method.name}")

        // Bind `this` to the receiver object
        methodEnv.define("this", receiver, mutable = false, location = location)

        // Resolve arguments (named + positional + defaults), then bind
        val resolved = resolveArguments(params, argNodes, arguments, method.name, location, method.closure)
        for (i in params.indices) {
            val param = params[i]
            val value = resolved[i]

            // Check null safety for non-nullable parameter types
            ops.checkNullSafety(param.name, value, param.type, location)
            ops.checkTypeCompatibility(param.name, value, param.type, location)

            if (param.constraint != null && value != null) {
                ops.checkConstraint(param.name, value, param.constraint, param.location)
            }

            methodEnv.define(
                param.name,
                value,
                mutable = true,
                param.type,
                param.constraint,
                param.location
            )
        }

        // Execute method body
        val previousEnv = environment
        environment = methodEnv
        recursionDepth++

        try {
            val body = method.declaration.body
                ?: throw RuntimeError("Cannot call abstract method '${method.name}'", location)

            return if (method.isSingleExpr) {
                evaluate(body)
            } else {
                try {
                    evaluate(body)
                    // Last expression value is implicitly returned
                } catch (ret: ReturnValue) {
                    ret.value
                }
            }.let { checkReturnType(method, it, location) }
        } finally {
            recursionDepth--
            environment = previousEnv
        }
    }

    /**
     * Call a struct method with proper `this` binding (delegates to [TypeDeclarationEvaluator]).
     *
     * Public API for external callers (Struct.kt).
     */
    fun callStructMethod(
        receiver: KSStructInstance,
        method: KSFunction,
        arguments: List<Any?>,
        location: SourceLocation?,
        argNodes: List<Argument> = emptyList()
    ): Any? = typeDecls.callStructMethod(receiver, method, arguments, location, argNodes)

    /**
     * Resolves call arguments against [params], honoring named arguments
     * (matched by parameter name), positional arguments (filled left to
     * right), and defaults — the same binding used for class/struct
     * construction.
     *
     * Fast path: when no argument is named, values are filled positionally
     * with defaults for the remainder, identical to the prior behavior.
     * Named/positional mixes follow the constructor rule: a parameter takes
     * its named value if present, else the next unconsumed positional value,
     * else its default. A named argument that matches no parameter is an
     * error.
     *
     * @param args     Evaluated argument values, aligned 1:1 with [argNodes]
     *                 when [argNodes] is non-empty.
     * @param argNodes The argument AST nodes (carrying names); empty for
     *                 synthetic callers that only ever pass positional values.
     * @param defaultScope The scope the callee was declared in, where default
     *                 values are evaluated (so a crate function's default may
     *                 name the crate's own declarations); null evaluates them
     *                 in the caller's scope.
     * @return One resolved value per parameter, in declaration order.
     */
    internal fun resolveArguments(
        params: List<Parameter>,
        argNodes: List<Argument>,
        args: List<Any?>,
        calleeName: String,
        location: SourceLocation?,
        defaultScope: Environment? = null
    ): List<Any?> {
        fun evaluateDefault(expr: Expr): Any? {
            if (defaultScope == null) return evaluate(expr)
            val previousEnv = environment
            environment = defaultScope.child("defaults:$calleeName")
            try {
                return evaluate(expr)
            } finally {
                environment = previousEnv
            }
        }

        // Fast path: no named arguments — positional fill with defaults.
        if (argNodes.none { it.name != null }) {
            var idx = 0
            return params.map { param ->
                if (idx < args.size) args[idx++]
                else param.defaultValue?.let { evaluateDefault(it) }
            }
        }

        // Split into named (by parameter name) and positional (in order).
        val namedArgs = mutableMapOf<String, Any?>()
        val positionalArgs = mutableListOf<Any?>()
        for ((index, argNode) in argNodes.withIndex()) {
            if (argNode.name != null) namedArgs[argNode.name] = args[index]
            else positionalArgs.add(args[index])
        }

        // Reject a named argument that matches no parameter (e.g. a typo).
        val paramNames = params.mapTo(HashSet()) { it.name }
        namedArgs.keys.firstOrNull { it !in paramNames }?.let { unknown ->
            throw RuntimeError("Unknown named argument '$unknown' for '$calleeName'", location)
        }

        var positionalIndex = 0
        return params.map { param ->
            when {
                namedArgs.containsKey(param.name) -> namedArgs[param.name]
                positionalIndex < positionalArgs.size -> positionalArgs[positionalIndex++]
                param.defaultValue != null -> evaluateDefault(param.defaultValue)
                else -> throw ArityError(calleeName, params.size, args.size, location)
            }
        }
    }

    /**
     * Validate a function/method return value against its declared return type.
     *
     * No-op when the declaration carries no return-type annotation. Otherwise
     * applies the same null-safety and type-compatibility checks used for
     * parameters and variable declarations, so return types are enforced
     * consistently with the rest of the type system, including numeric
     * widening (e.g. an Int result satisfies a declared Long, Double, or Dec
     * return). Respects the `strictNullSafety` runtime toggle via
     * [InterpreterOps.checkNullSafety].
     *
     * Called from every function/method body executor: [callFunction],
     * [callMethod], and [TypeDeclarationEvaluator.callStructMethod].
     *
     * @return [result] unchanged when it satisfies the declared type
     * @throws TypeError if [result] is incompatible with the declared return type
     */
    internal fun checkReturnType(function: KSFunction, result: Any?, location: SourceLocation?): Any? {
        val returnType = function.declaration.returnType ?: return result
        ops.checkNullSafety(function.name, result, returnType, location)
        ops.checkTypeCompatibility(function.name, result, returnType, location)
        return result
    }

    /**
     * Evaluate a call expression.
     *
     * Handles function calls, class instantiation, struct instantiation,
     * JVM proxy calls, and generic Callable dispatch.
     */
    private fun evaluateCall(expr: CallExpr): Any? {
        val callee = evaluate(expr.callee)
        val location = expr.location

        // Evaluate arguments
        val args = expr.arguments.map { evaluate(it.value) }

        // Handle different callable types
        return when (callee) {
            is KSFunction -> callFunction(callee, args, location, expr.arguments)
            is KSClass -> typeDecls.instantiateClass(callee, args, expr.arguments, location)
            is KSStruct -> typeDecls.instantiateStruct(callee, args, expr.arguments, location)
            is KSEnum -> throw RuntimeError("Cannot instantiate enum '${callee.name}' directly", location)
            is StructCopyCallable -> {
                // Auto-generated copy(): no args = plain copy, named args = copy-with-overrides
                if (expr.arguments.isEmpty()) {
                    callee.receiver.copy()
                } else {
                    val namedArgs = mutableMapOf<String, Any?>()
                    for ((index, argNode) in expr.arguments.withIndex()) {
                        if (argNode.name != null) {
                            namedArgs[argNode.name] = args[index]
                        } else {
                            throw RuntimeError(
                                "copy() requires named arguments: copy(x = 10.0)",
                                location
                            )
                        }
                    }
                    callee.receiver.copyWith(namedArgs, location)
                }
            }

            // JVM class — construct via reflection
            is JVMClassProxy -> callee.construct(args, location)

            // JVM method proxy — already implements Callable, but explicit for clarity
            is JVMMethodProxy -> callee.call(this, args, location)

            // Grid constructor via NativeTypeRegistry — needs special handling
            // because NativeTypeConstructor.call() doesn't receive type arguments,
            // but Grid<Int>(2, 2) must use type-aware default values.
            is NativeTypeConstructor -> when (callee.typeName) {
                "Grid" -> evaluateGridConstruction(expr, callee, args, location)
                else -> callee.call(this, args, location)
            }

            // Built-in type constructor sentinel (non-native types)
            is KSBuiltinType -> {
                throw NotCallableError(callee, location)
            }

            // Bound methods routed explicitly (before generic Callable) so the
            // argument names survive into callMethod / callStructMethod.
            is BoundMethod ->
                callMethod(callee.receiver, callee.method, args, location, expr.arguments)
            is StructBoundMethod ->
                callStructMethod(callee.receiver, callee.method, args, location, expr.arguments)
            is ExtensionBoundMethod ->
                callExtension(callee.receiver, callee.method, args, location, expr.arguments)

            // Generic Callable dispatch (NativeCallable, lambdas, …): positional.
            is Callable -> callee.call(this, args, location)
            else -> {
                // Check if it's a function name
                if (expr.callee is IdentifierExpr) {
                    val name = (expr.callee as IdentifierExpr).name

                    // Check functions first
                    if (environment.isFunctionDefined(name)) {
                        val fn = environment.getFunction(name, location)
                        return callFunction(fn, args, location, expr.arguments)
                    }

                    // Check classes
                    classes[name]?.let { cls ->
                        return typeDecls.instantiateClass(cls, args, expr.arguments, location)
                    }

                    // Check structs
                    structs[name]?.let { struct ->
                        return typeDecls.instantiateStruct(struct, args, expr.arguments, location)
                    }
                }

                // Zero-arg property-style members: when a built-in member like
                // `str.isEmpty` is auto-invoked during member access (returning
                // the value directly), calling it with parens `str.isEmpty()`
                // should also work. The callee IS the result — return it.
                if (expr.callee is MemberAccessExpr && args.isEmpty()) {
                    return callee
                }

                throw NotCallableError(callee, location)
            }
        }
    }

    // ========================================================================
    // Infix Function Calls
    // ========================================================================

    /**
     * Evaluate an infix function call: `receiver name argument`.
     *
     * Resolves the method on the receiver's type, verifies the `infix` modifier,
     * and dispatches through the standard method-call path.
     *
     *     a add b  →  a.add(b)
     *
     * Supported receiver types:
     *   - KSObject (class instances): method lookup via klass.findMethod
     *   - KSStructInstance: method lookup via struct.findMethod
     *   - Built-in types: methods added with `extend`
     *
     * @throws RuntimeError if the method doesn't exist or isn't declared `infix`.
     * @throws NullPointerError if the receiver is nil.
     */
    private fun evaluateInfixCall(node: InfixCallExpr): Any? {
        val receiver = evaluate(node.receiver)
        val argument = evaluate(node.argument)
        val name = node.functionName
        val location = node.location

        if (receiver == null) {
            throw NullPointerError("Cannot call infix function '$name' on nil", location)
        }

        return when (receiver) {
            is KSObject -> {
                val method = receiver.klass.findMethod(name)
                    ?: throw RuntimeError(
                        "No function '$name' found on class '${receiver.klass.name}'",
                        location
                    )
                if (!method.declaration.isInfix) {
                    throw RuntimeError(
                        "Function '$name' on '${receiver.klass.name}' is not declared as 'infix'. " +
                                "Add the 'infix' modifier or use dot-call syntax: receiver.${name}(arg)",
                        location
                    )
                }
                callMethod(receiver, method, listOf(argument), location)
            }
            is KSStructInstance -> {
                val method = receiver.struct.findMethod(name)
                    ?: throw RuntimeError(
                        "No function '$name' found on struct '${receiver.struct.name}'",
                        location
                    )
                if (!method.declaration.isInfix) {
                    throw RuntimeError(
                        "Function '$name' on '${receiver.struct.name}' is not declared as 'infix'. " +
                                "Add the 'infix' modifier or use dot-call syntax: receiver.${name}(arg)",
                        location
                    )
                }
                callStructMethod(receiver, method, listOf(argument), location)
            }
            else -> {
                val typeName = ops.runtimeTypeName(receiver) ?: "Unknown"
                val method = findExtension(receiver, name)
                    ?: throw RuntimeError("Infix function '$name' is not supported on type '$typeName'", location)
                if (!method.declaration.isInfix) {
                    throw RuntimeError(
                        "Function '$name' on '$typeName' is not declared as 'infix'. " +
                                "Add the 'infix' modifier or use dot-call syntax: receiver.${name}(arg)",
                        location
                    )
                }
                callExtension(receiver, method, listOf(argument), location)
            }
        }
    }

    /**
     * Type-aware Grid construction for `Grid(w, h)`, `Grid<Int>(w, h)`,
     * and `Grid<T>(w, h, default = value)`.
     *
     * Called from [evaluateCall] when the callee is the Grid [NativeTypeConstructor],
     * because [NativeTypeConstructor.call] doesn't receive type arguments.
     *
     * Rules:
     *   - **Untyped** `Grid(w, h)` → fills with nil
     *   - **Nullable** `Grid<Int?>(w, h)` → fills with nil
     *   - **Non-nullable primitive** `Grid<Int>(w, h)` → fills with zero-value (0)
     *   - **Non-nullable non-primitive** `Grid<Version>(w, h)` → error, requires `default = ...`
     *   - **Explicit default** `Grid<Int>(w, h, default = 42)` → fills with 42
     *   - Untyped with default `Grid(w, h, default = 99)` → fills with 99
     */
    private fun evaluateGridConstruction(
        expr: CallExpr,
        callee: NativeTypeConstructor,
        args: List<Any?>,
        location: SourceLocation?
    ): Grid<Any?> {
        // --- Parse arguments: 2 positional (width, height), optional default ---
        // The default can be supplied as:
        //   - A named argument:        Grid<Int>(2, 2, default = 42)
        //   - A third positional arg:  Grid(2, 2, 42)
        // Named `default` is preferred for typed grids because a bare third
        // positional arg could be confused with a z-axis coordinate.

        val positionalArgs = mutableListOf<Any?>()
        var explicitDefault: Any? = null
        var hasExplicitDefault = false

        for ((index, argNode) in expr.arguments.withIndex()) {
            if (argNode.name == "default") {
                explicitDefault = args[index]
                hasExplicitDefault = true
            } else if (argNode.name != null) {
                throw RuntimeError(
                    "Grid() unknown named argument '${argNode.name}' (only 'default' is supported)",
                    location
                )
            } else {
                positionalArgs.add(args[index])
            }
        }

        // Third positional arg is treated as the default value
        if (positionalArgs.size == 3 && !hasExplicitDefault) {
            explicitDefault = positionalArgs.removeAt(2)
            hasExplicitDefault = true
        }

        if (positionalArgs.size != 2) {
            throw RuntimeError(
                "Grid() expects 2 positional arguments (width, height), got ${positionalArgs.size}",
                location
            )
        }
        val width = positionalArgs[0] as? Int
            ?: throw RuntimeError("Grid width must be Int, got ${positionalArgs[0]?.let { ops.runtimeTypeName(it) } ?: "nil"}", location)
        val height = positionalArgs[1] as? Int
            ?: throw RuntimeError("Grid height must be Int, got ${positionalArgs[1]?.let { ops.runtimeTypeName(it) } ?: "nil"}", location)

        // --- Untyped Grid: Grid(w, h) or Grid(w, h, default) ---
        if (expr.typeArgs.isEmpty()) {
            return if (hasExplicitDefault) {
                Grid<Any?>(width, height, Array(width * height) { explicitDefault }, explicitDefault?.javaClass, explicitDefault == null)
            } else {
                Grid.ofNulls<Any?>(width, height)
            }
        }

        // --- Typed Grid: Grid<T>(w, h) or Grid<T>(w, h, default = value) ---

        val typeRef = expr.typeArgs.first()
        val elementType = ops.resolveGridElementType(typeRef, location)
        val storedType = if (elementType == Any::class.java) null else elementType
        val nullable = typeRef.nullable || storedType == null

        if (nullable) {
            // Nullable type: default is nil
            return Grid<Any?>(width, height, Array(width * height) { null }, storedType, true)
        }

        // Non-nullable type: determine default value
        val defaultValue = if (hasExplicitDefault) {
            // Validate explicit default against the element type
            if (explicitDefault == null) {
                val typeName = ops.gridElementTypeName(elementType)
                throw RuntimeError(
                    "Grid<$typeName> cannot use nil as default (use Grid<$typeName?> for nullable)",
                    location
                )
            }
            if (!ops.isGridValueCompatible(explicitDefault, elementType)) {
                val actualType = ops.runtimeTypeName(explicitDefault) ?: explicitDefault.javaClass.simpleName
                val expectedType = ops.gridElementTypeName(elementType)
                throw RuntimeError(
                    "Grid<$expectedType> default value has incompatible type $actualType",
                    location
                )
            }
            explicitDefault
        } else {
            // Try built-in default for known primitives
            ops.defaultValueForGridType(elementType)
                ?: throw RuntimeError(
                    "Grid<${ops.gridElementTypeName(elementType)}> has no built-in default value; " +
                            "specify one with: Grid<${ops.gridElementTypeName(elementType)}>(width, height, default = value)",
                    location
                )
        }
        return Grid<Any?>(width, height, Array(width * height) { defaultValue }, storedType, false)
    }

    /**
     * Look up an identifier: a variable, function, the built-in `isMain`, a class,
     * enum or trait, then an imported name.
     *
     * In crate and module code the script's type registries are skipped (that code
     * sees only its own scopes, the host's bindings and its file's imports), and a
     * name that is private to another file of the crate is reported as such.
     *
     * `isMain` is true in the script being run (and at the REPL's top level) and
     * false in a script module's or crate file's code. It is decided by where the
     * code was written (its scope), not by who calls it: a function a module
     * defines sees false even when the script being run calls it.
     */
    private fun lookupIdentifier(expr: IdentifierExpr): Any? {
        val name = expr.name

        // First try as a variable
        if (environment.isDefined(name)) {
            return environment.get(name, expr.location)
        }

        // Then try as a function
        if (environment.isFunctionDefined(name)) {
            return environment.getFunction(name, expr.location)
        }

        // The script's type registries; crate and module code sees only its own scopes and imports
        val fileScope = environment.fileScope

        if (fileScope == null) {
            // Try as a class
            classes[name]?.let { return it }

            // Try as a struct
            structs[name]?.let { return it }

            // Try as an enum
            enums[name]?.let { return it }

            // Try as a trait
            traits[name]?.let { return it }
        }

        // If in a method context, try implicit 'this' property access
        if (environment.isDefined("this")) {
            val thisVal = environment.get("this")

            val thisObj = thisVal as? KSObject
            if (thisObj != null) {
                if (thisObj.hasProperty(name)) {
                    return thisObj.get(name, expr.location)
                }
                // Also check for methods
                thisObj.klass.findMethod(name)?.let { method ->
                    return BoundMethod(thisObj, method)
                }
            }

            val thisStruct = thisVal as? KSStructInstance
            if (thisStruct != null) {
                if (thisStruct.hasProperty(name)) {
                    return thisStruct.get(name, expr.location)
                }
                thisStruct.struct.findMethod(name)?.let { method ->
                    return StructBoundMethod(thisStruct, method)
                }
            }

            // In a method added to a built-in type: the type's other added methods
            if (thisVal != null) findExtension(thisVal, name)?.let { return ExtensionBoundMethod(thisVal, it) }
        }

        // The built-in isMain: true in the script being run, false in a module's or
        // crate's code (a class's own property of that name, above, comes first)
        if (name == IS_MAIN) return fileScope == null

        // The built-in concurrency functions: async, attempt, await, wait, scope, timeout, yield
        TaskBuiltins.find(name)?.let {
            if (runtime.concurrency) return it
            throw RuntimeError(
                "$name is not available here: this code must give its value at once, so it cannot wait or start tasks",
                expr.location
            )
        }

        // Try as a built-in type (String, Int, Bool, etc.)
        // Native type constructors take precedence over plain sentinels —
        // they provide both constructor calls and static member access.
        nativeTypes[name]?.let { return it }
        builtinTypes[name]?.let { return it }

        // Try imports (from `use` declarations)
        val imports = currentImports()
        if (imports.hasImports()) {
            val resolved = imports.resolve(name)
            if (resolved != null) {
                return resolvedImportToValue(resolved, expr.location)
            }
        }

        if (fileScope != null) crates.checkPrivateElsewhere(fileScope, name, expr.location)
        throw UndefinedNameError(name, NameKind.VARIABLE, expr.location)
    }

    /**
     * The imports in force where code is running: the crate file's own when
     * crate code runs, else the script's.
     */
    internal fun currentImports(): ImportRegistry = environment.fileScope?.imports ?: importRegistry

    /**
     * The KS type ([KSClass], [KSTrait], [KSStruct] or [KSEnum]) that [name] names
     * where code is running, or null: a type in scope, then (in a script) the type
     * registries, then the imports, so an alias (`use lab.assays.Bradford as B`)
     * names its type too. Supertypes, `extend` targets and `is` checks resolve
     * through here, so crate types work without being registered globally.
     *
     * @throws CrateError when crate code names a type private to another file
     */
    internal fun lookupType(name: String): Any? {
        if (environment.isDefined(name)) {
            val value = environment.get(name)
            if (value is KSClass || value is KSTrait || value is KSStruct || value is KSEnum) return value
        }
        val fileScope = environment.fileScope
        if (fileScope == null) {
            classes[name]?.let { return it }
            traits[name]?.let { return it }
            structs[name]?.let { return it }
            enums[name]?.let { return it }
        }
        val imports = currentImports()
        if (imports.hasImports()) {
            val value = imports.resolve(name)?.let { resolvedImportToValue(it, null) }
            if (value is KSClass || value is KSTrait || value is KSStruct || value is KSEnum) return value
        }
        if (fileScope != null) crates.checkPrivateElsewhere(fileScope, name, null)
        return null
    }

    /**
     * Convert a [ResolvedImport] to a runtime value for use in expressions.
     *
     * Maps import types to their runtime representations:
     * - JVM classes -> [JVMClassProxy] (used for construction and member access)
     * - JVM members -> the raw value
     * - JVM callables -> [JVMMethodProxy] (implements [Callable])
     * - KS types -> the existing KS type object (KSClass, KSStruct, etc.)
     * - KS static members -> the raw value
     * - Crate declarations and script module names -> their current value (read on every use)
     */
    private fun resolvedImportToValue(resolved: ResolvedImport, location: SourceLocation?): Any? {
        return when (resolved) {
            is ResolvedImport.JVMClass -> resolved.proxy
            is ResolvedImport.JVMMember -> resolved.value
            is ResolvedImport.JVMCallable -> resolved.callable
            is ResolvedImport.KsClass -> resolved.ksClass
            is ResolvedImport.KsStruct -> resolved.ksStruct
            is ResolvedImport.KsTrait -> resolved.ksTrait
            is ResolvedImport.KsEnum -> resolved.ksEnum
            is ResolvedImport.KsStaticMember -> resolved.value
            is ResolvedImport.CrateMember -> resolved.value
            is ResolvedImport.ModuleMember -> resolved.value
        }
    }

    // ========================================================================
    // Control Flow Statements
    // ========================================================================

    private fun evaluateReturn(stmt: ReturnStmt): Nothing {
        val value = stmt.value?.let { evaluate(it) }
        throw ReturnValue(value)
    }

    private fun evaluateFor(stmt: ForStmt): Any? {
        val iterableValue = evaluate(stmt.iterable)

        // Handle enum iteration: for Color { say it }
        val items: Iterable<Any?> = when (iterableValue) {
            is KSEnum -> iterableValue.constants.values
            else -> ops.toIterable(iterableValue, stmt.iterable.location)
        }

        val previousEnv = environment
        val varName = stmt.variable ?: "it"

        var iterations = 0L

        try {
            for (item in items) {
                if (runtime.maxLoopIterations > 0 && iterations >= runtime.maxLoopIterations) {
                    throw RuntimeError(
                        "Maximum loop iterations exceeded (${runtime.maxLoopIterations})",
                        stmt.location
                    )
                }
                iterations++
                tasks.loopCheckpoint()

                // A scope for each turn, so a lambda or a task made in the body keeps
                // this turn's value: for w in wells { async { measure(w) } }
                val turnEnv = previousEnv.child("for")
                turnEnv.define(varName, item, mutable = true)
                environment = turnEnv

                try {
                    evaluate(stmt.body)
                } catch (e: ContinueSignal) {
                    continue
                } catch (e: BreakSignal) {
                    break
                }
            }
        } finally {
            environment = previousEnv
        }

        return null
    }

    private fun evaluateWhile(stmt: WhileStmt): Any? {
        var iterations = 0L

        while (ops.isTruthy(evaluate(stmt.condition))) {
            if (runtime.maxLoopIterations > 0 && iterations >= runtime.maxLoopIterations) {
                throw RuntimeError(
                    "Maximum loop iterations exceeded (${runtime.maxLoopIterations})",
                    stmt.location
                )
            }
            iterations++
            tasks.loopCheckpoint()

            try {
                evaluate(stmt.body)
            } catch (e: ContinueSignal) {
                continue
            } catch (e: BreakSignal) {
                break
            }
        }

        return null
    }

    private fun evaluateThrow(stmt: ThrowStmt): Nothing {
        when (val value = evaluate(stmt.expression)) {
            is RuntimeError -> throw value                                   // rethrow (catch e { throw e })
            is Throwable -> throw RuntimeError(value.message ?: value.javaClass.simpleName, stmt.location, value)
            is String -> throw RuntimeError(value, stmt.location)
            else -> throw ThrownValue(value, ops.stringify(value), stmt.location)
        }
    }

    // ========================================================================
    // Control Flow Expressions
    // ========================================================================

    private fun evaluateIf(expr: IfExpr): Any? {
        val condition = evaluate(expr.condition)
        return if (ops.isTruthy(condition)) {
            evaluate(expr.thenBranch)
        } else {
            expr.elseBranch?.let { evaluate(it) }
        }
    }

    private fun evaluateWhen(expr: WhenExpr): Any? {
        val subject = expr.subject?.let { evaluate(it) }

        // Set enum context if subject is an enum constant
        val previousEnumContext = currentEnumContext
        if (subject is KSEnumConstant) {
            currentEnumContext = subject.enum
        } else if (subject is KSEnum) {
            currentEnumContext = subject
        }

        try {
            for (branch in expr.branches) {
                if (branch.isElse) {
                    return evaluate(branch.body)
                }

                for (matcher in branch.matchers) {
                    val matches = if (subject != null) {
                        matchesWithSubject(subject, matcher)
                    } else {
                        ops.isTruthy(evaluateMatcher(matcher))
                    }

                    if (matches) {
                        return evaluate(branch.body)
                    }
                }
            }

            throw NonExhaustiveWhenError(subject, expr.location)
        } finally {
            currentEnumContext = previousEnumContext
        }
    }

    private fun matchesWithSubject(subject: Any?, matcher: WhenMatcher): Boolean {
        return when (matcher) {
            is ExpressionMatcher -> ops.isEqual(subject, evaluate(matcher.expr))
            is TypeMatcher -> {
                val typeMatches = ops.checkType(subject, matcher.type)
                if (matcher.negated) !typeMatches else typeMatches
            }
            is InMatcher -> {
                val container = evaluate(matcher.expr)
                val contains = ops.checkContains(container, subject)
                if (matcher.negated) !contains else contains
            }
            is PatternMatcher -> {
                val pattern = evaluate(matcher.pattern)
                ops.matchesPattern(subject, pattern)
            }
            is DPECMatcher -> {
                // DPEC matching: .RED matches enum constant RED
                if (subject is KSEnumConstant) {
                    subject.name == matcher.name
                } else {
                    false
                }
            }
        }
    }

    private fun evaluateMatcher(matcher: WhenMatcher): Any? {
        return when (matcher) {
            is ExpressionMatcher -> evaluate(matcher.expr)
            else -> throw RuntimeError("Invalid matcher in condition-style when", matcher.location)
        }
    }

    /**
     * `try { } catch e: Type { } catch * { } finally { }`. The error object is
     * what `catch e` binds: the thrown value for `throw MyError(...)`, else the
     * error itself (a [RuntimeError]; `e.message`, `e.location`, `e.suggestion`,
     * `e.cause` through the host members). A typed clause takes the error when
     * [catchMatches] says so; clauses are tried in order; an unmatched error
     * propagates after `finally`.
     *
     * A host exception (Ki.Core's for units that don't fit, a Kotlin or Java
     * library's) is caught too: the clauses see it as a [RuntimeError] whose cause
     * it is. One that no clause takes goes on as itself, so the host sees no change.
     */
    private fun evaluateTry(expr: TryExpr): Any? {
        return try {
            evaluateBlock(expr.body)
        } catch (e: Exception) {
            if (isSignal(e)) throw e
            val error = e as? RuntimeError ?: hostError(e)
            for (catch in expr.catches) {
                val bound = catchMatches(error, catch) ?: continue
                val catchEnv = environment.child("catch")
                val previousEnv = environment

                if (catch.name != null) {
                    catchEnv.define(catch.name, bound, mutable = false)
                }

                environment = catchEnv
                try {
                    return evaluateBlock(catch.body)
                } finally {
                    environment = previousEnv
                }
            }
            throw e
        } finally {
            expr.finallyBlock?.let { evaluateBlock(it) }
        }
    }

    /** `return`, `break` and `continue` on their way out, or a host stopping the script: never a script's to catch. */
    private fun isSignal(e: Exception): Boolean =
        e is ReturnValue || e is BreakSignal || e is ContinueSignal ||
                e is InterruptedException || e is java.util.concurrent.CancellationException

    /** The error a `catch` sees for the host exception [e]: a [TypeError] for units that don't fit, else a [RuntimeError]. */
    private fun hostError(e: Exception): RuntimeError {
        // A KiException's message ends with its suggestion, which the new error adds again
        val suggestion = (e as? io.kixi.KiException)?.suggestion
        val message = (e.message ?: e.javaClass.simpleName).removeSuffix(" Suggestion: $suggestion")
        return when (e) {
            is io.kixi.uom.IncompatibleUnitsException, is io.kixi.uom.UndefinedUnitArithmeticException ->
                TypeError(message, suggestion = suggestion, cause = e)
            else -> RuntimeError(message, cause = e, suggestion = suggestion)
        }
    }

    /**
     * The value a [catch] clause binds for [error], or null when the clause does
     * not take it. Untyped and catch-all clauses take everything and bind the
     * error object ([ThrownValue.value] for a thrown value). A typed clause
     * matches a thrown value with the usual type check (`catch e: MyError`), and
     * an error by its class: the error's own class or a superclass, by simple or
     * qualified name (`DivisionByZeroError`, `RuntimeError`, `Exception`), or a
     * cause in its chain (`catch e: NumberFormatException` for a host call that
     * failed), which is then the bound value.
     */
    private fun catchMatches(error: RuntimeError, catch: CatchClause): Any? {
        val payload: Any? = if (error is ThrownValue) error.value else error
        val type = catch.type ?: return payload
        if (error is ThrownValue) return if (ops.checkType(payload, type)) payload else null
        var t: Throwable? = error
        while (t != null) {
            if (ops.throwableIs(t, type.name)) return t
            t = t.cause
        }
        return null
    }

    internal fun evaluateBlock(block: BlockExpr): Any? {
        val blockEnv = environment.child("block")
        val previousEnv = environment
        environment = blockEnv

        try {
            var result: Any? = null
            for (stmt in block.statements) {
                result = evaluate(stmt)
            }
            return result
        } finally {
            environment = previousEnv
        }
    }

    private fun evaluateTernary(expr: TernaryExpr): Any? {
        val condition = evaluate(expr.condition)
        return if (ops.isTruthy(condition)) {
            evaluate(expr.thenBranch)
        } else {
            evaluate(expr.elseBranch)
        }
    }

    // ========================================================================
    // Say Statement
    // ========================================================================

    private fun evaluateSay(stmt: SayStmt): Any? {
        val output = stmt.arguments.joinToString(" ") { arg ->
            ops.stringify(evaluate(arg.value))
        }

        val colorEnabled = runtime.colorOutput

        when (stmt.variant) {
            "error" -> runtime.errorWriter.println(ANSI.error(output, colorEnabled))
            "warn" -> runtime.outputWriter.println(ANSI.warn(output, colorEnabled))
            "note" -> runtime.outputWriter.println(ANSI.bold(output, colorEnabled))
            else -> runtime.outputWriter.println(output)
        }
        return null
    }

    companion object {
        /** The built-in name that says whether code is in the script being run. */
        internal const val IS_MAIN = "isMain"

        /** The built-in types `extend` can add methods to. */
        private val EXTENSIBLE_BUILTINS = setOf(
            "String", "Int", "Long", "Float", "Double", "Dec", "Bool", "Char", "List", "Map", "Range", "Regex",
            "MatchResult", "Quantity", "Measure", "Vector", "Version", "Grid", "Coordinate", "Blob", "NSID",
            "Call", "Tag", "Currency", "Email", "GeoPoint"
        )

        /**
         * The error for assigning the built-in `isMain` (`isMain = x`, `isMain++`)
         * where no variable of the script's own has that name. Defining one
         * (`let isMain = ...`, a parameter, a host binding) is allowed and
         * hides the built-in, as for any KS built-in.
         *
         * @param what What was tried: "assigned"
         */
        internal fun isMainError(what: String, location: SourceLocation?): RuntimeError = RuntimeError(
            "isMain is built in and cannot be $what",
            location,
            suggestion = "isMain is true in the script being run and false in a script module or crate; " +
                    "use another name for your own value"
        )
    }
}
