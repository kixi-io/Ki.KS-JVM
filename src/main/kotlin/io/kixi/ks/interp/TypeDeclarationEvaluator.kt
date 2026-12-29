package io.kixi.ks.interp

import io.kixi.NSID
import io.kixi.ks.*
import io.kixi.ks.parser.*

/**
 * Type declaration evaluator for the KS interpreter.
 *
 * Handles evaluation of all type-system declarations and related operations:
 *
 * - **Classes**: declaration, static member initialization, instantiation,
 *   superclass body property inheritance
 * - **Traits**: declaration, super-trait resolution
 * - **Structs**: declaration, static members, instantiation, method calls
 * - **Enums**: declaration, constant initialization, DPEC resolution
 * - **Extensions**: `extend` blocks for classes, structs, and traits
 * - **Static blocks**: top-level and nested static member processing
 * - **Lang blocks**: `lang KD { ... }` DSL evaluation
 * - **Reflection**: `x::class` evaluation
 * - **Use declarations**: import delegation to [ImportRegistry]
 * - **Validation**: trait conformance checking for classes and structs
 *
 * Follows the same delegation pattern as the Parser's sub-parsers — holds a
 * reference to the parent [Interpreter] for access to shared state and the
 * core evaluate() method.
 *
 * @param interp Reference to the parent [Interpreter] for state access.
 */
class TypeDeclarationEvaluator(internal val interp: Interpreter) {

    // Convenience accessors for frequently used interpreter state
    private inline val ops get() = interp.ops

    // ========================================================================
    // Class Declarations & Instantiation
    // ========================================================================

    /**
     * True while crate or script module code runs: its types stay in its own scopes
     * and are not entered in the interpreter's (script) type registries, so crates
     * and modules never leak names into scripts or clash with each other.
     */
    private val inCrate: Boolean get() = interp.environment.fileScope != null

    /**
     * Declares a class: resolves its supertypes where it is declared
     * ([Interpreter.lookupType]: scope, then registries, then imports), checks trait
     * conformance, initializes its static members and binds it in the current
     * scope. A script's class is also entered in the type registries; a crate's is
     * not (see [inCrate]).
     */
    internal fun evaluateClassDecl(decl: ClassDecl): Any? {
        // Resolve the supertypes where the class is declared (scope, registries, imports)
        val superTypes = decl.superTypes.map { interp.lookupType(it.name) }

        // The superclass, if the first supertype is a class
        val superclass: KSClass? = superTypes.firstOrNull() as? KSClass

        // Resolve traits
        val implementedTraits = superTypes.filterIsInstance<KSTrait>()

        // Create class
        val ksClass = KSClass(decl, superclass, implementedTraits, interp.environment)
        if (!inCrate) interp.classes[decl.name] = ksClass

        // Warn if class declares members that shadow reserved reflection properties
        ops.warnReservedMemberNames(decl.name, decl.members, decl.constructorParams, decl.location)

        // Validate trait conformance
        val missingMethods = mutableListOf<String>()
        for (trait in ksClass.traits) {
            for (methodName in trait.abstractMethodNames()) {
                val found = ksClass.findMethod(methodName)
                if (found == null || found.declaration.body == null) {
                    missingMethods.add("${trait.name}.${methodName}")
                }
            }
        }
        if (missingMethods.isNotEmpty()) {
            throw RuntimeError(
                "Class '${ksClass.name}' does not implement required trait methods: ${missingMethods.joinToString(", ")}",
                ksClass.location
            )
        }

        // Validate trait conformance: every abstract method must be implemented
        // (by the class's own methods or inherited from superclass)
        validateClassTraitConformance(ksClass)

        // Initialize static members
        initializeStaticMembers(ksClass, decl.members)

        // Make class available in environment
        interp.environment.define(decl.name, ksClass, mutable = false, location = decl.location)

        return null
    }

