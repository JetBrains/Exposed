package org.jetbrains.exposed.v1.spring.data4

import org.jetbrains.exposed.v1.core.dao.id.IdTable
import kotlin.reflect.KClass

@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class ExposedRepository(
    val table: KClass<out IdTable<*>>
)
