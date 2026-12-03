/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.lightTree

import com.intellij.lang.LighterASTNode
import com.intellij.util.diff.FlyweightCapableTreeStructure
import org.jetbrains.kotlin.CoreEnvironmentDeprecation
import org.jetbrains.kotlin.KtNodeTypes
import org.jetbrains.kotlin.cli.create
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.parsing.KotlinLightParser
import org.jetbrains.kotlin.syntax.LightTreeParseTreeKind
import org.jetbrains.kotlin.test.testFramework.runWithDisposable
import org.jetbrains.kotlin.util.getChildren
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LightTreeHeaderModeParsingTest {

    @Test
    fun testPrunesNonInlineFunctionBlocksAndExpressions(): Unit = withEnvironment {
        val code = """
            fun explicitBlock(): String {
                val x = "nested { brace } and ${'$'}{1 + 2}"
                return x
            }
            fun implicitUnitBlock() {
                println("hello")
            }
            fun explicitExpr(): Int = run {
                val a = 1
                a + 2
            } + when (1) {
                1 -> 10
                else -> 20
            }
            interface I {
                fun defaultFun(): Int { return 1 }
                fun defaultExpr(): Int = 1
                fun abstractFun(): Int
            }
        """.trimIndent()

        val tree = parseHeaderMode(code)

        val explicitBlock = findDeclaration(tree, KtNodeTypes.FUN, "explicitBlock")
        val explicitBlockBody = explicitBlock.childOfType(tree, KtNodeTypes.BLOCK)
        assertNotNull(explicitBlockBody)
        assertTrue(explicitBlockBody!!.getChildren(tree).isEmpty(), "Expected collapsed BLOCK for explicitBlock")

        val implicitUnit = findDeclaration(tree, KtNodeTypes.FUN, "implicitUnitBlock")
        val implicitUnitBody = implicitUnit.childOfType(tree, KtNodeTypes.BLOCK)
        assertNotNull(implicitUnitBody)
        assertTrue(implicitUnitBody!!.getChildren(tree).isEmpty(), "Expected collapsed BLOCK for implicitUnitBlock")

        val explicitExpr = findDeclaration(tree, KtNodeTypes.FUN, "explicitExpr")
        val collapsedExpr = explicitExpr.childOfType(tree, KtNodeTypes.NULL)
        assertNotNull(collapsedExpr, "Expected discarded expression body collapsed to NULL marker")
        assertTrue(collapsedExpr!!.getChildren(tree).isEmpty())

        val iface = findDeclaration(tree, KtNodeTypes.CLASS, "I")
        val ifaceBody = iface.childOfType(tree, KtNodeTypes.CLASS_BODY)!!
        val defaultFun = findDeclaration(tree, KtNodeTypes.FUN, "defaultFun", ifaceBody)
        assertNotNull(defaultFun.childOfType(tree, KtNodeTypes.BLOCK))
        assertTrue(defaultFun.childOfType(tree, KtNodeTypes.BLOCK)!!.getChildren(tree).isEmpty())

        val defaultExpr = findDeclaration(tree, KtNodeTypes.FUN, "defaultExpr", ifaceBody)
        assertNotNull(defaultExpr.childOfType(tree, KtNodeTypes.NULL))

        val abstractFun = findDeclaration(tree, KtNodeTypes.FUN, "abstractFun", ifaceBody)
        assertNull(abstractFun.childOfType(tree, KtNodeTypes.BLOCK))
        assertNull(abstractFun.childOfType(tree, KtNodeTypes.NULL))
    }

    @Test
    fun testPreservesInlineImplicitConstAndNestedBodies(): Unit = withEnvironment {
        val code = """
            inline fun inlineFun(): String {
                class Local {
                    init { val a = 1 }
                    constructor(x: Int) : this() { val b = x }
                    fun helper(): Int { return 1 }
                }
                return Local(1).helper().toString()
            }
            fun implicitExpr() = 1 + 2
            const val CONST_VAL: Int = 1 + 2
            val implicitProp = run { 1 + 2 }
            val explicitProp: Int = run { 1 + 2 }
            val delegatedProp: String by lazy { "ok" }
            val backingFieldProp: Any
                field = mutableListOf(1, 2)
        """.trimIndent()

        val tree = parseHeaderMode(code)

        val inlineFun = findDeclaration(tree, KtNodeTypes.FUN, "inlineFun")
        val inlineBody = inlineFun.childOfType(tree, KtNodeTypes.BLOCK)!!
        assertTrue(inlineBody.getChildren(tree).isNotEmpty(), "inline fun body must not be collapsed")
        val localClass = findDeclaration(tree, KtNodeTypes.CLASS, "Local", inlineBody)
        val localClassBody = localClass.childOfType(tree, KtNodeTypes.CLASS_BODY)!!
        val localInit = localClassBody.childOfType(tree, KtNodeTypes.CLASS_INITIALIZER)!!
        assertTrue(localInit.childOfType(tree, KtNodeTypes.BLOCK)!!.getChildren(tree).isNotEmpty(), "init inside inline fun must not be collapsed")
        val localHelper = findDeclaration(tree, KtNodeTypes.FUN, "helper", localClassBody)
        assertTrue(localHelper.childOfType(tree, KtNodeTypes.BLOCK)!!.getChildren(tree).isNotEmpty(), "helper inside inline fun must not be collapsed")

        val implicitExpr = findDeclaration(tree, KtNodeTypes.FUN, "implicitExpr")
        assertNotNull(implicitExpr.childOfType(tree, KtNodeTypes.BINARY_EXPRESSION))

        val constVal = findDeclaration(tree, KtNodeTypes.PROPERTY, "CONST_VAL")
        assertNotNull(constVal.childOfType(tree, KtNodeTypes.BINARY_EXPRESSION))

        val implicitProp = findDeclaration(tree, KtNodeTypes.PROPERTY, "implicitProp")
        assertNotNull(implicitProp.childOfType(tree, KtNodeTypes.CALL_EXPRESSION))

        val explicitProp = findDeclaration(tree, KtNodeTypes.PROPERTY, "explicitProp")
        assertNull(explicitProp.childOfType(tree, KtNodeTypes.CALL_EXPRESSION), "explicit non-const property initializer should be pruned")

        val delegatedProp = findDeclaration(tree, KtNodeTypes.PROPERTY, "delegatedProp")
        val delegate = delegatedProp.childOfType(tree, KtNodeTypes.PROPERTY_DELEGATE)!!
        assertNotNull(delegate.childOfType(tree, KtNodeTypes.CALL_EXPRESSION))

        val backingFieldProp = findDeclaration(tree, KtNodeTypes.PROPERTY, "backingFieldProp")
        val backingField = backingFieldProp.childOfType(tree, KtNodeTypes.BACKING_FIELD)!!
        assertNotNull(backingField.childOfType(tree, KtNodeTypes.CALL_EXPRESSION))
    }

    @Test
    fun testPropertyAccessorsAndKeepPropertyBodiesFlag(): Unit = withEnvironment {
        val code = """
            var explicitVar: Int = 1 + 2
                get() { return field + 1 }
                set(value) { field = value }
            val implicitGetterProp
                get() = 1 + 2
            inline val inlineProp: Int
                get() { return 42 }
            val inlineAccessorProp: Int
                inline get() { return 42 }
        """.trimIndent()

        // Normal header mode: prunes explicitVar initializer & non-inline accessors, keeps implicit & inline accessors
        val normalTree = parseHeaderMode(code, keepPropertyBodies = false)
        val explicitVar = findDeclaration(normalTree, KtNodeTypes.PROPERTY, "explicitVar")
        assertNull(explicitVar.childOfType(normalTree, KtNodeTypes.BINARY_EXPRESSION))
        val accessors = explicitVar.childrenOfType(normalTree, KtNodeTypes.PROPERTY_ACCESSOR)
        assertEquals(2, accessors.size)
        for (accessor in accessors) {
            val block = accessor.childOfType(normalTree, KtNodeTypes.BLOCK)
            assertNotNull(block, "Custom accessor must retain BLOCK node so it is not treated as default")
            assertTrue(block!!.getChildren(normalTree).isEmpty())
        }

        val implicitGetter = findDeclaration(normalTree, KtNodeTypes.PROPERTY, "implicitGetterProp")
            .childOfType(normalTree, KtNodeTypes.PROPERTY_ACCESSOR)!!
        assertNotNull(implicitGetter.childOfType(normalTree, KtNodeTypes.BINARY_EXPRESSION))

        val inlinePropGetter = findDeclaration(normalTree, KtNodeTypes.PROPERTY, "inlineProp")
            .childOfType(normalTree, KtNodeTypes.PROPERTY_ACCESSOR)!!
        assertTrue(inlinePropGetter.childOfType(normalTree, KtNodeTypes.BLOCK)!!.getChildren(normalTree).isNotEmpty())

        val inlineAccessorGetter = findDeclaration(normalTree, KtNodeTypes.PROPERTY, "inlineAccessorProp")
            .childOfType(normalTree, KtNodeTypes.PROPERTY_ACCESSOR)!!
        assertTrue(inlineAccessorGetter.childOfType(normalTree, KtNodeTypes.BLOCK)!!.getChildren(normalTree).isNotEmpty())

        // KAPT mode (keepPropertyBodies = true): preserves explicitVar initializer & accessors
        val kaptTree = parseHeaderMode(code, keepPropertyBodies = true)
        val kaptVar = findDeclaration(kaptTree, KtNodeTypes.PROPERTY, "explicitVar")
        assertNotNull(kaptVar.childOfType(kaptTree, KtNodeTypes.BINARY_EXPRESSION))
        for (accessor in kaptVar.childrenOfType(kaptTree, KtNodeTypes.PROPERTY_ACCESSOR)) {
            assertTrue(accessor.childOfType(kaptTree, KtNodeTypes.BLOCK)!!.getChildren(kaptTree).isNotEmpty())
        }
    }

    @Test
    fun testContractsPreservedAndRestOfBlockPruned(): Unit = withEnvironment {
        val code = """
            fun legacyContract(x: Any?): Boolean {
                contract {
                    returns(true) implies (x != null)
                }
                val skipped = 1 + 2
                return x != null
            }
            fun qualifiedContract(x: Any?): Boolean {
                kotlin.contracts.contract {
                    returns(true) implies (x != null)
                }
                return x != null
            }
            fun annotatedContract(x: Any?): Boolean {
                @OptIn(ExperimentalContracts::class)
                contract {
                    returns(true) implies (x != null)
                }
                return x != null
            }
            fun headerContract(x: Any?): Boolean contract [returns(true) implies (x != null)] {
                val skipped = 1
                return x != null
            }
        """.trimIndent()

        val tree = parseHeaderMode(code)

        for (name in listOf("legacyContract", "qualifiedContract", "annotatedContract")) {
            val fn = findDeclaration(tree, KtNodeTypes.FUN, name)
            val block = fn.childOfType(tree, KtNodeTypes.BLOCK)!!
            val children = block.getChildren(tree)
            assertTrue(children.isNotEmpty(), "$name must keep first statement for contract extraction")
            // The remaining statements (`val skipped = ...`, `return ...`) must be collapsed, not parsed as PROPERTY / RETURN
            assertNull(block.childOfType(tree, KtNodeTypes.PROPERTY), "$name must prune statements after contract")
            assertNull(block.childOfType(tree, KtNodeTypes.RETURN), "$name must prune return after contract")
        }

        val headerContract = findDeclaration(tree, KtNodeTypes.FUN, "headerContract")
        assertNotNull(headerContract.childOfType(tree, KtNodeTypes.CONTRACT_EFFECT_LIST))
        assertTrue(headerContract.childOfType(tree, KtNodeTypes.BLOCK)!!.getChildren(tree).isEmpty())
    }

    @Test
    fun testInitSecondaryCtorSuperCallAndEnumArgsPruned(): Unit = withEnvironment {
        val code = """
            open class Base(x: Int)
            @Target(AnnotationTarget.CLASS)
            annotation class Ann(val x: Int = 1 + 2)
            @Ann(10 + 20)
            class Child(a: Int) : Base(a + 1) {
                init {
                    val x = a + 2
                }
                constructor() : this(1 + 2) {
                    val y = 3
                }
            }
            enum class E(val v: Int) {
                A(1 + 2) {
                    override fun f(): Int { return 1 }
                };
                abstract fun f(): Int
            }
        """.trimIndent()

        val tree = parseHeaderMode(code)

        // Annotation default value and annotation arguments MUST NOT be pruned
        val ann = findDeclaration(tree, KtNodeTypes.CLASS, "Ann")
        val annParam = ann.childOfType(tree, KtNodeTypes.PRIMARY_CONSTRUCTOR)!!
            .childOfType(tree, KtNodeTypes.VALUE_PARAMETER_LIST)!!
            .childOfType(tree, KtNodeTypes.VALUE_PARAMETER)!!
        assertNotNull(annParam.childOfType(tree, KtNodeTypes.BINARY_EXPRESSION), "Annotation default value must be preserved")

        val child = findDeclaration(tree, KtNodeTypes.CLASS, "Child")
        val annEntry = child.childOfType(tree, KtNodeTypes.MODIFIER_LIST)!!
            .childOfType(tree, KtNodeTypes.ANNOTATION_ENTRY)!!
        val annArgs = annEntry.childOfType(tree, KtNodeTypes.VALUE_ARGUMENT_LIST)!!
        assertTrue(annArgs.getChildren(tree).isNotEmpty(), "Annotation arguments must not be collapsed")

        // Supertype call args collapsed
        val superCall = child.childOfType(tree, KtNodeTypes.SUPER_TYPE_LIST)!!
            .childOfType(tree, KtNodeTypes.SUPER_TYPE_CALL_ENTRY)!!
        assertTrue(superCall.childOfType(tree, KtNodeTypes.VALUE_ARGUMENT_LIST)!!.getChildren(tree).isEmpty())

        // init and secondary ctor body & delegation args collapsed
        val childBody = child.childOfType(tree, KtNodeTypes.CLASS_BODY)!!
        assertTrue(childBody.childOfType(tree, KtNodeTypes.CLASS_INITIALIZER)!!.childOfType(tree, KtNodeTypes.BLOCK)!!.getChildren(tree).isEmpty())
        val secondaryCtor = childBody.childOfType(tree, KtNodeTypes.SECONDARY_CONSTRUCTOR)!!
        val delegationCall = secondaryCtor.childOfType(tree, KtNodeTypes.CONSTRUCTOR_DELEGATION_CALL)!!
        assertTrue(delegationCall.childOfType(tree, KtNodeTypes.VALUE_ARGUMENT_LIST)!!.getChildren(tree).isEmpty())
        assertTrue(secondaryCtor.childOfType(tree, KtNodeTypes.BLOCK)!!.getChildren(tree).isEmpty())

        // Enum entry args collapsed, but enum entry class body preserved with its method body collapsed
        val enumClass = findDeclaration(tree, KtNodeTypes.CLASS, "E")
        val enumEntry = enumClass.childOfType(tree, KtNodeTypes.CLASS_BODY)!!
            .childOfType(tree, KtNodeTypes.ENUM_ENTRY)!!
        val enumInitArgs = enumEntry.childOfType(tree, KtNodeTypes.INITIALIZER_LIST)!!
            .childOfType(tree, KtNodeTypes.SUPER_TYPE_CALL_ENTRY)!!
            .childOfType(tree, KtNodeTypes.VALUE_ARGUMENT_LIST)!!
        assertTrue(enumInitArgs.getChildren(tree).isEmpty())
        val enumEntryBody = enumEntry.childOfType(tree, KtNodeTypes.CLASS_BODY)!!
        val enumMethod = findDeclaration(tree, KtNodeTypes.FUN, "f", enumEntryBody)
        assertTrue(enumMethod.childOfType(tree, KtNodeTypes.BLOCK)!!.getChildren(tree).isEmpty())
    }

    @Test
    fun testUnclosedBraceReportsSyntaxError(): Unit = withEnvironment {
        val errors = mutableListOf<KotlinLightParser.SyntaxErrorType>()
        KotlinLightParser.buildLightTree(
            "fun broken() { val x = 1",
            isScript = false,
            errorListener = { _, type -> errors += type },
            headerMode = true,
        )
        assertTrue(KotlinLightParser.SyntaxErrorType.Syntax in errors, "Expected syntax error for unclosed brace")
    }

    @Test
    fun testScriptBodyIsNotPruned(): Unit = withEnvironment {
        val code = """
            val x: Int = 1 + 2
            println(x)
        """.trimIndent()
        val tree = KotlinLightParser.buildLightTree(
            code,
            isScript = true,
            errorListener = null,
            headerMode = true,
        )
        val script = tree.root.childOfType(tree, KtNodeTypes.SCRIPT)!!
        val scriptBlock = script.childOfType(tree, KtNodeTypes.BLOCK)!!
        val prop = findDeclaration(tree, KtNodeTypes.PROPERTY, "x", scriptBlock)
        assertNotNull(prop.childOfType(tree, KtNodeTypes.BINARY_EXPRESSION))
        assertNotNull(scriptBlock.childOfType(tree, KtNodeTypes.SCRIPT_INITIALIZER))
    }

    private fun parseHeaderMode(
        code: String,
        keepPropertyBodies: Boolean = false,
    ): FlyweightCapableTreeStructure<LighterASTNode> {
        val errors = mutableListOf<String>()
        val tree = KotlinLightParser.buildLightTree(
            code,
            isScript = false,
            errorListener = { node, type -> errors += "$type: $node" },
            headerMode = true,
            keepPropertyBodies = keepPropertyBodies,
        )
        assertTrue(errors.isEmpty(), "Unexpected syntax errors: $errors")
        return tree
    }

    private fun findDeclaration(
        tree: FlyweightCapableTreeStructure<LighterASTNode>,
        nodeType: com.intellij.psi.tree.IElementType,
        name: String,
        parent: LighterASTNode = tree.root,
    ): LighterASTNode {
        return parent.childrenOfType(tree, nodeType).first { decl ->
            decl.getChildren(tree).any { it.tokenType == KtTokens.IDENTIFIER && it.toString() == name }
        }
    }

    private fun LighterASTNode.childOfType(
        tree: FlyweightCapableTreeStructure<LighterASTNode>,
        type: com.intellij.psi.tree.IElementType,
    ): LighterASTNode? = getChildren(tree).firstOrNull { it.tokenType == type }

    private fun LighterASTNode.childrenOfType(
        tree: FlyweightCapableTreeStructure<LighterASTNode>,
        type: com.intellij.psi.tree.IElementType,
    ): List<LighterASTNode> = getChildren(tree).filter { it.tokenType == type }

    private fun withEnvironment(block: () -> Unit) {
        runWithDisposable { testRootDisposable ->
            @OptIn(CoreEnvironmentDeprecation::class)
            KotlinCoreEnvironment.create(testRootDisposable, CompilerConfiguration.create(parseTreeKind = LightTreeParseTreeKind))
            block()
        }
    }
}
