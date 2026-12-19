package org.jetbrains.kotlin.backend.konan

import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import kotlin.test.Test
import org.jetbrains.kotlin.backend.konan.lower.getObjectClassInstanceFunction
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.builders.declarations.buildClass
import org.jetbrains.kotlin.ir.declarations.impl.IrFactoryImpl
import org.jetbrains.kotlin.name.Name

class ObjectInstanceFunctionParallelTest {
    @Test
    fun parallelRttiPublishesOneObjectInstanceFunction() {
        val context = proxy(NativeLoweringContext::class.java, mapOf("getIrFactory" to IrFactoryImpl)) as NativeLoweringContext
        fun run(threads: Int, rounds: Int) = raceOnSharedIr(threads, rounds) {
            val objectClass = IrFactoryImpl.buildClass {
                name = Name.identifier("Singleton")
                kind = ClassKind.OBJECT
            }.withThisReceiver()
            return@raceOnSharedIr { context.getObjectClassInstanceFunction(objectClass) }
        }
        run(1, 10)
        run(4, 60)
    }
}

private fun proxy(type: Class<*>, answers: Map<String, Any?>): Any =
    Proxy.newProxyInstance(type.classLoader, arrayOf(type), InvocationHandler { proxyObject, method, args ->
        when (method.name) {
            "hashCode" -> System.identityHashCode(proxyObject)
            "equals" -> proxyObject === args?.getOrNull(0)
            "toString" -> type.simpleName
            else -> answers[method.name] ?: error("unexpected ${type.simpleName}.${method.name}")
        }
    })