    private fun initializeStaticMembers(ksClass: KSClass, members: List<Node>) {
        val staticEnv = ksClass.staticEnvironment()
        val previousEnv = interp.environment
        interp.environment = staticEnv

        try {
            for (member in members) {
                when (member) {
                    is StaticBlock -> {
                        for (staticMember in member.members) {
                            when (staticMember) {
                                is VarDecl -> {
                                    val value = staticMember.initializer?.let { interp.evaluate(it) }
                                    // Check null safety for non-nullable static variable types
                                    ops.checkNullSafety(staticMember.name, value, staticMember.typeAnnotation, staticMember.location)
                                    ops.checkTypeCompatibility(staticMember.name, value, staticMember.typeAnnotation, staticMember.location)
                                    staticEnv.define(
                                        staticMember.name,
                                        value,
                                        staticMember.mutable,
                                        staticMember.typeAnnotation,
                                        staticMember.constraint,
                                        staticMember.location
                                    )
                                }
                                is FunDecl -> {
                                    val fn = KSFunction(staticMember, staticEnv)
                                    staticEnv.defineFunction(staticMember.name, fn, staticMember.location)
                                }
                                else -> { /* ignore */ }
                            }
                        }
                    }
                    else -> { /* instance members handled during instantiation */ }
                }
            }
        } finally {
            interp.environment = previousEnv
        }
    }

    /**
     * Create a new instance of a class. Constructor defaults and body property
     * initializers are evaluated in the scope each class was declared in (with
     * `this` bound), not the caller's, so a crate class built from a script still
     * sees its crate's declarations.
     */
    internal fun instantiateClass(
        ksClass: KSClass,
        args: List<Any?>,
        argNodes: List<Argument>,
        location: SourceLocation?
    ): KSObject {
        val obj = KSObject(ksClass)

        // Bind constructor parameters to properties
        val params = ksClass.constructorParams

        // Resolve arguments (named + positional + defaults) via the shared
        // binder, so constructors and calls share one set of rules — including
        // rejection of unknown named arguments. Constructor params are adapted
        // to Parameter for the resolution (only name + default are consulted).
        val resolved = interp.resolveArguments(
            params.map { Parameter(it.name, it.type, it.defaultValue, it.constraint, it.location) },
            argNodes, args, ksClass.name, location, ksClass.closure
        )

        for ((i, param) in params.withIndex()) {
            val value = resolved[i]

            // Check null safety for non-nullable constructor parameter types
            ops.checkNullSafety(param.name, value, param.type, location)
            ops.checkTypeCompatibility(param.name, value, param.type, location)

            // Check constraint
            if (param.constraint != null && value != null) {
                ops.checkConstraint(param.name, value, param.constraint, location)
            }

            // If param has binding (var/let), create a property
            if (param.binding != null) {
                obj.initProperty(param.name, value, param.binding == BindingType.VAR)
            }
        }

        // Initialize instance properties from class body (including superclasses).
        // Each class's initializers run in the scope it was declared in, with
        // `this` bound, so a crate class constructed from a script still sees its
        // crate's declarations.
        val previousEnv = interp.environment

        try {
            // Initialize superclass body properties first (walk up chain)
            initSuperclassBodyProperties(ksClass.superclass, obj, location)

            interp.environment = instanceScope(ksClass.closure, ksClass.name, obj, location)

            // Then current class body properties
            for (property in ksClass.getInstanceProperties()) {
                val value = property.initializer?.let { interp.evaluate(it) }
                // Check null safety for non-nullable property types
                ops.checkNullSafety(property.name, value, property.typeAnnotation, property.location)
                ops.checkTypeCompatibility(property.name, value, property.typeAnnotation, property.location)
                if (property.constraint != null && value != null) {
                    ops.checkConstraint(property.name, value, property.constraint, property.location)
                }
                obj.initProperty(property.name, value, property.mutable)
            }
        } finally {
            interp.environment = previousEnv
        }

        return obj
    }

    /**
     * Recursively initialize body-declared instance properties from superclasses.
     *
     * Walks the superclass chain from the root ancestor downward, initializing
     * each superclass's body-declared `var`/`let` properties on the instance.
     * This ensures that a subclass inherits its parent's instance properties.
     *
     * Properties are only initialized if they haven't already been set (this
     * prevents a grandparent property from being overwritten by repeated init).
     *
     * Note: Constructor parameters with `var`/`let` binding are handled separately
     * during constructor argument processing. This method only handles properties
     * declared in the class body (e.g., `var greeting = "Hello"`).
     *
     * Each superclass's initializers run in the scope that superclass was declared
     * in; the caller restores the interpreter's scope.
     *
     * @param superclass The superclass to process, or null to stop recursion
     * @param obj The instance being constructed
     * @param location The construction site, for the `this` binding
     */
    private fun initSuperclassBodyProperties(superclass: KSClass?, obj: KSObject, location: SourceLocation?) {
        if (superclass == null) return

        // Process grandparent first (so properties initialize top-down)
        initSuperclassBodyProperties(superclass.superclass, obj, location)

        // Initialize this superclass's body-declared properties, in its own scope
        interp.environment = instanceScope(superclass.closure, superclass.name, obj, location)
        for (property in superclass.getInstanceProperties()) {
            if (!obj.hasProperty(property.name)) {
                val value = property.initializer?.let { interp.evaluate(it) }
                // Check null safety for non-nullable property types
                ops.checkNullSafety(property.name, value, property.typeAnnotation, property.location)
                ops.checkTypeCompatibility(property.name, value, property.typeAnnotation, property.location)
                if (property.constraint != null && value != null) {
                    ops.checkConstraint(property.name, value, property.constraint, property.location)
                }
                obj.initProperty(property.name, value, property.mutable)
            }
        }
    }

