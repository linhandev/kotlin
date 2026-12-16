/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.backend.konan

import kotlinx.cinterop.toKString
import llvm.*
import org.jetbrains.kotlin.backend.common.DisposableContext
import org.jetbrains.kotlin.backend.common.serialization.FingerprintHash
import org.jetbrains.kotlin.backend.common.serialization.Hash128Bits
import org.jetbrains.kotlin.backend.konan.driver.BasicNativeBackendPhaseContext
import org.jetbrains.kotlin.backend.konan.driver.NativeBackendPhaseContext
import org.jetbrains.kotlin.backend.konan.driver.utilities.LlvmIrHolder
import org.jetbrains.kotlin.backend.konan.llvm.*
import org.jetbrains.kotlin.backend.konan.llvm.runtime.RuntimeModule
import org.jetbrains.kotlin.backend.konan.llvm.runtime.RuntimeModulesConfig
import org.jetbrains.kotlin.backend.konan.objcexport.ObjCExport
import org.jetbrains.kotlin.backend.konan.serialization.CacheDeserializationStrategy
import org.jetbrains.kotlin.backend.konan.serialization.PartialCacheInfo
import org.jetbrains.kotlin.backend.konan.serialization.SerializedClassInfo
import org.jetbrains.kotlin.backend.konan.serialization.SerializedClassHierarchyRecord
import org.jetbrains.kotlin.backend.konan.serialization.SerializedEagerInitializedFile
import org.jetbrains.kotlin.backend.konan.serialization.SerializedInlineFunctionReference
import org.jetbrains.kotlin.backend.konan.serialization.SerializedObjCAdapter
import org.jetbrains.kotlin.backend.konan.serialization.SerializedRawValGetter
import org.jetbrains.kotlin.ir.IrDiagnosticReporter
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.konan.config.konanHome
import org.jetbrains.kotlin.util.PerformanceManager

internal class FileLowerState {
    private var functionReferenceCount = 0
    private var coroutineCount = 0
    private var cStubCount = 0

    fun getCoroutineImplUniqueName(function: IrFunction): String =
            "${function.name}COROUTINE\$${coroutineCount++}"

    fun getFunctionReferenceImplUniqueName(prefix: String) =
            "$prefix${functionReferenceCount++}"

    fun getCStubIndex() = cStubCount++
}

internal interface BitcodePostProcessingContext : NativeBackendPhaseContext, LlvmIrHolder {
    val targetTriple: String
    val llvmContext: LLVMContextRef
}

private fun BitcodePostProcessingContext.lazyTargetTriple() = lazy {
    LLVMGetTarget(llvmModule)!!.toKString()
}

internal class BitcodePostProcessingContextImpl private constructor(
        config: NativeSecondStageCompilationConfig,
        override val llvmModule: LLVMModuleRef,
        override val llvmContext: LLVMContextRef,
        state: NativeGenerationState?,
) : BitcodePostProcessingContext, BasicNativeBackendPhaseContext(config) {
    constructor(
            config: NativeSecondStageCompilationConfig,
            llvmModule: LLVMModuleRef,
            llvmContext: LLVMContextRef,
    ) : this(config, llvmModule, llvmContext, null)

    constructor(state: NativeGenerationState) : this(state.config, state.llvmModule, state.llvmContext, state)

    override val targetTriple by if (state == null) lazyTargetTriple() else lazyOf(state.targetTriple)
    private val fragmentPerformanceManager = state?.performanceManager
    private val ownedResources = state?.detachLlvmResources()

    override val performanceManager: PerformanceManager?
        get() = if (ownedResources == null) super.performanceManager else fragmentPerformanceManager

    override fun dispose() {
        ownedResources?.dispose()
    }
}

