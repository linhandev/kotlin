/*
 * Copyright 2010-2026 JetBrains s.r.o. Use of this source code is governed by the Apache 2.0 license
 * that can be found in the LICENSE file.
 */
package org.jetbrains.kotlin.backend.konan.llvm

import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

/** 只观察原路径；嵌套调用只计次数，耗时计入最外层，避免重复相加。 */
internal object LayoutQueryTiming {
    @PublishedApi internal val directory = System.getenv("KN_LAYOUT_TIMING_DIR")
    @PublishedApi internal class State {
        val calls = LongArray(SIZE)
        val timedCounts = LongArray(SIZE)
        val nanos = LongArray(SIZE)
        var depth = 0
        var misses = 0L
    }
    @PublishedApi internal const val SIZE = 39
    private val states = ConcurrentLinkedQueue<State>()
    @PublishedApi internal val local = ThreadLocal.withInitial { State().also { states.add(it) } }
    @Volatile private var blackhole = 1L
    private val labels = arrayOf(
        "ir/ClassLayoutBuilder.kt:275:LLVMABIAlignmentOfType",
        "ir/ClassLayoutBuilder.kt:278:LLVMABISizeOfType",
        "ir/ClassLayoutBuilder.kt:470:LLVMStoreSizeOfType",
        "llvm/CodeGenerator.kt:425:LLVMSizeOfTypeInBits",
        "llvm/CodeGenerator.kt:489:LLVMSizeOfTypeInBits",
        "llvm/CodeGenerator.kt:516:LLVMSizeOfTypeInBits",
        "llvm/CodeGenerator.kt:535:LLVMSizeOfTypeInBits",
        "llvm/CodeGenerator.kt:613:LLVMStoreSizeOfType",
        "llvm/ContextUtils.kt:629:LLVMSizeOfTypeInBits",
        "llvm/DebugUtils.kt:155:LLVMSizeOfTypeInBits",
        "llvm/DebugUtils.kt:158:LLVMSizeOfTypeInBits",
        "llvm/DebugUtils.kt:241:LLVMSizeOfTypeInBits",
        "llvm/IntrinsicGenerator.kt:70:LLVMSizeOfTypeInBits",
        "llvm/IntrinsicGenerator.kt:541:LLVMSizeOfTypeInBits",
        "llvm/IntrinsicGenerator.kt:542:LLVMSizeOfTypeInBits",
        "llvm/LlvmDeclarations.kt:94:LLVMABIAlignmentOfType",
        "llvm/LlvmDeclarations.kt:102:LLVMStoreSizeOfType",
        "llvm/LlvmDeclarations.kt:123:LLVMOffsetOfElement",
        "llvm/LlvmDeclarations.kt:125:LLVMABIAlignmentOfType",
        "llvm/LlvmDeclarations.kt:127:LLVMABISizeOfType",
        "llvm/LlvmDeclarations.kt:240:LLVMStoreSizeOfType",
        "llvm/LlvmDeclarations.kt:310:LLVMOffsetOfElement",
        "llvm/LlvmDeclarations.kt:405:LLVMOffsetOfElement",
        "llvm/RTTIGenerator.kt:194:LLVMABISizeOfType",
        "llvm/RTTIGenerator.kt:195:LLVMStoreSizeOfType",
        "llvm/RTTIGenerator.kt:280:LLVMOffsetOfElement",
        "llvm/RTTIGenerator.kt:444:LLVMOffsetOfElement",
        "llvm/RTTIGenerator.kt:506:LLVMStoreSizeOfType",
        "llvm/Runtime.kt:107:LLVMABISizeOfType",
        "llvm/Runtime.kt:108:LLVMABIAlignmentOfType",
        "llvm/Runtime.kt:109:LLVMOffsetOfElement",
        "llvm/Runtime.kt:121:LLVMByteOrder",
        "llvm/objc/ObjCDataGenerator.kt:109:LLVMABISizeOfType",
        "llvm/objc/ObjCDataGenerator.kt:192:LLVMABIAlignmentOfType",
        "llvm/objc/ObjCDataGenerator.kt:228:LLVMABIAlignmentOfType",
        "llvm/objcexport/BlockPointerSupport.kt:250:LLVMStoreSizeOfType",
        "llvm/objcexport/ObjCExportCodeGenerator.kt:1871:LLVMStoreSizeOfType",
        "llvm/DataLayout.kt:29:IrType.toLLVMType",
        "ir/ClassLayoutBuilder.kt:271:fieldAlignmentTypeConversion"
    )

    init {
        if (directory != null) java.lang.Runtime.getRuntime().addShutdownHook(Thread({ dump() }, "layout-query-timing"))
    }

    inline fun <T> measure(site: Int, body: () -> T): T {
        if (directory == null) return body()
        return measured(local.get(), site, body)
    }

    @PublishedApi internal inline fun <T> measured(state: State, site: Int, body: () -> T): T {
        state.calls[site]++
        if (state.depth != 0) return body()
        state.depth++
        val start = System.nanoTime()
        try {
            return body()
        } finally {
            val elapsed = System.nanoTime() - start
            state.depth--
            state.timedCounts[site]++
            state.nanos[site] += elapsed
        }
    }

    fun cacheMiss() {
        if (directory != null) local.get().misses++
    }

    private fun dump() {
        val folder = File(directory ?: return)
        folder.mkdirs()
        val counts = LongArray(SIZE)
        val timedCounts = LongArray(SIZE)
        val nanos = LongArray(SIZE)
        for (state in states) for (i in 0 until SIZE) {
            counts[i] += state.calls[i]
            timedCounts[i] += state.timedCounts[i]
            nanos[i] += state.nanos[i]
        }
        val output = StringBuilder("id\tlabel\tcalls\ttimed_calls\tnanos\n")
        for (i in 0 until SIZE) output.append("$i\t${labels[i]}\t${counts[i]}\t${timedCounts[i]}\t${nanos[i]}\n")
        output.append("#cache_misses\t${states.sumOf { it.misses }}\n")
        output.append("#threads\t${states.size}\n")
        // 同进程、编译结束后校准空测量；不将校准调用混入实际结果。
        val control = State()
        repeat(200_000) { measured(control, 0) { blackhole } }
        repeat(7) { round ->
            control.nanos[0] = 0
            val start = System.nanoTime()
            repeat(200_000) { measured(control, 0) { blackhole } }
            output.append("#calibration\t$round\t200000\t${control.nanos[0]}\t${System.nanoTime() - start}\n")
        }
        val file = File(folder, "layout-${java.lang.management.ManagementFactory.getRuntimeMXBean().name.substringBefore('@')}-${System.identityHashCode(this)}.tsv")
        file.writeText(output.toString())
        System.err.println("KT55266_TIMING file=$file calls=${counts.sum()} measuredNs=${nanos.sum()}")
    }
}
