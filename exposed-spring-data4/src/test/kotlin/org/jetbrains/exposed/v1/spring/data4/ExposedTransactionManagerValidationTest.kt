package org.jetbrains.exposed.v1.spring.data4

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.FilterType
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.EnableTransactionManagement
import javax.sql.DataSource

class ExposedTransactionManagerValidationTest {
    @Test
    fun `non-Exposed transaction manager is rejected`() {
        val exception = assertThrows<Exception> {
            AnnotationConfigApplicationContext(NonExposedTransactionManagerConfiguration::class.java).use { }
        }
        val messages = generateSequence<Throwable>(exception) { it.cause }.mapNotNull { it.message }.toList()
        assertTrue(messages.any { "must be an Exposed SpringTransactionManager" in it }) {
            "Expected a transaction-manager type error, got $messages"
        }
    }

    @Configuration
    @EnableTransactionManagement
    @EnableExposedRepositories(
        basePackageClasses = [ExposedRepositoriesConfigurationTests::class],
        considerNestedRepositories = true,
        includeFilters = [
            ComponentScan.Filter(
                type = FilterType.ASSIGNABLE_TYPE,
                classes = [ExposedRepositoriesConfigurationTests.CustomTransactionManagerRepository::class]
            )
        ],
        transactionManagerRef = "customTransactionManager"
    )
    open class NonExposedTransactionManagerConfiguration {
        @Bean
        open fun dataSource(): DataSource = exposedTestDataSource()

        @Bean
        open fun customTransactionManager(dataSource: DataSource): PlatformTransactionManager =
            DataSourceTransactionManager(dataSource)
    }
}