internal class NativeGenerationState(
        config: NativeSecondStageCompilationConfig,
        // TODO: Get rid of this property completely once transition to the dynamic driver is complete.
        //  It will reduce code coupling and make it easier to create NativeGenerationState instances.
        val context: NativeBackendContext,
        val cacheInfo: PartialCacheInfo?,
        val dependenciesTracker: DependenciesTracker,
        val llvmModuleSpecification: LlvmModuleSpecification,
        val outputFiles: OutputFiles,
        val llvmModuleName: String,
        override val performanceManager: PerformanceManager?,
) : BasicNativeBackendPhaseContext(config), NativeLoweringContext by context, LlvmIrHolder, BitcodePostProcessingContext {
    val cacheDeserializationStrategy: CacheDeserializationStrategy?
        get() = cacheInfo?.strategy

    val outputFile = outputFiles.mainFileName

    var klibHash: FingerprintHash = FingerprintHash(Hash128Bits(0U, 0U))

    val inlineFunctionBodies = mutableListOf<SerializedInlineFunctionReference>()
    val classInfos = mutableListOf<SerializedClassInfo>()
    val eagerInitializedFiles = mutableListOf<SerializedEagerInitializedFile>()
    val rawValGetters = mutableListOf<SerializedRawValGetter>()
    // KT-89121: `@BindClassToObjCName` adapters of the library being cached, for the final binary to use them.
    val objCAdapters = mutableListOf<SerializedObjCAdapter>()
    var classHierarchy: List<SerializedClassHierarchyRecord> = emptyList()
    var coroutinesLivenessAnalysisPhasePerformed = false

    lateinit var fileLowerState: FileLowerState

    val producedLlvmModuleContainsStdlib = llvmModuleSpecification.containsModule(context.irLinker.getBuiltInsModule())

    internal val runtimeModulesConfig = RuntimeModulesConfig(config)

    private val runtimeDelegate = lazy { Runtime(this, llvmContext, runtimeModulesConfig.absolutePathFor(RuntimeModule.COMPILER_INTERFACE)) }
    private val llvmDelegate = lazy { CodegenLlvmHelpers(this, LLVMModuleCreateWithNameInContext(llvmModuleName, llvmContext)!!) }
    private val debugInfoDelegate = lazy { DebugInfo(this) }

    override val llvmContext = run {
        loadLLVMStubs(config.configuration.konanHome)
        LLVMContextCreate()!!
    }
    val runtime by runtimeDelegate
    val llvm by llvmDelegate
    val debugInfo by debugInfoDelegate
    val cStubsManager = CStubsManager(config.target, this)
    lateinit var llvmDeclarations: LlvmDeclarations

    val virtualFunctionTrampolines = mutableMapOf<IrSimpleFunction, LlvmFunction>()

    val bindClassToObjCNameClassAdapters = mutableMapOf<String, ConstPointer>()
    val bindClassToObjCNameInterfaceAdapters = mutableMapOf<String, ConstPointer>()

    lateinit var objCExport: ObjCExport

    fun hasDebugInfo() = debugInfoDelegate.isInitialized()

    private var ownsLlvmResources = true

    // Both NativeGenerationState and Context could be used for logging purposes.
    // Unfortunately, only NativeGenerationState is used as a PhaseContext, so logging in Context
    // will do nothing. Workaround that by setting inVerbosePhase of "parent" context.
    //
    // A proper solution would be decoupling of logging, error reporting, etc. into a separate (PhaseEnvironment?) object.
    override var inVerbosePhase: Boolean
        get() = super.inVerbosePhase
        set(value) {
            super.inVerbosePhase = value
            context.inVerbosePhase = value
        }

    override fun log(message: String) {
        super<BasicNativeBackendPhaseContext>.log(message)
    }

    override val diagnosticReporter: IrDiagnosticReporter
        get() = super.diagnosticReporter

    override val config: NativeSecondStageCompilationConfig
        get() = super.config

    fun detachBitcode(): BitcodePostProcessingContext {
        check(ownsLlvmResources)
        return BitcodePostProcessingContextImpl(this)
    }

    fun detachLlvmResources(): DisposableContext {
        check(ownsLlvmResources)
        val resources = LlvmResources(this)
        ownsLlvmResources = false
        return resources
    }

    override fun dispose() {
        if (!ownsLlvmResources) return
        detachLlvmResources().dispose()
    }

    private class LlvmResources(state: NativeGenerationState) : DisposableContext {
        private val context = state.llvmContext
        private val module = if (state.llvmDelegate.isInitialized()) state.llvmModule else null
        private val diBuilder = if (state.hasDebugInfo()) state.debugInfo.builder else null
        private val targetData = if (state.runtimeDelegate.isInitialized()) state.runtime.targetData else null
        private val runtimeModule = if (state.runtimeDelegate.isInitialized()) state.runtime.llvmModule else null
        private var disposed = false

        override fun dispose() {
            if (disposed) return
            diBuilder?.let { LLVMDisposeDIBuilder(it) }
            module?.let { LLVMDisposeModule(it) }
            targetData?.let { LLVMDisposeTargetData(it) }
            runtimeModule?.let { LLVMDisposeModule(it) }
            LLVMContextDispose(context)
            disposed = true
        }
    }

    override val llvmModule: LLVMModuleRef
        get() = llvm.module

    override val targetTriple by lazyTargetTriple()
}
