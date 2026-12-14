package org.jetbrains.exposed.v1.spring.data4.aot

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.spring.data4.mapping.ExposedTableRegistry
import org.springframework.aot.hint.MemberCategory
import org.springframework.aot.hint.RuntimeHints
import org.springframework.aot.hint.TypeHint
import java.util.Collections
import java.util.IdentityHashMap
import java.util.function.Consumer

private val CLASS_MEMBERS = Consumer<TypeHint.Builder> {
    it.withMembers(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS, MemberCategory.INVOKE_DECLARED_METHODS, MemberCategory.ACCESS_DECLARED_FIELDS)
}

private val INTERFACE_MEMBERS = Consumer<TypeHint.Builder> {
    it.withMembers(MemberCategory.INVOKE_DECLARED_METHODS, MemberCategory.INVOKE_PUBLIC_METHODS)
}

private val PLATFORM_PACKAGES = listOf("java.", "javax.", "jdk.", "kotlin.", "org.springframework.")

internal fun isPlatformType(type: Class<*>): Boolean = PLATFORM_PACKAGES.any { type.name.startsWith(it) }

/**
 * Registers the constructors, fields and methods of the class [type] and of its superclasses, because kotlin-reflect also reads
 * the inherited properties and their getters. Also registers every type that kotlin-reflect resolves by name,
 * see [registerTypesResolvedByKotlinReflect].
 */
internal fun RuntimeHints.registerClassHierarchy(type: Class<*>) {
    generateSequence(type) { it.superclass }
        .takeWhile { !isPlatformType(it) }
        .forEach { reflection().registerType(it, CLASS_MEMBERS) }
    registerTypesResolvedByKotlinReflect(type)
}

/** Registers the methods of the interface [type] and of its superinterfaces, and every type that kotlin-reflect resolves by name. */
internal fun RuntimeHints.registerInterfaceHierarchy(type: Class<*>) {
    registerInterfaces(type)
    registerTypesResolvedByKotlinReflect(type)
}

private fun RuntimeHints.registerInterfaces(type: Class<*>) {
    if (isPlatformType(type)) return
    reflection().registerType(type, INTERFACE_MEMBERS)
    type.interfaces.forEach { registerInterfaces(it) }
}

/**
 * Registers what the mapping reads from the class [type] of a table object:
 *
 * - The field that holds the object instance: `INSTANCE`, or the field of a companion object in its outer class.
 * - The column properties. kotlin-reflect reads them, see [registerClassHierarchy].
 */
internal fun RuntimeHints.registerTableClass(type: Class<*>) {
    registerClassHierarchy(type)
    ExposedTableRegistry.objectField(type)?.takeIf { it.declaringClass != type }?.let { reflection().registerField(it) }
}

/**
 * Registers the [tables] and every table that a foreign key of a registered table references, see [registerTableClass].
 * The mapping reads a referenced table to load the row of a reference and the rows behind a join table.
 * A referenced table can be outside the base packages of the repositories.
 */
internal fun RuntimeHints.registerTableObjects(tables: Collection<Table>) {
    // by identity, because tables are equal if their names are
    val registered = Collections.newSetFromMap(IdentityHashMap<Table, Boolean>())
    val pending = ArrayDeque(tables)
    while (pending.isNotEmpty()) {
        val table = pending.removeFirst()
        if (!registered.add(table)) continue
        registerTableClass(table.javaClass)
        table.foreignKeys.forEach { pending += it.targetTable }
    }
}
