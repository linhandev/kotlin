package org.jetbrains.kotlin.backend.konan

import kotlin.test.Test
import org.jetbrains.kotlin.backend.konan.lower.NativeInnerClassesSupport
import org.jetbrains.kotlin.ir.builders.declarations.buildClass
import org.jetbrains.kotlin.ir.declarations.impl.IrFactoryImpl
import org.jetbrains.kotlin.name.Name

class OuterThisFieldParallelTest {
    @Test
    fun parallelLayoutPublishesOneOuterThisField() {
        val support = NativeInnerClassesSupport(IrFactoryImpl)
        fun run(threads: Int, rounds: Int) = raceOnSharedIr(threads, rounds) {
            val outer = IrFactoryImpl.buildClass { name = Name.identifier("Outer") }.withThisReceiver()
            val inner = IrFactoryImpl.buildClass {
                name = Name.identifier("Inner")
                isInner = true
            }.withThisReceiver()
            inner.parent = outer
            return@raceOnSharedIr { support.getOuterThisField(inner) }
        }
        run(1, 10)
        run(4, 200)
    }
}