    /**
     * The scope a type's instance property initializers run in: below [closure],
     * where the type was declared, with `this` bound to [instance].
     */
    private fun instanceScope(closure: Environment, typeName: String, instance: Any, location: SourceLocation?): Environment {
        val scope = closure.child("instance:$typeName")
        scope.define("this", instance, mutable = false, location = location)
        return scope
    }

    // ========================================================================
    // Trait Declarations
    // ========================================================================

    /**
     * Declares a trait, resolving its super-traits where it is declared, and binds
     * it in the current scope (and, for a script, the trait registry).
     */
    internal fun evaluateTraitDecl(decl: TraitDecl): Any? {
        // Resolve super traits
        val superTraits = decl.superTraits.mapNotNull { typeRef ->
            interp.lookupType(typeRef.name) as? KSTrait
        }

        val ksTrait = KSTrait(decl, superTraits, interp.environment)
        if (!inCrate) interp.traits[decl.name] = ksTrait

        // Make trait available in environment
        interp.environment.define(decl.name, ksTrait, mutable = false, location = decl.location)

        return null
    }

    // ========================================================================
    // Struct Declarations & Instantiation
    // ========================================================================

    /**
     * Declares a struct, resolving its traits where it is declared (a class among
     * them is an error), and binds it in the current scope (and, for a script, the
     * struct registry).
     */
    internal fun evaluateStructDecl(decl: StructDecl): Any? {
        // Resolve traits (structs can only implement traits, no superclass)
        val implementedTraits = decl.traits.mapNotNull { typeRef ->
            when (val type = interp.lookupType(typeRef.name)) {
                is KSTrait -> type
                // Structs can't extend classes
                is KSClass -> throw RuntimeError(
                    "Struct '${decl.name}' cannot extend class '${typeRef.name}'. Structs can only implement traits.",
                    decl.location
                )
                else -> null
            }
        }

        val ksStruct = KSStruct(decl, implementedTraits, interp.environment)
        if (!inCrate) interp.structs[decl.name] = ksStruct

        // Warn if struct declares members that shadow reserved reflection properties
        ops.warnReservedMemberNames(decl.name, decl.members, decl.constructorParams, decl.location)

        // Validate trait conformance: every abstract method must be implemented
        validateStructTraitConformance(ksStruct)

        // Initialize static members
        initializeStructStaticMembers(ksStruct, decl.members)

        // Make struct available in environment
        interp.environment.define(decl.name, ksStruct, mutable = false, location = decl.location)

        return null
    }

    private fun initializeStructStaticMembers(ksStruct: KSStruct, members: List<Node>) {
        val staticEnv = ksStruct.staticEnvironment()
        val previousEnv = interp.environment
        interp.environment = staticEnv

        try {
            for (member in members) {
                when (member) {
                    is StaticBlock -> {
                        for (staticMember in member.members) {
                            when (staticMember) {
                                is VarDecl -> {
                                    val value = staticMember.initializer?.let { interp.evaluate(it) }
                                    // Check null safety for non-nullable static variable types
                                    ops.checkNullSafety(staticMember.name, value, staticMember.typeAnnotation, staticMember.location)
                                    ops.checkTypeCompatibility(staticMember.name, value, staticMember.typeAnnotation, staticMember.location)
                                    staticEnv.define(
                                        staticMember.name, value, staticMember.mutable,
                                        staticMember.typeAnnotation, staticMember.constraint,
                                        staticMember.location
                                    )
                                }
                                is FunDecl -> {
                                    val fn = KSFunction(staticMember, staticEnv)
                                    staticEnv.defineFunction(staticMember.name, fn, staticMember.location)
                                }
                                else -> {}
                            }
                        }
                    }
                    else -> {}
                }
            }
        } finally {
            interp.environment = previousEnv
        }
    }

