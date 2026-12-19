package org.jetbrains.kotlin.backend.konan

import kotlin.test.Test
import org.jetbrains.kotlin.backend.konan.lower.EnumsSupport
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.TestIrBuiltins
import org.jetbrains.kotlin.ir.builders.declarations.buildClass
import org.jetbrains.kotlin.ir.declarations.impl.IrFactoryImpl
import org.jetbrains.kotlin.name.Name

class EnumGetterParallelTest {
    @Test
    fun parallelEnumLookupsPublishOneGetter() {
        val support = EnumsSupport(TestIrBuiltins, IrFactoryImpl)
        fun run(threads: Int, rounds: Int) = raceOnSharedIr(threads, rounds) {
            val enumClass = IrFactoryImpl.buildClass {
                name = Name.identifier("Color")
                kind = ClassKind.ENUM_CLASS
            }.withThisReceiver()
            return@raceOnSharedIr { support.getValueGetter(enumClass) }
        }
        run(1, 10)
        run(4, 60)
    }
}
