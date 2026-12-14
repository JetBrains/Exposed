package org.jetbrains.exposed.v1.spring.data4.repository

import org.jetbrains.exposed.v1.spring.data4.mapping.ExposedTableRegistry
import org.springframework.beans.factory.BeanClassLoaderAware
import org.springframework.beans.factory.FactoryBean

/**
 * Creates the [ExposedTableRegistry] of an application context once, from the table objects in the [basePackages] of its Exposed repositories.
 *
 * If [tableClassNames] isn't set, the factory scans the class path for the table objects.
 * A native image has no `.class` resources to scan. The code that Spring AOT generates sets [tableClassNames]
 * to the table objects that the scan finds at build time, see `ExposedTableRegistryAotProcessor`.
 */
internal class ExposedTableRegistryFactoryBean(private val basePackages: List<String>) : FactoryBean<ExposedTableRegistry>, BeanClassLoaderAware {
    private var classLoader: ClassLoader? = null

    /** The class names of the table objects in [basePackages]. If they are set, the factory doesn't scan the class path. */
    var tableClassNames: List<String>? = null

    private val registry by lazy {
        tableClassNames?.let { ExposedTableRegistry.of(it, classLoader) } ?: ExposedTableRegistry.scan(basePackages, classLoader)
    }

    override fun setBeanClassLoader(classLoader: ClassLoader) {
        this.classLoader = classLoader
    }

    override fun getObject(): ExposedTableRegistry = registry

    override fun getObjectType(): Class<*> = ExposedTableRegistry::class.java
}