    /**
     * Create a new instance of a struct. Constructor defaults and body property
     * initializers are evaluated in the scope the struct was declared in.
     */
    internal fun instantiateStruct(
        ksStruct: KSStruct,
        args: List<Any?>,
        argNodes: List<Argument>,
        location: SourceLocation?
    ): KSStructInstance {
        val instance = KSStructInstance(ksStruct)

        val params = ksStruct.constructorParams

        // Resolve arguments (named + positional + defaults) via the shared
        // binder, so constructors and calls share one set of rules — including
        // rejection of unknown named arguments. Constructor params are adapted
        // to Parameter for the resolution (only name + default are consulted).
        val resolved = interp.resolveArguments(
            params.map { Parameter(it.name, it.type, it.defaultValue, it.constraint, it.location) },
            argNodes, args, ksStruct.name, location, ksStruct.closure
        )

        for ((i, param) in params.withIndex()) {
            val value = resolved[i]

            // Check null safety for non-nullable constructor parameter types
            ops.checkNullSafety(param.name, value, param.type, location)
            ops.checkTypeCompatibility(param.name, value, param.type, location)

            // Check constraint
            if (param.constraint != null && value != null) {
                ops.checkConstraint(param.name, value, param.constraint, location)
            }

            // If param has binding (var/let), create a property
            if (param.binding != null) {
                instance.initProperty(param.name, value, param.binding == BindingType.VAR)
            }
        }

        // Initialize instance properties from struct body, in the scope the struct was declared in
        val previousEnv = interp.environment
        interp.environment = instanceScope(ksStruct.closure, ksStruct.name, instance, location)

        try {
            for (property in ksStruct.getInstanceProperties()) {
                val value = property.initializer?.let { interp.evaluate(it) }
                // Check null safety for non-nullable property types
                ops.checkNullSafety(property.name, value, property.typeAnnotation, property.location)
                ops.checkTypeCompatibility(property.name, value, property.typeAnnotation, property.location)
                if (property.constraint != null && value != null) {
                    ops.checkConstraint(property.name, value, property.constraint, property.location)
                }
                instance.initProperty(property.name, value, property.mutable)
            }
        } finally {
            interp.environment = previousEnv
        }

        return instance
    }

    /**
     * Call a method on a struct instance with proper `this` binding. Default values
     * of its parameters are evaluated in the method's own scope.
     */
    internal fun callStructMethod(
        receiver: KSStructInstance,
        method: KSFunction,
        arguments: List<Any?>,
        location: SourceLocation?,
        argNodes: List<Argument> = emptyList()
    ): Any? {
        if (interp.runtime.maxRecursionDepth > 0 && interp.recursionDepth >= interp.runtime.maxRecursionDepth) {
            throw RuntimeError("Maximum recursion depth exceeded (${interp.runtime.maxRecursionDepth})", location)
        }

        val params = method.params
        if (arguments.size < method.requiredArity) {
            throw ArityError(method.name, method.requiredArity, arguments.size, location)
        }
        if (arguments.size > method.totalArity) {
            throw ArityError(method.name, method.totalArity, arguments.size, location)
        }

        val methodEnv = method.closure.child("method:${method.name}")
        methodEnv.define("this", receiver, mutable = false, location = location)

        val resolved = interp.resolveArguments(params, argNodes, arguments, method.name, location, method.closure)
        for (i in params.indices) {
            val param = params[i]
            val value = ops.copyIfStruct(resolved[i])

            // Check null safety for non-nullable parameter types
            ops.checkNullSafety(param.name, value, param.type, location)
            ops.checkTypeCompatibility(param.name, value, param.type, location)

            if (param.constraint != null && value != null) {
                ops.checkConstraint(param.name, value, param.constraint, param.location)
            }

            methodEnv.define(param.name, value, mutable = true, param.type, param.constraint, param.location)
        }

        val previousEnv = interp.environment
        interp.environment = methodEnv
        interp.recursionDepth++

        try {
            val body = method.declaration.body
                ?: throw RuntimeError("Cannot call abstract method '${method.name}'", location)

            return if (method.isSingleExpr) {
                interp.evaluate(body)
            } else {
                try {
                    interp.evaluate(body)
                    // Last expression value is implicitly returned
                } catch (ret: ReturnValue) {
                    ret.value
                }
            }.let { interp.checkReturnType(method, it, location) }
        } finally {
            interp.recursionDepth--
            interp.environment = previousEnv
        }
    }

