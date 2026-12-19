package org.jetbrains.kotlin.backend.konan

import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.impl.IrFactoryImpl
import org.jetbrains.kotlin.ir.symbols.impl.IrValueParameterSymbolImpl
import org.jetbrains.kotlin.ir.types.typeWith
import org.jetbrains.kotlin.name.Name
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal fun IrClass.withThisReceiver(): IrClass {
    val receiver = IrFactoryImpl.createValueParameter(
        startOffset = 0,
        endOffset = 0,
        origin = IrDeclarationOrigin.INSTANCE_RECEIVER,
        kind = IrParameterKind.DispatchReceiver,
        name = Name.special("<this>"),
        type = symbol.typeWith(),
        isAssignable = false,
        symbol = IrValueParameterSymbolImpl(),
        varargElementType = null,
        isCrossinline = false,
        isNoinline = false,
        isHidden = false,
    )
    receiver.parent = this
    thisReceiver = receiver
    return this
}

internal fun raceOnSharedIr(threads: Int = 4, rounds: Int = 60, newAction: () -> () -> Any?) {
    val failures = mutableListOf<String>()
    repeat(rounds) { round ->
        val action = newAction()
        val start = CountDownLatch(1)
        val ready = CountDownLatch(threads)
        val done = CountDownLatch(threads)
        val results = arrayOfNulls<Any>(threads)
        val error = AtomicReference<Throwable>()
        repeat(threads) { index ->
            Thread {
                try {
                    ready.countDown()
                    start.await()
                    results[index] = action()
                } catch (throwable: Throwable) {
                    error.compareAndSet(null, throwable)
                } finally {
                    done.countDown()
                }
            }.also { it.isDaemon = true }.start()
        }
        check(ready.await(20, TimeUnit.SECONDS)) { "workers did not start" }
        start.countDown()
        check(done.await(20, TimeUnit.SECONDS)) { "backend threads did not finish round $round" }
        error.get()?.let { throw it }
        val first = results[0]
        if (results.any { it !== first }) {
            failures += "round $round"
        }
    }
    check(failures.isEmpty()) {
        "parallel lazy IR published distinct instances in ${failures.size}/$rounds rounds: ${failures.take(8)}"
    }
}
