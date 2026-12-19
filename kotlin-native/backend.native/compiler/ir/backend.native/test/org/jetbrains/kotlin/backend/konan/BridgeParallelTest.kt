package org.jetbrains.kotlin.backend.konan

import kotlin.test.Test
import org.jetbrains.kotlin.backend.konan.ir.BridgesPolicy
import org.jetbrains.kotlin.backend.konan.ir.OverriddenFunctionInfo
import org.jetbrains.kotlin.backend.konan.lower.BridgesSupport
import org.jetbrains.kotlin.ir.TestIrBuiltins
import org.jetbrains.kotlin.ir.builders.declarations.addConstructor
import org.jetbrains.kotlin.ir.builders.declarations.buildClass
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.declarations.impl.IrFactoryImpl
import org.jetbrains.kotlin.ir.types.isUnit
import org.jetbrains.kotlin.ir.util.defaultType
import org.jetbrains.kotlin.name.Name

class BridgeParallelTest {
    @Test
    fun parallelVtablePublishesOneBridge() {
        val unit = TestIrBuiltins.unitClass.owner
        val box = IrFactoryImpl.buildClass { name = Name.identifier("Box") }.withThisReceiver()
        box.parent = unit.parent
        val marker = IrFactoryImpl.buildClass { name = Name.identifier("TransparentForDebugger") }.withThisReceiver()
        marker.addConstructor { isPrimary = true }
        val bridges = BridgesSupport(TestIrBuiltins, marker.symbol, IrFactoryImpl)
        check(TestIrBuiltins.unitType.isUnit())
        fun run(threads: Int, rounds: Int) = raceOnSharedIr(threads, rounds) {
            val function = IrFactoryImpl.buildFun {
                name = Name.identifier("adapted")
                returnType = box.defaultType
            }.apply { parent = box }
            val overridden = IrFactoryImpl.buildFun {
                name = Name.identifier("original")
                returnType = TestIrBuiltins.unitType
            }.apply { parent = box }
            val info = OverriddenFunctionInfo(function, overridden, BridgesPolicy.BOX_UNBOX_ONLY)
            check(info.needBridge) { "expected a box/unbox bridge for Unit vs reference" }
            return@raceOnSharedIr { bridges.getBridge(info) }
        }
        run(1, 10)
        run(4, 60)
    }
}