    // ========================================================================
    // Trait Conformance Validation
    // ========================================================================

    /**
     * Validate that a class implements all abstract methods required by its traits.
     *
     * Checks the class's own methods and methods inherited from the superclass chain.
     * A concrete method (one with a body) from ANY point in the superclass chain
     * satisfies the trait requirement. Default implementations in the trait itself
     * also satisfy the requirement.
     *
     * Mirrors [validateStructTraitConformance] for classes.
     */
    private fun validateClassTraitConformance(ksClass: KSClass) {
        val missingMethods = mutableListOf<String>()

        for (trait in ksClass.traits) {
            for (methodName in trait.abstractMethodNames()) {
                val found = ksClass.findMethod(methodName)
                if (found == null || found.declaration.body == null) {
                    missingMethods.add("${trait.name}.${methodName}")
                }
            }
        }

        if (missingMethods.isNotEmpty()) {
            throw RuntimeError(
                "Class '${ksClass.name}' does not implement required trait methods: ${missingMethods.joinToString(", ")}",
                ksClass.location
            )
        }
    }

    /**
     * Validate that a struct implements all abstract methods required by its traits.
     *
     * An abstract method is one with no body in the trait. If a trait provides a
     * default implementation (body present), the struct is not required to override it.
     */
    private fun validateStructTraitConformance(ksStruct: KSStruct) {
        val missingMethods = mutableListOf<String>()

        for (trait in ksStruct.traits) {
            for (methodName in trait.abstractMethodNames()) {
                // findMethod checks struct's own methods first, then falls back to traits.
                // We need to verify the struct provides a concrete implementation --
                // not just that the trait's own abstract declaration is reachable.
                val found = ksStruct.findMethod(methodName)
                if (found == null || found.declaration.body == null) {
                    missingMethods.add("${trait.name}.${methodName}")
                }
            }
        }

        if (missingMethods.isNotEmpty()) {
            throw RuntimeError(
                "Struct '${ksStruct.name}' does not implement required trait methods: ${missingMethods.joinToString(", ")}",
                ksStruct.location
            )
        }
    }

    // ========================================================================
    // Enum Declarations
    // ========================================================================

    /**
     * Declares an enum: its constants and members, bound in the current scope. A
     * script's enum is entered in the enum registry; a crate's or module's is
     * recorded with its crate or module, for `.CONSTANT` resolution.
     */
    internal fun evaluateEnumDecl(decl: EnumDecl): Any? {
        val ksEnum = KSEnum(decl, interp.environment)
        val fileScope = interp.environment.fileScope
        if (fileScope == null) interp.enums[decl.name] = ksEnum
        else interp.crates.registerEnum(fileScope.owner, ksEnum)

        // Initialize enum constants
        for ((index, constant) in decl.constants.withIndex()) {
            val enumValue = when {
                // Constructor-style: OK(200, "OK")
                constant.arguments.isNotEmpty() -> {
                    val args = constant.arguments.map { interp.evaluate(it.value) }
                    KSEnumConstant(ksEnum, constant.name, index, args)
                }
                // Value-style: Apple = 1
                constant.value != null -> {
                    val value = interp.evaluate(constant.value)
                    KSEnumConstant(ksEnum, constant.name, index, listOf(value))
                }
                // Simple: RED
                else -> {
                    KSEnumConstant(ksEnum, constant.name, index, emptyList())
                }
            }
            ksEnum.addConstant(constant.name, enumValue)
        }

        // Initialize static members
        for (member in decl.members) {
            when (member) {
                is FunDecl -> {
                    val fn = KSFunction(member, interp.environment)
                    ksEnum.staticMembers.defineFunction(member.name, fn, member.location)
                }
                is VarDecl -> {
                    val value = member.initializer?.let { interp.evaluate(it) }
                    ksEnum.staticMembers.define(
                        member.name,
                        value,
                        member.mutable,
                        member.typeAnnotation,
                        member.constraint,
                        member.location
                    )
                }
                is StaticBlock -> {
                    val previousEnv = interp.environment
                    interp.environment = ksEnum.staticMembers
                    try {
                        for (staticMember in member.members) {
                            interp.evaluate(staticMember)
                        }
                    } finally {
                        interp.environment = previousEnv
                    }
                }
                else -> { /* ignore */ }
            }
        }

        // Make enum available in environment
        interp.environment.define(decl.name, ksEnum, mutable = false, location = decl.location)

        return null
    }

