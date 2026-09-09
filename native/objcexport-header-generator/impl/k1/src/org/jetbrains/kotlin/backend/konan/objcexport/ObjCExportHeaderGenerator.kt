/*
 * Copyright 2010-2023 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.backend.konan.objcexport

import org.jetbrains.kotlin.K1Deprecation
import org.jetbrains.kotlin.backend.common.serialization.findSourceFile
import org.jetbrains.kotlin.backend.konan.InternalKotlinNativeApi
import org.jetbrains.kotlin.backend.konan.descriptors.getPackageFragments
import org.jetbrains.kotlin.backend.konan.descriptors.isInterface
import org.jetbrains.kotlin.builtins.KotlinBuiltIns
import org.jetbrains.kotlin.descriptors.CallableMemberDescriptor
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.ModuleDescriptor
import org.jetbrains.kotlin.descriptors.SourceFile
import org.jetbrains.kotlin.descriptors.konan.isNativeStdlib
import org.jetbrains.kotlin.resolve.scopes.MemberScope
import org.jetbrains.kotlin.resolve.scopes.DescriptorKindFilter
import org.jetbrains.kotlin.resolve.descriptorUtil.*
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.backend.konan.serialization.isFromCInteropLibrary

abstract class ObjCExportHeaderGenerator @InternalKotlinNativeApi constructor(
    val moduleDescriptors: List<ModuleDescriptor>,
    internal val mapper: ObjCExportMapper,
    val namer: ObjCExportNamer,
    val objcGenerics: Boolean,
    val objcExportBlockExplicitParameterNames: Boolean,
    problemCollector: ObjCExportProblemCollector,
    val objcExportOmitExtraClasses: Boolean = false,
) {
    private val moduleNames = moduleDescriptors.map { it.name }.toSet()
    private val stubs = mutableListOf<ObjCExportStub>()

    private val classForwardDeclarations = linkedSetOf<ObjCClassForwardDeclaration>()
    private val protocolForwardDeclarations = linkedSetOf<String>()
    private val extraClassesToTranslate = mutableSetOf<ClassDescriptor>()
    private val approvedExtraClassesToTranslate = mutableSetOf<ClassDescriptor>()
    private val requiredSuperClasses = mutableSetOf<FqName>()
    private val processedExtraClasses = mutableSetOf<ClassDescriptor>()

    private val superClassCache = mutableMapOf<ClassDescriptor, ClassDescriptor?>()

    private fun ClassDescriptor.getCachedSuperClassNotAny(): ClassDescriptor? {
        return if (superClassCache.containsKey(this)) {
            superClassCache[this]
        } else {
            val res = getSuperClassNotAny()
            superClassCache[this] = res
            res
        }
    }

    private val shouldTranslateExtraClassStaticCache = mutableMapOf<ClassDescriptor, Boolean>()
    private var isTranslatingPackageFragments = false
    private var currentlyTranslatingClass: ClassDescriptor? = null

    private val translator =
        ObjCExportTranslatorImpl(this, mapper, namer, problemCollector, objcGenerics, objcExportBlockExplicitParameterNames)

    private val generatedClasses = mutableSetOf<ClassDescriptor>()
    private val generatedClassFqNames = mutableSetOf<FqName>()
    private val extensions = mutableMapOf<ClassDescriptor, MutableList<CallableMemberDescriptor>>()
    private val extensionClassFqNames by lazy {
        extensions.keys.mapNotNull { it.fqNameOrNull() }.toSet()
    }
    private val topLevel = mutableMapOf<SourceFile, MutableList<CallableMemberDescriptor>>()

    open val shouldExportKDoc = false

    @InternalKotlinNativeApi
    fun buildHeader(): ObjCHeader = ObjCHeader(
        stubs = stubs,
        classForwardDeclarations = classForwardDeclarations.sortedBy { it.className }.toSet(),
        protocolForwardDeclarations = protocolForwardDeclarations.sortedBy { it }.toSet(),
        additionalImports = getAdditionalImports(),
    )

    fun build(): List<String> = buildHeader().render(shouldExportKDoc)

    @InternalKotlinNativeApi
    @Suppress("EXPOSED_FUNCTION_RETURN_TYPE")
    fun buildInterface(): ObjCExportedInterface {
        val headerLines = build()
        return ObjCExportedInterface(generatedClasses, extensions, topLevel, headerLines, namer, mapper)
    }

    fun getExportStubs(): ObjCExportedStubs =
        ObjCExportedStubs(
            classForwardDeclarations.sortedBy { it.className }.toSet(),
            protocolForwardDeclarations.sortedBy { it }.toSet(),
            stubs
        )

    protected open fun getAdditionalImports(): List<String> = emptyList()

    fun translateModule() {
        // TODO: make the translation order stable
        // to stabilize name mangling.
        translateBaseDeclarations()
        translateModuleDeclarations()
    }

    fun translateBaseDeclarations() {
        stubs += translator.generateBaseDeclarations()
    }

    fun translateModuleDeclarations() {
        translatePackageFragments()
        translateExtraClasses()
    }

    private fun translateClass(descriptor: ClassDescriptor) {
        if (mapper.shouldBeExposed(descriptor)) {
            if (descriptor.isInterface) {
                generateInterface(descriptor)
            } else {
                generateClass(descriptor)
            }
        } else if (mapper.shouldBeVisible(descriptor)) {
            stubs += if (descriptor.isInterface) {
                translator.translateUnexposedInterfaceAsUnavailableStub(descriptor)
            } else {
                translator.translateUnexposedClassAsUnavailableStub(descriptor)
            }
        }
    }

    /**
     * Recursively collect classes into [collector].
     * We need to do so because we want to make the order of declarations stable.
     */
    private fun MemberScope.collectClasses(collector: MutableCollection<ClassDescriptor>) {
        getContributedDescriptors(DescriptorKindFilter.CLASSIFIERS)
            .asSequence()
            .filterIsInstance<ClassDescriptor>()
            .forEach {
                collector += it
                // Avoid collecting nested declarations from unexposed classes.
                if (mapper.shouldBeExposed(it)) {
                    it.unsubstitutedMemberScope.collectClasses(collector)
                }
            }
    }

    private fun translatePackageFragments() {
        isTranslatingPackageFragments = true
        try {
            translatePackageFragmentsInternal()
        } finally {
            isTranslatingPackageFragments = false
        }
    }

    private fun translatePackageFragmentsInternal() {
        val packageFragments = moduleDescriptors
            .flatMap { it.getPackageFragments() }
            .makePackagesOrderStable()

        packageFragments.forEach { packageFragment ->
            packageFragment.getMemberScope().getContributedDescriptors(DescriptorKindFilter.CALLABLES)
                .asSequence()
                .filterIsInstance<CallableMemberDescriptor>()
                .filter { mapper.shouldBeExposed(it) }
                .forEach {
                    val classDescriptor = getClassIfCategory(it)
                    if (classDescriptor == null) {
                        topLevel.getOrPut(it.findSourceFile(), { mutableListOf() }) += it
                    } else {
                        // If a class is hidden from Objective-C API then it is meaningless
                        // to export its extensions.
                        if (!classDescriptor.isHiddenFromObjC()) {
                            extensions.getOrPut(classDescriptor, { mutableListOf() }) += it
                        }
                    }
                }
        }

        val classesToTranslate = mutableListOf<ClassDescriptor>()

        packageFragments.forEach { packageFragment ->
            packageFragment.getMemberScope().collectClasses(classesToTranslate)
        }

        classesToTranslate.forEach {
            if (mapper.shouldBeExposed(it)) {
                it.collectSuperClassesAndInterfaces(requiredSuperClasses)
            }
        }

        classesToTranslate.makeClassesOrderStable().forEach { translateClass(it) }

        extensions.makeCategoriesOrderStable().forEach { [classDescriptor, declarations] ->
            generateExtensions(classDescriptor, declarations)
        }

        topLevel.makeFilesOrderStable().forEach { [sourceFile, declarations] ->
            generateFile(sourceFile, declarations)
        }
    }

    /**
     * Translates additional classes referenced from the module's declarations, such as parameter types, return types,
     * thrown exception types, and underlying enum types.
     *
     * This is required for classes from dependencies to be exported correctly. However, we also currently rely on this
     * for a few edge cases, such as some inner classes. Sub classes may reject certain descriptors to be translated.
     * Some referenced descriptors may be translated early for ordering reasons.
     * @see shouldTranslateExtraClass
     * @see generateExtraClassEarly
     * @see generateExtraInterfaceEarly
     */
    private fun translateExtraClass(descriptor: ClassDescriptor) {
        if (!processedExtraClasses.add(descriptor)) return

        val subclasses = extraClassesToTranslate.filter { it.getCachedSuperClassNotAny() == descriptor }
        subclasses.forEach { translateExtraClass(it) }

        if (descriptor in approvedExtraClassesToTranslate || shouldTranslateExtraClass(descriptor)) {
            if (descriptor.isInterface) {
                generateInterface(descriptor)
            } else {
                generateClass(descriptor)
            }
        }
    }

    private fun translateExtraClasses() {
        while (extraClassesToTranslate.isNotEmpty()) {
            val descriptor = extraClassesToTranslate.first()
            extraClassesToTranslate -= descriptor

            translateExtraClass(descriptor)
        }
    }

    private fun generateFile(sourceFile: SourceFile, declarations: List<CallableMemberDescriptor>) {
        stubs.add(translator.translateFile(sourceFile, declarations))
    }

    private fun generateExtensions(classDescriptor: ClassDescriptor, declarations: List<CallableMemberDescriptor>) {
        stubs.add(translator.translateExtensions(classDescriptor, declarations))
    }

    @OptIn(K1Deprecation::class)
    internal fun ClassDescriptor.isStdlibException(): Boolean {
        val nameString = this.name.asString()
        return (nameString.endsWith("Exception") || nameString.endsWith("Error") || nameString == "Throwable") &&
                this.module.isNativeStdlib() &&
                this.isSubclassOf(this.builtIns.throwable)
    }

    private fun shouldTranslateExtraClassStatic(descriptor: ClassDescriptor, fqName: FqName?) = when {
        isCacheStatic(descriptor, fqName) ||
        (descriptor.annotations.hasAnnotation(FqName("kotlin.native.ObjCName")) && !objcExportOmitExtraClasses) ||
        (descriptor.containingDeclaration as? ClassDescriptor)?.let { shouldTranslateExtraClass(it) } == true ||
        fqName?.let { it in extensionClassFqNames } == true -> true
        else -> false
    }

    private fun isCacheStatic(descriptor: ClassDescriptor, fqName: FqName?) = shouldTranslateExtraClassStaticCache.getOrPut(descriptor) { 
        descriptor.module in moduleDescriptors ||
        KotlinBuiltIns.isArrayOrPrimitiveArray(descriptor) ||
        descriptor.isStdlibException() ||
        (currentlyTranslatingClass?.annotations?.hasAnnotation(FqName("kotlin.native.ObjCName")) == true && !objcExportOmitExtraClasses) ||
        fqName?.asString()?.let {
            it.startsWith("kotlin.native.") ||
            it.endsWith("Iterator")
        } == true
     }

    protected open fun shouldTranslateExtraClass(descriptor: ClassDescriptor): Boolean {
        val fqName = descriptor.fqNameOrNull()
        return shouldTranslateExtraClassStatic(descriptor, fqName) ||
            fqName?.let { it in requiredSuperClasses } == true ||
            descriptor.isFromCInteropLibrary()
    }


    internal fun generateExtraClassEarly(descriptor: ClassDescriptor) {
        if (shouldTranslateExtraClass(descriptor)) generateClass(descriptor)
    }

    internal fun generateExtraInterfaceEarly(descriptor: ClassDescriptor) {
        if (shouldTranslateExtraClass(descriptor)) generateInterface(descriptor)
    }

    internal fun ClassDescriptor.collectSuperClassesAndInterfaces(collector: MutableSet<FqName>) {
        val superClass = getCachedSuperClassNotAny()
        if (superClass != null) {
            val superFqName = superClass.fqNameOrNull()
            if (superFqName != null && collector.add(superFqName)) {
                superClass.collectSuperClassesAndInterfaces(collector)
            }
        }
        getSuperInterfaces().forEach { superInterface ->
            val interfaceFqName = superInterface.fqNameOrNull()
            if (interfaceFqName != null && collector.add(interfaceFqName)) {
                superInterface.collectSuperClassesAndInterfaces(collector)
            }
        }
    }


    private fun generateClass(descriptor: ClassDescriptor) {
        if (!generatedClasses.add(descriptor)) return
        currentlyTranslatingClass = descriptor
        try {
            val superClass = descriptor.getCachedSuperClassNotAny()
            if (superClass != null) {
                superClass.fqNameOrNull()?.let { requiredSuperClasses.add(it) }
            }
            descriptor.getSuperInterfaces().forEach { superInterface ->
                superInterface.fqNameOrNull()?.let { requiredSuperClasses.add(it) }
            }

            val translatedClass = translator.translateClass(descriptor)
            stubs.addAll(translatedClass.auxiliaryDeclarations)
            stubs.add(translatedClass.objCInterface)
        } finally {
            currentlyTranslatingClass = null
        }
    }

    private fun generateInterface(descriptor: ClassDescriptor) {
        if (!generatedClasses.add(descriptor)) return
        currentlyTranslatingClass = descriptor
        try {
            descriptor.getSuperInterfaces().forEach { superInterface ->
                superInterface.fqNameOrNull()?.let { requiredSuperClasses.add(it) }
            }

            val stub = translator.translateInterface(descriptor)
            stubs.add(stub)
        } finally {
            currentlyTranslatingClass = null
        }
    }

    internal fun requireClassOrInterface(descriptor: ClassDescriptor) {
        if (shouldTranslateExtraClass(descriptor) && descriptor !in generatedClasses) {
            approvedExtraClassesToTranslate += descriptor
            extraClassesToTranslate += descriptor
        }
    }

    internal fun referenceClass(forwardDeclaration: ObjCClassForwardDeclaration) {
        classForwardDeclarations += forwardDeclaration
    }

    internal fun referenceProtocol(objCName: String) {
        protocolForwardDeclarations += objCName
    }

    companion object {
        val foundationImports = listOf(
            "Foundation/NSArray.h",
            "Foundation/NSDictionary.h",
            "Foundation/NSError.h",
            "Foundation/NSObject.h",
            "Foundation/NSSet.h",
            "Foundation/NSString.h",
            "Foundation/NSValue.h"
        )

        private fun MutableList<String>.addImports(imports: Iterable<String>) {
            imports.forEach {
                add("#import <$it>")
            }
        }

        fun createInstance(
            moduleDescriptors: List<ModuleDescriptor>,
            mapper: ObjCExportMapper,
            namer: ObjCExportNamer,
            problemCollector: ObjCExportProblemCollector,
            objcGenerics: Boolean,
            objcExportBlockExplicitParameterNames: Boolean,
            shouldExportKDoc: Boolean,
            additionalImports: List<String>,
            objcExportOmitExtraClasses: Boolean = false,
        ): ObjCExportHeaderGenerator = ObjCExportHeaderGeneratorImpl(
            moduleDescriptors,
            mapper,
            namer,
            problemCollector,
            objcGenerics,
            objcExportBlockExplicitParameterNames,
            shouldExportKDoc,
            additionalImports,
            objcExportOmitExtraClasses
        )
    }
}
