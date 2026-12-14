package org.jetbrains.exposed.v1.spring.data4.repository

import org.jetbrains.exposed.v1.spring.data4.ExposedCrudRepository
import org.jetbrains.exposed.v1.spring.data4.aot.ExposedRepositoryRegistrationAotProcessor
import org.jetbrains.exposed.v1.spring.data4.mapping.ExposedMappingContext
import org.springframework.beans.factory.aot.BeanRegistrationAotProcessor
import org.springframework.beans.factory.support.BeanDefinitionBuilder
import org.springframework.beans.factory.support.BeanDefinitionRegistry
import org.springframework.beans.factory.support.RootBeanDefinition
import org.springframework.data.repository.config.AnnotationRepositoryConfigurationSource
import org.springframework.data.repository.config.RepositoryConfigurationExtensionSupport
import org.springframework.data.repository.config.RepositoryConfigurationSource

/**
 * [org.springframework.data.repository.config.RepositoryConfigurationExtension] for Exposed repositories.
 *
 * Used by [org.jetbrains.exposed.v1.spring.data4.EnableExposedRepositories] and by the Spring Boot auto-configuration
 * of the `exposed-spring-boot4-data-starter` module.
 */
class ExposedRepositoryConfigExtension : RepositoryConfigurationExtensionSupport() {
    @Deprecated("Deprecated in Java")
    override fun getModulePrefix(): String {
        return "exposed"
    }

    override fun getModuleIdentifier(): String {
        return "exposed"
    }

    override fun getModuleName(): String {
        return moduleIdentifier.replaceFirstChar { it.titlecase() }
    }

    override fun getRepositoryFactoryBeanClassName(): String {
        return checkNotNull(ExposedRepositoryFactoryBean::class.qualifiedName) {
            "Unable to find qualified name for ExposedRepositoryFactoryBean"
        }
    }

    override fun postProcess(builder: BeanDefinitionBuilder, config: AnnotationRepositoryConfigurationSource) {
        config.getAttribute("transactionManagerRef", String::class.java).ifPresent { transactionManagerRef ->
            builder.addPropertyValue("transactionManager", transactionManagerRef)
        }
    }

    override fun getIdentifyingTypes(): Collection<Class<*>> {
        return listOf(ExposedCrudRepository::class.java)
    }

    /** Registers the runtime hints for the table, entity and projections of every repository when processing ahead of time. */
    override fun getRepositoryAotProcessor(): Class<out BeanRegistrationAotProcessor> =
        ExposedRepositoryRegistrationAotProcessor::class.java

    /** Registers one mapping context for all Exposed repositories of the application context, unless there already is one. */
    override fun registerBeansForRoot(registry: BeanDefinitionRegistry, configurationSource: RepositoryConfigurationSource) {
        super.registerBeansForRoot(registry, configurationSource)
        if (!registry.containsBeanDefinition(MAPPING_CONTEXT_BEAN_NAME)) {
            registry.registerBeanDefinition(MAPPING_CONTEXT_BEAN_NAME, RootBeanDefinition(ExposedMappingContext::class.java))
        }
    }

    companion object {
        const val MAPPING_CONTEXT_BEAN_NAME = "exposedMappingContext"
    }
}
