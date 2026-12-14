package org.jetbrains.exposed.v1.spring.data4

import org.jetbrains.exposed.v1.core.dao.id.IdTable
import kotlin.reflect.KClass

/**
 * Marks a Spring Data repository as backed by an Exposed table.
 *
 * The table must be a Kotlin `object` implementing [IdTable]. Composite IDs are not supported. Entity properties are
 * mapped to table columns by Kotlin property name, except that the entity's Spring Data `@Id` property maps to
 * [IdTable.id] even when the property has a different name.
 *
 * @property table The singleton Exposed table object used by this repository.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class ExposedRepository(
    val table: KClass<out IdTable<*>>
)