    // ========================================================================
    // DPEC - Dot-Prefixed Enum Constant
    // ========================================================================

    /**
     * Evaluate a DPEC expression like `.RED` or `.SUCCESS`.
     *
     * Resolution order:
     * 1. Current enum context (from when expression subject)
     * 2. Infer from assignment target type annotation
     * 3. Search all enums for a matching constant: the script's (not from crate or
     *    module code), then those of loaded crates and modules, the running one's first
     */
    internal fun evaluateDPEC(expr: DPECExpr): Any? {
        val constantName = expr.name

        // First, check current enum context (set during when evaluation)
        interp.currentEnumContext?.let { enum ->
            enum.getConstant(constantName)?.let { return it }
        }

        // Search all enums for the constant
        val fileScope = interp.environment.fileScope
        if (fileScope == null) {
            for ((_, enum) in interp.enums) {
                enum.getConstant(constantName)?.let { return it }
            }
        }
        interp.crates.enumConstant(constantName, fileScope?.owner)?.let { return it }

        throw UndefinedNameError(constantName, NameKind.ENUM_CONSTANT, expr.location)
    }

    // ========================================================================
    // Use Declarations (Imports)
    // ========================================================================

    /**
     * Evaluate a `use` (import) declaration.
     *
     * Delegates to [ImportRegistry] which handles:
     * - Direct imports (eager resolution)
     * - Flat wildcards (lazy, `.*`)
     * - Tree wildcards (lazy with subpackage scanning, `.**`)
     * - Static member imports (e.g. `use Version.parse`)
     * - KS type imports (class, struct, trait, enum)
     * - JVM class imports (when hostLang=true)
     * - Crate declarations and namespaces (see [Crate])
     *
     * In crate code the `use` goes into the crate file's own imports, and the
     * script's type registries are not consulted (crate code never sees them).
     *
     * @throws ImportError if a direct import cannot be resolved
     */
    internal fun evaluateUseDecl(decl: UseDecl): Any? {
        val registry = interp.currentImports()
        val script = registry.owner == null
        registry.processUseDecl(
            decl,
            ksClasses = if (script) interp.classes else emptyMap(),
            ksStructs = if (script) interp.structs else emptyMap(),
            ksTraits = if (script) interp.traits else emptyMap(),
            ksEnums = if (script) interp.enums else emptyMap()
        )
        return null
    }

    // ========================================================================
    // Extend Declarations
    // ========================================================================

    /**
     * Applies `extend Type { ... }` (or `extend trait Name { ... }`): adds the
     * methods to the class, struct or trait the name stands for where the `extend`
     * is written ([Interpreter.lookupType]), so a crate type imported by a script
     * can be extended too. The name of a built-in type (`extend String { ... }`)
     * adds the methods to that type's values, for this interpreter only.
     */
    internal fun evaluateExtendDecl(decl: ExtendDecl): Any? {
        val targetName = decl.target.name

        val target = interp.lookupType(targetName)

        if (decl.isTraitExtension) {
            // extend trait Foo { fun bar() = ... }
            val trait = target as? KSTrait
                ?: throw RuntimeError("Cannot extend unknown trait '$targetName'", decl.location)

            for (member in decl.members) {
                when (member) {
                    is FunDecl -> {
                        val fn = KSFunction(member, interp.environment)
                        trait.addMethod(member.name, fn)
                    }
                    else -> throw RuntimeError(
                        "Trait extensions can only contain methods",
                        decl.location
                    )
                }
            }
        } else {
            // extend Point { fun distance() = ... }
            // Resolve target: class, struct, or trait
            val ksClass = target as? KSClass
            val ksStruct = target as? KSStruct

            val builtin = target == null && interp.isExtensibleBuiltin(targetName)

            if (ksClass == null && ksStruct == null && !builtin) {
                throw RuntimeError("Cannot extend unknown type '$targetName'", decl.location)
            }
            if (builtin && (decl.target.typeArgs.isNotEmpty() || decl.target.nullable)) {
                throw RuntimeError(
                    "Extend the type itself: extend $targetName { ... }, without type arguments or '?'",
                    decl.location
                )
            }

            for (member in decl.members) {
                when (member) {
                    is FunDecl -> {
                        val fn = KSFunction(member, interp.environment)
                        when {
                            ksClass != null -> ksClass.addMethod(member.name, fn)
                            ksStruct != null -> ksStruct.addMethod(member.name, fn)
                            else -> interp.addExtension(targetName, fn)
                        }
                    }
                    is VarDecl -> throw RuntimeError(
                        "Extension properties are not yet supported. Use extension methods instead.",
                        member.location
                    )
                    else -> throw RuntimeError(
                        "Unsupported member in extension block",
                        decl.location
                    )
                }
            }
        }

        if (interp.runtime.debugMode) {
            val kind = if (decl.isTraitExtension) "trait " else ""
            interp.runtime.outputWriter.println("[DEBUG] extend $kind$targetName with ${decl.members.size} members")
        }

        return null
    }

