package org.jetbrains.kotlin.backend.konan

import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.test.Test

class DeserializerCacheParallelTest {
    @Test
    fun parallelCachePublishesOneDeserializer() {
        fun run(threads: Int, rounds: Int) = raceOnSharedIr(threads, rounds) {
            val key = Any()
            val computing = CyclicBarrier(threads)
            val cache = DeserializerCache<Any, Any> {
                computing.await(10, TimeUnit.SECONDS)
                Any()
            }
            return@raceOnSharedIr { cache[key] }
        }
        run(1, 10)
        run(4, 200)
    }
}
