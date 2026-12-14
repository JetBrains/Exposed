package org.jetbrains.exposed.v1.spring.data4.aot

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.spring.data4.mapping.ExposedTableRegistry
import org.jetbrains.exposed.v1.spring.data4.repository.ExposedTableRegistryFactoryBean
import org.springframework.aot.generate.GenerationContext
import org.springframework.beans.factory.aot.BeanRegistrationAotContribution
import org.springframework.beans.factory.aot.BeanRegistrationAotProcessor
import org.springframework.beans.factory.aot.BeanRegistrationCode
import org.springframework.beans.factory.aot.BeanRegistrationCodeFragments
import org.springframework.beans.factory.aot.BeanRegistrationCodeFragmentsDecorator
import org.springframework.beans.factory.support.RegisteredBean
import org.springframework.beans.factory.support.RootBeanDefinition
import org.springframework.javapoet.CodeBlock
import javax.lang.model.element.Modifier

/**
 * Scans the base packages of [ExposedTableRegistryFactoryBean] for table objects at build time, because a native image has no
 * `.class` resources to scan at runtime. Registered through `META-INF/spring/aot.factories`.
 *
 * For the bean definition of the table registry, the processor does two things:
 *
 * - It generates an instance supplier that gives the factory bean the class names of the table objects, so the factory bean
 *   doesn't scan the class path.
 * - It registers the runtime hints for the table objects and for the tables that their foreign keys reference,
 *   see [registerTableObjects].
 *
 * The scan creates the table objects. If the initializer of a table object fails, the AOT processing fails.
 */
internal class ExposedTableRegistryAotProcessor : BeanRegistrationAotProcessor {
    override fun processAheadOfTime(registeredBean: RegisteredBean): BeanRegistrationAotContribution? {
        if (registeredBean.beanClass != ExposedTableRegistryFactoryBean::class.java) return null
        val basePackages = basePackages(registeredBean.mergedBeanDefinition)
        val tables = ExposedTableRegistry.scan(basePackages, registeredBean.beanFactory.beanClassLoader).tables
        return TableRegistryContribution(registeredBean.beanName, basePackages, tables)
    }

    private fun basePackages(definition: RootBeanDefinition): List<String> {
        val argument = definition.constructorArgumentValues.getIndexedArgumentValue(0, List::class.java)?.value
        return (argument as? List<*>).orEmpty().filterIsInstance<String>()
    }

    private class TableRegistryContribution(
        private val beanName: String,
        private val basePackages: List<String>,
        private val tables: List<Table>,
    ) : BeanRegistrationAotContribution {
        override fun applyTo(generationContext: GenerationContext, beanRegistrationCode: BeanRegistrationCode) {
            generationContext.runtimeHints.registerTableObjects(tables)
        }

        override fun customizeBeanRegistrationCodeFragments(
            generationContext: GenerationContext,
            codeFragments: BeanRegistrationCodeFragments,
        ): BeanRegistrationCodeFragments = object : BeanRegistrationCodeFragmentsDecorator(codeFragments) {
            override fun generateInstanceSupplierCode(
                generationContext: GenerationContext,
                beanRegistrationCode: BeanRegistrationCode,
                allowDirectSupplierShortcut: Boolean,
            ): CodeBlock {
                val factoryBean = ExposedTableRegistryFactoryBean::class.java
                val method = beanRegistrationCode.methods.add("getInstance") { method ->
                    method.addJavadoc("Get the bean instance for '\$L'.", beanName)
                    method.addModifiers(Modifier.PRIVATE, Modifier.STATIC)
                    method.returns(factoryBean)
                    method.addStatement("\$T factoryBean = new \$T(\$L)", factoryBean, factoryBean, stringList(basePackages))
                    method.addStatement("factoryBean.setTableClassNames(\$L)", stringList(tables.map { it.javaClass.name }))
                    method.addStatement("return factoryBean")
                }
                return method.toMethodReference().toCodeBlock()
            }
        }

        private fun stringList(values: List<String>): CodeBlock =
            CodeBlock.of("\$T.of(\$L)", List::class.java, CodeBlock.join(values.map { CodeBlock.of("\$S", it) }, ", "))
    }
}