    // ========================================================================
    // Static Blocks
    // ========================================================================

    internal fun evaluateStaticBlock(block: StaticBlock): Any? {
        // Static blocks are processed during class/enum declaration
        // If encountered at top level, evaluate as a regular block
        for (member in block.members) {
            interp.evaluate(member)
        }
        return null
    }

    // ========================================================================
    // Lang Block (DSL)
    // ========================================================================

    /**
     * Evaluate a lang block expression. `lang KD` is read by Ki.KD's `KDLanguage`
     * exactly as a KD file is, with the block's `$x`, `${expr}` and `$(expr)` values
     * put in where they stand (and their text inside strings):
     *
     *     lang KD {
     *         book "The Hobbit" author="Tolkien" readers=$n
     *         book "Dune" author="Herbert"
     *     }
     *
     * It returns a Tag if there's a single root tag, or a root Tag named "root"
     * wrapping multiple tags as children (as KD.read() does).
     */
    internal fun evaluateLangBlock(expr: LangBlockExpr): Any? = evaluateEmbeddedLanguage(expr)

    /**
     * Evaluates `lang Name { ... }`: the block's interpolations are evaluated here,
     * in order, and the text and values are passed to the
     * `io.kixi.lang.EmbeddedLanguage` called Name (Ki.Core): Ki.KD's `KDLanguage`
     * for KD, any other found by registration or through ServiceLoader. An
     * `io.kixi.lang.EmbeddedLanguageException` is reported at its position in the
     * block.
     */
    private fun evaluateEmbeddedLanguage(expr: LangBlockExpr): Any? {
        val body = expr.text ?: throw RuntimeError("Unsupported DSL language: '${expr.language}'", expr.location)
        val kd = expr.language.equals("KD", ignoreCase = true)
        val language = (if (kd) io.kixi.kd.KDLanguage else io.kixi.lang.EmbeddedLanguages.find(expr.language))
            ?: throw RuntimeError(
                "No embedded language '${expr.language}' is available",
                expr.location,
                suggestion = io.kixi.lang.EmbeddedLanguages.names().let {
                    if (it.isEmpty()) "Add a library that provides it (an io.kixi.lang.EmbeddedLanguage) to the classpath"
                    else "Available: KD, " + it.joinToString()
                },
            )
        val values = LinkedHashMap<String, Any?>()
        for (interpolation in expr.interpolations) values[interpolation.key] = interp.evaluate(interpolation.expr)
        try {
            val source = io.kixi.lang.EmbeddedSource(body.text, body.location.line, body.location.column, body.location.file)
            // KD puts a value into a string as KS prints it ("Dr. $last").
            return if (kd) io.kixi.kd.KDLanguage.evaluate(source, values) { ops.stringify(it) }
            else language.evaluate(source, values)
        } catch (e: io.kixi.lang.EmbeddedLanguageException) {
            val at = if (e.offset >= 0) body.locationOf(e.offset) else expr.location
            throw RuntimeError("${language.name}: ${e.reason}", at, e)
        }
    }

    // ========================================================================
    // Reflection
    // ========================================================================

    /**
     * Evaluate a reflection expression like `x::class`.
     */
    internal fun evaluateReflection(expr: ReflectionExpr): Any? {
        val value = interp.evaluate(expr.expr)

        return when (expr.member) {
            "class" -> ops.getKSType(value)
            else -> throw RuntimeError("Unknown reflection member: '${expr.member}'", expr.location)
        }
    }
}